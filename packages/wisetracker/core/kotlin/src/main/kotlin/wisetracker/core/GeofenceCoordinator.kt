package wisetracker.core

import kotlin.math.max

/**
 * Decides when to evaluate and which geofences to register (slice 10.1a design section 8). All work runs on [executor], which must run
 * its tasks serially and in order; public calls never block the caller.
 */
class GeofenceCoordinator(
  private val executor: SyncExecutor,
  private val state: GeofenceStateProvider,
  private val store: GeofenceStore,
  private val registry: GeofenceRegistry,
  private val reconciler: GeofenceReconciler,
  private val log: GeofenceLog,
  private val transitions: GeofenceTransitionService? = null,
  private val proximity: ProximityTriggerPort = ProximityTriggerPort.NONE,
  /** One fresh fix for a proximity exit; null: the evaluation falls back to the last fix. */
  private val evaluationFix: FreshFixPort? = null,
  private val nowWallMs: () -> Long = System::currentTimeMillis,
  private val nowMonotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
  private class Pending(val fix: GeofenceFix?, val force: Boolean)

  private val lock = Any()
  private var pending: Pending? = null
  private var scheduled = false

  // Touched only on the executor.
  private var lastEvaluation: GeofenceLast? = null
  private var lastFix: GeofenceFix? = null
  // A forced evaluation that had no fix to run with (e.g. ready() at launch); the next evaluation is forced instead.
  private var deferredForce = false
  private val loggedTooLarge = mutableSetOf<Long>()
  // Proximity trigger bookkeeping (in memory only): null until this process has armed or disarmed once.
  private var proximityArmed: Boolean? = null
  // An exit spent the OS trigger: the next sync arms again even at the same centre. Exit completions wait for that sync.
  private var reArmProximity = false
  private val exitCompletions = mutableListOf<Once>()
  private var armedLat = 0.0
  private var armedLon = 0.0
  private var armedRadius = 0.0
  // Review fix rule 8: the evaluation that re-arms ran at lastFix (its own fix was unusable), and how many exits in a row had no fix.
  private var centreIsStale = false
  private var exitsWithoutFix = 0

  init {
    transitions?.sink = { gen, r -> executor.execute { guarded { transitions.onFreshFix(gen, r) } } }
  }

  fun onFix(fix: GeofenceFix) {
    executor.execute {
      guarded { transitions?.onFix(fix) }
      if (fix.isUsable) {
        lastFix = fix
        exitsWithoutFix = 0
      }
      // Already on the executor: merge into the pending request and run it here, so a job queued after this one runs after the evaluation.
      if (GeofenceTrigger.shouldEvaluate(lastEvaluation, fix, state.proximityRadius) && merge(fix, false)) drain()
    }
  }

  /** Queues an evaluation. While one is queued or running, requests merge: newest non-null fix, OR-ed force, at most one pending. */
  fun request(fix: GeofenceFix?, force: Boolean) {
    if (merge(fix, force)) executor.execute { drain() }
  }

  /** Merges into the single pending request. Returns true when the caller must now run (or queue) the drain. */
  private fun merge(fix: GeofenceFix?, force: Boolean): Boolean =
    synchronized(lock) {
      val old = pending
      pending = Pending(fix ?: old?.fix, force || old?.force == true)
      if (scheduled) false else true.also { scheduled = true }
    }

  /** Runs [beforeClear] (a throw is logged and ignored), then removes every registration with one empty change event. */
  fun stopAndReset(beforeClear: () -> Unit = {}) {
    executor.execute {
      guarded { beforeClear() }
      guarded { transitions?.onStopped() }
      guarded { reconciler.clearAll(true) }
      guarded { disarmProximity() }
      lastEvaluation = null
      centreIsStale = false
      exitsWithoutFix = 0
    }
  }

  /**
   * The OS reported the device left the proximity region (Android): evaluate again, around a fresh fix when there is one, else the
   * exit's own [trigger] location, else the last fix. The evaluation re-arms the trigger at its centre even when that equals the armed
   * one (the OS exit is spent). [done] runs exactly once, after that evaluation and re-arm, or after a throw.
   */
  fun onProximityExit(trigger: TFix? = null, done: () -> Unit = {}) {
    val once = Once(done)
    executor.execute {
      var handedOver = false
      guarded {
        log.line("geofence proximity exit")
        val port = evaluationFix
        if (port == null) {
          evaluateAfterExit(null, trigger, once)
        } else {
          port.request { t ->
            executor.execute {
              var evaluated = false
              guarded {
                evaluateAfterExit(t, trigger, once)
                evaluated = true
              }
              if (!evaluated) once.run()
            }
          }
        }
        handedOver = true
      }
      if (!handedOver) once.run()
    }
  }

  private fun evaluateAfterExit(fresh: TFix?, trigger: TFix?, once: Once) {
    val chosen = listOfNotNull(fresh, trigger).firstOrNull { it.isUsable }
    // Placed on the monotonic clock by its age on the wall clock (never 0).
    val fix = chosen?.let { GeofenceFix(it.lat, it.lon, it.accuracy, monotonicOf(it.timeMs), it.timeMs) }
    if (fix != null) guarded { transitions?.onFix(fix) } else exitsWithoutFix++
    exitCompletions.add(once)
    reArmProximity = true
    if (merge(fix, true)) drain()
  }

  /** An unknown time (0) counts as now; a time in the future too. */
  private fun monotonicOf(wallTimeMs: Long): Long = nowMonotonicMs() - if (wallTimeMs > 0L) max(0L, nowWallMs() - wallTimeMs) else 0L

  /**
   * An OS transition for the service; it runs on the executor. [done] runs exactly once: when the service settles the transition, or
   * when the service throws, or at once when there is no service.
   */
  fun onTransition(t: GeofenceNativeTransition, done: () -> Unit = {}) {
    val once = Once(done)
    if (transitions == null) {
      once.run()
      return
    }
    executor.execute {
      var threw = true
      guarded {
        transitions.onTransition(t) { once.run() }
        threw = false
      }
      // A throw would leave the caller waiting; a parked transition settles later through the same `once`.
      if (threw) once.run()
    }
  }

  private class Once(private val block: () -> Unit) {
    private val ran = java.util.concurrent.atomic.AtomicBoolean(false)

    fun run() {
      if (!ran.compareAndSet(false, true)) return
      try {
        block()
      } catch (_: Exception) {
        // The caller's completion must not break the worker.
      }
    }
  }

  /** Launch or tick check of pending exits and due dwells. */
  fun checkTransitions() {
    if (transitions == null) return
    executor.execute { guarded { transitions.check() } }
  }

  fun removeAll() {
    executor.execute { guarded { reconciler.clearAll(true) } }
  }

  private fun drain() {
    try {
      while (true) {
        val next =
          synchronized(lock) {
            val p = pending
            pending = null
            if (p == null) scheduled = false
            p
          } ?: return
        guarded { evaluate(next.fix, next.force) }
      }
    } catch (t: Throwable) {
      // An Error escaped: let the next request start a drain again instead of wedging on `scheduled`.
      synchronized(lock) { scheduled = false }
      throw t
    }
  }

  private fun guarded(block: () -> Unit) {
    try {
      block()
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    } catch (e: Exception) {
      log.line("geofence task failed: ${e.javaClass.simpleName}")
    }
  }

  private fun evaluate(fix: GeofenceFix?, requestedForce: Boolean) {
    try {
      evaluateCore(fix, requestedForce)
      guarded { syncProximity() }
    } finally {
      val done = exitCompletions.toList()
      exitCompletions.clear()
      done.forEach { it.run() }
    }
  }

  /** Arms or disarms the proximity trigger to match [GeofenceWakePlan] (design section 2; review fix rule 1: never disarm for lack of a fix). */
  private fun syncProximity() {
    val wake = GeofenceWakePlan.of(state.enabled, state.trackingMode, store.count(), state.capacity(), false, ConfigPlatform.ANDROID)
    val centre = lastEvaluation
    if (wake.proximity && centre != null) {
      val radius = max(1000.0, state.proximityRadius) / 2
      if (!reArmProximity && proximityArmed == true && armedLat == centre.lat && armedLon == centre.lon && armedRadius == radius) return
      val staleExit = reArmProximity && centreIsStale
      val exitIfOutside = staleExit && exitsWithoutFix < MAX_EXITS_WITHOUT_FIX
      if (staleExit && !exitIfOutside) log.line("geofence proximity: no fix after repeated exits")
      proximity.arm(centre.lat, centre.lon, radius, exitIfOutside)
      reArmProximity = false
      proximityArmed = true
      armedLat = centre.lat
      armedLon = centre.lon
      armedRadius = radius
      log.line("geofence proximity: armed")
    } else if (!wake.proximity && proximityArmed != false) {
      disarmProximity()
    }
    // Proximity wanted but no centre yet: leave what the OS has (a leftover still wakes the app); arm once a centre exists.
  }

  private fun disarmProximity() {
    proximity.disarm()
    reArmProximity = false
    proximityArmed = false
    log.line("geofence proximity: disarmed")
  }

  private fun evaluateCore(fix: GeofenceFix?, requestedForce: Boolean) {
    val force = requestedForce || deferredForce
    val capacity = state.capacity()
    val epoch = state.epoch()
    if (!state.enabled) {
      reconciler.reconcile(emptyList(), epoch, capacity, false)
      return
    }
    centreIsStale = fix == null || !fix.isUsable
    if (!centreIsStale) {
      lastFix = fix
      exitsWithoutFix = 0
    }
    val useAll = state.trackingMode == GeofenceTrackingMode.GEOFENCES && store.count() <= capacity
    val usable = if (fix != null && fix.isUsable) fix else lastFix
    if (!useAll && usable == null) {
      log.line("geofence evaluation skipped: no fix")
      if (force) deferredForce = true
      return
    }
    deferredForce = false
    val maxRadius = state.maxRegisterableRadius()
    val desired =
      if (useAll) {
        val all = store.all()
        logTooLarge(all, maxRadius)
        GeofenceSelector.selectAll(all, capacity, maxRadius)
      } else {
        val fixed = usable!!
        val search = GeofenceSelector.searchRadius(state.proximityRadius, fixed.accuracy)
        val boxes = GeoBox.around(fixed.lat, fixed.lon, GeofenceSelector.boxDistance(search, store.maxRadius()))
        val candidates = store.candidates(boxes)
        logTooLarge(candidates, maxRadius)
        GeofenceSelector.select(fixed, candidates, capacity, state.proximityRadius, maxRadius)
      }
    val rows = registry.load()
    val differs =
      rows.any { it.state != MonitoredState.ACTIVE || it.epoch != epoch } || rows.map { it.geofenceId }.toSet() != desired.map { it.id }.toSet()
    if (force || differs) {
      val result = reconciler.reconcileWithResult(desired, epoch, capacity, true)
      if (result.addedIds.isNotEmpty()) guarded { transitions?.onRegistered(result.addedIds) }
    }
    if (usable != null) lastEvaluation = GeofenceLast(usable.lat, usable.lon, usable.monotonicMs)
  }

  private companion object {
    /** The exit that reaches this count re-arms without an initial exit (loop guard, review fix rule 8). */
    const val MAX_EXITS_WITHOUT_FIX = 3
  }

  /** Decision 9: a geofence the OS cannot register is logged once per id, never clamped. */
  private fun logTooLarge(rows: List<StoredGeofence>, maxRadius: Double?) {
    if (maxRadius == null) return
    for (row in rows) if (row.definition.radius > maxRadius && loggedTooLarge.add(row.id)) log.line("geofence radius too large: id=${row.id}")
  }
}
