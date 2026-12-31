package wisetracker.core

import java.time.Instant
import java.time.format.DateTimeFormatter

/** A geofence row with its transition columns (slice 10.2b). [initialCheckPending] is true until the first initial check ran. */
data class GeofenceTransitionRow(
  val stored: StoredGeofence,
  val pendingExitAtMs: Long?,
  val pendingExitFix: TFix?,
  val dwellDueAtMs: Long?,
  val initialCheckPending: Boolean,
) {
  /** State 2 without both pending values cannot time out, so it reads as INSIDE with no pending exit. */
  val needsRepair: Boolean
    get() = stored.entryState == 2 && (pendingExitAtMs == null || pendingExitFix == null)

  fun toTGeofence(): TGeofence {
    val d = stored.definition
    val repaired = needsRepair
    return TGeofence(
      d.latitude, d.longitude, d.radius, d.notifyOnEntry, d.notifyOnExit, d.notifyOnDwell, d.loiteringDelayMs,
      if (repaired) 1 else stored.entryState,
      if (repaired) null else pendingExitAtMs,
      if (repaired) null else pendingExitFix,
      dwellDueAtMs,
    )
  }
}

/** One atomic write: the new state, the pending and dwell columns, the hit count and the records. [stateUpdatedAtSec] null keeps the old value. */
data class GeofenceTransitionCommit(
  val id: Long,
  val entryState: Int,
  val stateUpdatedAtSec: Long?,
  val pendingExitAtMs: Long?,
  val pendingExitJson: String?,
  val dwellDueAtMs: Long?,
  val hitsDelta: Int,
  val clearInitialCheck: Boolean,
  val records: List<LocationRecordInput>,
)

/** [committed] false means the row was gone and everything rolled back. */
data class GeofenceCommitResult(val committed: Boolean, val inserted: Int)

/** Blocking port; called only on the geofence worker. */
interface GeofenceTransitionStore {
  fun transitionRows(ids: List<Long>): List<GeofenceTransitionRow>

  /** Rows with entry_state = 2 or a dwell due time. */
  fun activeTransitionRows(): List<GeofenceTransitionRow>

  fun commitTransition(c: GeofenceTransitionCommit, config: NormalizedConfig, enabled: Boolean, nowMs: Long): GeofenceCommitResult

  /** Inserts the point and prunes (window and cap) in one transaction. */
  fun appendPath(fix: TFix, monotonicMs: Long, nowMs: Long)

  /** Oldest first. */
  fun pathPoints(): List<TFix>
}

/** One shot: [done] gets a fresh fix, or null when there is none. May be called on any thread. */
fun interface FreshFixPort {
  fun request(done: (TFix?) -> Unit)
}

interface GeofenceTransitionEvents {
  fun geofence(payload: Map<String, Any?>)

  fun locationFilter(payload: Map<String, Any?>)
}

data class GeofenceRecordContext(val config: NormalizedConfig, val enabled: Boolean, val isMoving: Boolean, val odometer: Double)

/** A transition from the OS. [fix] null means none came with it. */
data class GeofenceNativeTransition(
  val requestIds: List<String>,
  val action: TAction,
  val fix: TFix?,
  val receivedAtMs: Long,
  val initial: Boolean = false,
)

object GeofencePendingJson {
  fun write(fix: TFix): String = JsonText.write(mapOf("lat" to fix.lat, "lon" to fix.lon, "accuracy" to fix.accuracy, "timeMs" to fix.timeMs))

  fun read(json: String?): TFix? {
    if (json == null) return null
    val m = try { StrictJson.parse(json) as? Map<*, *> } catch (_: Exception) { null } ?: return null
    val lat = (m["lat"] as? Number)?.toDouble() ?: return null
    val lon = (m["lon"] as? Number)?.toDouble() ?: return null
    val accuracy = (m["accuracy"] as? Number)?.toDouble() ?: return null
    val timeMs = (m["timeMs"] as? Number)?.toLong() ?: return null
    return TFix(lat, lon, accuracy, timeMs).takeIf { it.isUsable }
  }
}

object GeofenceCommitPlan {
  /** Null when nothing would change and nothing is emitted. [triggerFix] is stored when the decision sets a pending exit. */
  fun of(
    row: GeofenceTransitionRow,
    decision: TDecision,
    nowMs: Long,
    records: List<LocationRecordInput>,
    clearInitial: Boolean,
    triggerFix: TFix? = null,
  ): GeofenceTransitionCommit? {
    val g = row.toTGeofence()
    val pendingAt: Long?
    val pendingFix: TFix?
    when (decision.pending) {
      PendingChange.SET -> {
        pendingAt = nowMs
        pendingFix = triggerFix
      }
      PendingChange.CLEAR -> {
        pendingAt = null
        pendingFix = null
      }
      PendingChange.KEEP -> {
        pendingAt = g.pendingExitAtMs
        pendingFix = g.pendingExitFix
      }
    }
    val dwellDue =
      when (decision.dwell) {
        DwellChange.START -> decision.dwellDueAtMs
        DwellChange.CANCEL -> null
        DwellChange.KEEP -> row.dwellDueAtMs
      }
    val hits = decision.emits.size
    val clear = clearInitial && row.initialCheckPending
    val changed =
      decision.state != row.stored.entryState || pendingAt != row.pendingExitAtMs || pendingFix != row.pendingExitFix ||
        dwellDue != row.dwellDueAtMs || hits > 0 || clear
    if (!changed) return null
    val visibleChange = (row.stored.entryState != 0) != (decision.state != 0)
    return GeofenceTransitionCommit(
      id = row.stored.id,
      entryState = decision.state,
      stateUpdatedAtSec = if (visibleChange) nowMs / 1000 else null,
      pendingExitAtMs = pendingAt,
      pendingExitJson = pendingFix?.let(GeofencePendingJson::write),
      dwellDueAtMs = dwellDue,
      hitsDelta = hits,
      clearInitialCheck = clear,
      records = records,
    )
  }
}

object GeofenceRecord {
  private fun iso(ms: Long): String = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(ms))

  @Suppress("UNCHECKED_CAST")
  private fun persistenceExtras(ctx: GeofenceRecordContext): Map<String, Any?> = ctx.config.valueAt("persistence.extras") as? Map<String, Any?> ?: emptyMap()

  /** The location-shaped map for [fix]: no monotonic time, age counted to [deliveredAtMs]. */
  fun locationMap(fix: TFix, deliveredAtMs: Long, ctx: GeofenceRecordContext): MutableMap<String, Any?> {
    val lf =
      LocationFix(
        latitude = fix.lat, longitude = fix.lon, accuracy = fix.accuracy, timestampMs = fix.timeMs, elapsedRealtimeMs = 0,
        isMoving = ctx.isMoving, odometer = ctx.odometer, extras = persistenceExtras(ctx),
      )
    val map = LinkedHashMap(lf.toRecordMap())
    map.remove("elapsed_realtime_ms")
    map["age"] = maxOf(0L, deliveredAtMs - fix.timeMs) / 1000.0
    return map
  }

  fun build(
    fix: TFix,
    action: EmitAction,
    identifier: String,
    geofenceExtras: Map<String, Any?>?,
    deliveredAtMs: Long,
    ctx: GeofenceRecordContext,
  ): Pair<Map<String, Any?>, LocationRecordInput?> {
    val map = locationMap(fix, deliveredAtMs, ctx)
    val block = LinkedHashMap<String, Any?>()
    block["identifier"] = identifier
    block["action"] = action.name
    if (geofenceExtras != null) block["extras"] = geofenceExtras
    block["timestamp"] = iso(deliveredAtMs)
    map["geofence"] = block
    val persist = PersistencePolicy.shouldPersist(InsertSource.GEOFENCE, false, null, ctx.enabled, ctx.config)
    if (!persist) return map to null
    val rendered = PayloadRenderer.render(InsertSource.GEOFENCE, map, persistenceExtras(ctx), ctx.config, null, "geofence")
    val input =
      LocationRecordInput(
        uuid = map["uuid"] as String,
        source = InsertSource.GEOFENCE,
        event = "geofence",
        occurredAtMs = fix.timeMs,
        insertedAtMs = deliveredAtMs,
        recordJson = LocationJsonSerializer.serialize(map),
        payloadJson = rendered.payloadJson,
        renderError = rendered.renderError,
      )
    return map to input
  }
}

object GeofenceEventPayload {
  private fun iso(ms: Long): String = DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(ms))

  fun geofence(identifier: String, action: String, record: Map<String, Any?>, extras: Map<String, Any?>?, deliveredAtMs: Long): Map<String, Any?> {
    val out = linkedMapOf<String, Any?>()
    out["identifier"] = identifier
    out["action"] = action
    out["location"] = record
    if (extras != null) out["extras"] = extras
    out["timestamp"] = iso(deliveredAtMs)
    return out
  }

  /** The `locationfilter` map shape plus the geofence identifier and action. */
  fun reject(record: Map<String, Any?>, reason: String, accuracy: Double, identifier: String, action: String): Map<String, Any?> =
    linkedMapOf("location" to record, "reason" to reason, "accuracy" to accuracy, "trackingAccuracyThreshold" to -1.0, "identifier" to identifier, "action" to action)
}

/** How the service learns that a geofence just registered already has the device inside (slice 10.2c design section 4). */
enum class InitialCheckMode {
  /** Android: the OS initial trigger delivers ENTER; the service only settles the pending flag (option off: a fresh fix decides). */
  OS_TRIGGER,

  /** iOS: ask the OS for the region state of every newly registered geofence. */
  REQUEST_STATE,
}

enum class InitialState { INSIDE, OUTSIDE, UNKNOWN }

/** Asks the OS for the state of the regions with these request ids; the answers come back through [GeofenceTransitionService.onInitialState]. */
fun interface InitialStatePort {
  fun request(requestIds: List<String>)
}

/** TIMER mode only: keeps location updates and a timer alive until [earliestDueAtMs] (null: release both). Called after every commit. */
fun interface DwellKeepAlive {
  fun update(earliestDueAtMs: Long?)
}

/**
 * Applies OS transitions and runtime fixes to the saved geofence states (slice 10.2b design section 4). Every method runs on the geofence
 * worker only. Logs carry row ids, request ids, actions and counts, never identifiers, coordinates or extras.
 */
open class GeofenceTransitionService(
  private val store: GeofenceTransitionStore,
  private val events: GeofenceTransitionEvents,
  private val freshFix: FreshFixPort,
  private val contextProvider: () -> GeofenceRecordContext,
  private val dwellMode: DwellMode,
  private val enabled: () -> Boolean,
  private val nowMs: () -> Long,
  private val onRecordInserted: () -> Unit,
  private val log: GeofenceLog,
  private val initialCheck: InitialCheckMode = InitialCheckMode.OS_TRIGGER,
  private val initialStatePort: InitialStatePort = InitialStatePort {},
  /** `geolocation.geofenceInitialTriggerEntry`, read when a check runs. */
  private val initialTriggerEntry: () -> Boolean = { true },
  /** Removes registrations by request id (a late OS event after `stop()`); true when the OS confirmed, a throw is logged. Runs on the worker. */
  private val removeStale: (List<String>) -> Boolean = { true },
  /** The request ids whose registry row is ADDING or ACTIVE: stale removal never touches them. Runs on the worker. */
  private val liveRequestIds: () -> Set<String> = { emptySet() },
  private val dwellKeepAlive: DwellKeepAlive = DwellKeepAlive {},
) {
  /** Posts a fresh-fix result back onto the worker; the coordinator replaces it. Directly calling is right for tests. */
  var sink: (Int, TFix?) -> Unit = { gen, fix -> onFreshFix(gen, fix) }

  private class Parked(val t: GeofenceNativeTransition, val settled: () -> Unit)

  private val awaiting = mutableListOf<Parked>()

  /** Request ids a state answer was asked for (REQUEST_STATE); memory only. */
  private val awaitingState = mutableSetOf<String>()

  /** Row ids whose initial check waits for a fresh fix (OS_TRIGGER, option off). */
  private val initialChecks = linkedSetOf<Long>()
  private var generation = 0
  private var inFlight = false

  /**
   * [settled] runs exactly once on every path: at once when the transition is handled or dropped, or later (fresh fix answer,
   * `onStopped`) when it was parked.
   */
  open fun onTransition(t: GeofenceNativeTransition, settled: () -> Unit = {}) {
    var parked = false
    try {
      if (!enabled()) {
        log.line("geofence transition dropped: stopped")
        removeStaleIds(t.requestIds)
        return
      }
      val fix = t.fix
      if (fix == null) {
        val known = knownRows(t, announce = true)
        if (known.isEmpty()) return
        awaiting.add(Parked(t.copy(requestIds = known.map { GeofenceRequestId.of(it.first) }), settled))
        parked = true
        requestFresh()
        return
      }
      process(t, fix)
    } finally {
      if (!parked) settled()
    }
  }

  /** The geofences [ids] were just registered with the OS (design section 4). */
  open fun onRegistered(ids: List<Long>) {
    if (ids.isEmpty() || !enabled()) return
    when (initialCheck) {
      InitialCheckMode.REQUEST_STATE -> {
        val requestIds = ids.map { GeofenceRequestId.of(it) }
        awaitingState.addAll(requestIds)
        initialStatePort.request(requestIds)
      }
      InitialCheckMode.OS_TRIGGER -> {
        val pending = store.transitionRows(ids).filter { it.initialCheckPending }
        if (pending.isEmpty()) return
        if (initialTriggerEntry()) {
          for (row in pending) clearInitialOnly(row, "cleared")
        } else {
          initialChecks.addAll(pending.map { it.stored.id })
          requestFresh()
        }
      }
    }
  }

  /** The OS answer to [InitialStatePort.request] (REQUEST_STATE). An answer nobody asked for is ignored. */
  open fun onInitialState(requestId: String, state: InitialState) {
    if (!enabled()) {
      log.line("geofence transition dropped: stopped")
      removeStaleIds(listOf(requestId))
      return
    }
    if (!awaitingState.remove(requestId)) return
    val id = GeofenceRequestId.parse(requestId) ?: return
    val row = store.transitionRows(listOf(id)).firstOrNull()
    if (row == null) {
      log.line("geofence transition dropped: row missing request=$requestId action=STATE")
      return
    }
    val pending = row.initialCheckPending
    when (state) {
      InitialState.UNKNOWN -> log.line("geofence initial: request=$requestId result=unknown")
      InitialState.OUTSIDE -> {
        if (pending) clearInitialOnly(row, "outside") else log.line("geofence initial: request=$requestId result=outside")
      }
      InitialState.INSIDE ->
        if (initialTriggerEntry() || !pending) {
          log.line("geofence initial: request=$requestId result=inside")
          onTransition(GeofenceNativeTransition(listOf(requestId), TAction.ENTER, null, nowMs(), initial = true))
        } else {
          silentInside(row)
        }
    }
  }

  open fun onFix(fix: GeofenceFix) {
    if (!fix.isUsable) return
    val now = nowMs()
    feed(TFix(fix.lat, fix.lon, fix.accuracy, if (fix.timeMs > 0) fix.timeMs else now), fix.monotonicMs)
  }

  open fun onFreshFix(gen: Int, fix: TFix?) {
    if (gen != generation) return
    inFlight = false
    val parked = awaiting.toList()
    awaiting.clear()
    val checks = initialChecks.toList()
    initialChecks.clear()
    if (!enabled()) {
      for (p in parked) p.settled()
      return
    }
    if (fix != null && fix.isUsable) {
      for (p in parked) {
        try {
          process(p.t, fix)
        } catch (e: Exception) {
          log.line("geofence task failed: ${e.javaClass.simpleName}")
        } finally {
          p.settled()
        }
      }
      if (checks.isNotEmpty()) finishInitialChecks(checks, fix)
      feed(fix, 0)
    } else {
      for (p in parked) {
        for (id in p.t.requestIds) log.line("geofence transition dropped: no fresh fix request=$id action=${p.t.action}")
        p.settled()
      }
      // An initial check with no fix stays pending; the next registration of that geofence asks again.
      for (id in checks) log.line("geofence initial: request=${GeofenceRequestId.of(id)} result=unknown")
    }
  }

  /** Launch or tick check: timeouts for pending exits, and a fresh fix for due dwells. */
  open fun check() {
    if (!enabled()) return
    val now = nowMs()
    val ctx = contextProvider()
    var needFresh = false
    for (row in store.activeTransitionRows()) {
      val g = repaired(row)
      if (g.entryState == 2) {
        val d = PendingExitRules.check(g, null, now)
        apply(row, g, d, null, null, now, ctx, false, "EXIT")
      } else if (dwellMode == DwellMode.TIMER && DwellRules.isDue(g, now)) {
        needFresh = true
      }
    }
    if (needFresh) requestFresh()
    updateKeepAlive()
  }

  open fun onStopped() {
    val parked = awaiting.toList()
    awaiting.clear()
    awaitingState.clear()
    initialChecks.clear()
    generation++
    inFlight = false
    if (dwellMode == DwellMode.TIMER) {
      try {
        dwellKeepAlive.update(null)
      } catch (e: Exception) {
        log.line("geofence task failed: ${e.javaClass.simpleName}")
      }
    }
    for (p in parked) p.settled()
  }

  private fun removeStaleIds(ids: List<String>) {
    if (ids.isEmpty()) return
    try {
      // A live registration is never stale: the service can read "stopped" before a cold launch restored the runtime.
      val live = liveRequestIds()
      val stale = ids.filter { it !in live }
      val kept = ids.size - stale.size
      if (stale.isEmpty() || removeStale(stale)) log.line("geofence stale removed: count=${stale.size} kept=$kept")
      else log.line("geofence stale not removed: count=${stale.size} kept=$kept")
    } catch (e: Exception) {
      log.line("geofence stale removal failed: ${e.javaClass.simpleName}")
    }
  }

  private fun updateKeepAlive() {
    if (dwellMode != DwellMode.TIMER) return
    try {
      dwellKeepAlive.update(store.activeTransitionRows().mapNotNull { it.dwellDueAtMs }.minOrNull())
    } catch (e: Exception) {
      log.line("geofence task failed: ${e.javaClass.simpleName}")
    }
  }

  /** Commits [row]'s own values with only the pending flag cleared. */
  private fun clearInitialOnly(row: GeofenceTransitionRow, result: String) {
    val g = repaired(row)
    val plan = GeofenceCommitPlan.of(row, TDecision(g.entryState), nowMs(), emptyList(), true) ?: return
    if (commit(plan, row.stored.id, contextProvider())) log.line("geofence initial: request=${GeofenceRequestId.of(row.stored.id)} result=$result")
  }

  /** The device is inside and the option is off: state 1 (when 0), no event, record or hit, flag cleared. */
  private fun silentInside(row: GeofenceTransitionRow) {
    val g = repaired(row)
    val d = TDecision(if (g.entryState == 0) 1 else g.entryState)
    val plan = GeofenceCommitPlan.of(row, d, nowMs(), emptyList(), true) ?: return
    if (commit(plan, row.stored.id, contextProvider())) log.line("geofence initial: request=${GeofenceRequestId.of(row.stored.id)} result=silent")
  }

  /** Initial checks that waited for a fresh fix (OS_TRIGGER, option off). Rows no longer pending are left alone. */
  private fun finishInitialChecks(ids: List<Long>, fix: TFix) {
    for (row in store.transitionRows(ids).filter { it.initialCheckPending }) {
      val g = repaired(row)
      if (g.entryState == 0 && g.clearlyInside(fix)) {
        val t = GeofenceNativeTransition(listOf(GeofenceRequestId.of(row.stored.id)), TAction.ENTER_SILENT, fix, nowMs(), initial = true)
        process(t, fix)
        log.line("geofence initial: request=${GeofenceRequestId.of(row.stored.id)} result=silent")
      } else {
        clearInitialOnly(row, "cleared")
      }
    }
  }

  /** One commit. False (logged) when it threw or the row was gone; true after a commit, with auto-sync and the keep-alive updated. */
  private fun commit(plan: GeofenceTransitionCommit, id: Long, ctx: GeofenceRecordContext): Boolean {
    val result =
      try {
        store.commitTransition(plan, ctx.config, ctx.enabled, nowMs())
      } catch (e: Exception) {
        log.line("geofence commit failed: id=$id")
        return false
      }
    if (!result.committed) {
      log.line("geofence row gone: id=$id")
      return false
    }
    if (result.inserted > 0) {
      try {
        onRecordInserted()
      } catch (_: Exception) {
        // Auto-sync is best effort.
      }
    }
    updateKeepAlive()
    return true
  }

  private fun requestFresh() {
    if (inFlight) return
    inFlight = true
    val gen = generation
    try {
      freshFix.request { r -> sink(gen, r) }
    } catch (e: Exception) {
      if (e is InterruptedException) Thread.currentThread().interrupt()
      log.line("geofence fresh fix: result=error")
      // No fix is coming: free the flag and settle what waits, as a fix-less answer would.
      onFreshFix(gen, null)
    }
  }

  private fun repaired(row: GeofenceTransitionRow): TGeofence {
    if (row.needsRepair) log.line("geofence pending repaired: id=${row.stored.id}")
    return row.toTGeofence()
  }

  /** The request ids of [t] that parse and have a row, with their rows; the others are logged and dropped. */
  private fun knownRows(t: GeofenceNativeTransition, announce: Boolean): List<Pair<Long, GeofenceTransitionRow>> {
    val ids = mutableListOf<Long>()
    for (r in t.requestIds) {
      val id = GeofenceRequestId.parse(r)
      if (id == null) log.line("geofence transition dropped: unknown request id=$r action=${t.action}") else ids.add(id)
    }
    if (ids.isEmpty()) return emptyList()
    val rows = store.transitionRows(ids).associateBy { it.stored.id }
    val out = mutableListOf<Pair<Long, GeofenceTransitionRow>>()
    for (id in ids) {
      val row = rows[id]
      if (row == null) {
        log.line("geofence transition dropped: row missing request=${GeofenceRequestId.of(id)} action=${t.action}")
      } else {
        if (announce) log.line("geofence transition: request=${GeofenceRequestId.of(id)} action=${t.action} fix=${if (t.fix != null) "yes" else "no"}")
        out.add(id to row)
      }
    }
    return out
  }

  private fun process(t: GeofenceNativeTransition, fix: TFix) {
    if (!fix.isUsable) {
      log.line("geofence transition dropped: unusable fix action=${t.action}")
      return
    }
    val known = knownRows(t, announce = t.fix != null)
    if (known.isEmpty()) return
    val ctx = contextProvider()
    for ((_, row) in known) {
      val g = repaired(row)
      val now = nowMs()
      val visit =
        if (t.action == TAction.EXIT && g.entryState == 0) {
          PathEvidence.findVisit(g, store.pathPoints(), fix.timeMs, LocationFilterSettings.effective(ctx.config).safeMaxImpliedSpeed)
        } else null
      val d = GeofenceTransitionMachine.decide(g, t.action, fix, now, dwellMode, visit)
      apply(row, g, d, fix, fix, t.receivedAtMs, ctx, t.initial, if (t.action == TAction.ENTER_SILENT) "ENTER" else t.action.name)
      if (d.freshFix) requestFresh()
    }
  }

  private fun feed(fix: TFix, monotonicMs: Long) {
    val now = nowMs()
    try {
      store.appendPath(fix, monotonicMs, now)
    } catch (e: Exception) {
      log.line("geofence path append failed: ${e.javaClass.simpleName}")
    }
    val rows = store.activeTransitionRows()
    if (rows.isEmpty()) return
    val ctx = contextProvider()
    for (row in rows) {
      val g = repaired(row)
      if (g.entryState == 2) {
        val d = PendingExitRules.check(g, fix, now)
        apply(row, g, d, fix, null, now, ctx, false, "EXIT")
      } else if (dwellMode == DwellMode.TIMER && DwellRules.isDue(g, now)) {
        apply(row, g, DwellRules.decideDue(g, fix, now), fix, null, now, ctx, false, "DWELL")
      }
    }
  }

  /** Commits [d] for [row], then sends the events. A failed commit sends none. */
  private fun apply(
    row: GeofenceTransitionRow,
    g: TGeofence,
    decision: TDecision,
    fix: TFix?,
    trigger: TFix?,
    deliveredAtMs: Long,
    ctx: GeofenceRecordContext,
    clearInitial: Boolean,
    action: String,
  ) {
    // NATIVE leaves dwell to the OS; a pending-exit result may still carry CANCEL.
    val d = if (dwellMode == DwellMode.NATIVE) decision.copy(dwell = DwellChange.KEEP, dwellDueAtMs = null) else decision
    val def = row.stored.definition
    val built = d.emits.map { GeofenceRecord.build(it.fix, it.action, def.identifier, def.extras, deliveredAtMs, ctx) }
    val plan = GeofenceCommitPlan.of(row, d, nowMs(), built.mapNotNull { it.second }, clearInitial, trigger)
    if (plan != null && !commit(plan, row.stored.id, ctx)) return
    d.emits.forEachIndexed { i, emit ->
      events.geofence(GeofenceEventPayload.geofence(def.identifier, emit.action.name, built[i].first, def.extras, deliveredAtMs))
    }
    val reason = d.reject
    if (reason != null && fix != null) {
      events.locationFilter(GeofenceEventPayload.reject(GeofenceRecord.locationMap(fix, deliveredAtMs, ctx), reason, fix.accuracy, def.identifier, action))
    }
  }
}
