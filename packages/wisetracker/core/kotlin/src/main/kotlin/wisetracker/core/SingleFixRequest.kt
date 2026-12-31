package wisetracker.core

/** Something running that can be stopped. [cancel] may be called more than once. */
fun interface Cancellable {
  fun cancel()
}

/**
 * One high-accuracy fix through the [LocationHub] (slice 10.2c design section 1), shared by the motion executor and the geofence
 * fresh-fix port. One lease and one timer per request. Never logs or keeps a coordinate beyond the callback.
 */
object SingleFixRequest {
  /** What motion has always asked for: HIGH, no distance filter, one second, background allowed, identical fixes kept. */
  val HIGH_ONE_SECOND =
    LocationStreamSettings(
      accuracy = DesiredAccuracy.HIGH,
      distanceFilterMeters = 0.0,
      intervalMs = 1_000L,
      fastestIntervalMs = -1L,
      deferTimeMs = 0L,
      allowsBackgroundUpdates = true,
      allowIdenticalLocations = true,
      enforceClientIntervalThrottle = false,
    )

  /**
   * Starts the request. [done] runs once: with the first fix whose accuracy is at most [targetAccuracyM], else with the best valid fix
   * at [timeoutMs] or on a hub error, else with null. The lease and timer are released before [done] runs. [Cancellable.cancel]
   * releases them and [done] never runs. [done] may run before this returns (a fix the hub already holds).
   */
  fun start(
    hub: LocationHub,
    owner: String,
    settings: LocationStreamSettings,
    timer: LocationTimerScheduler,
    timeoutMs: Long,
    targetAccuracyM: Double,
    done: (LocationFix?) -> Unit,
  ): Cancellable {
    val lock = Any()
    var settled = false
    var best: LocationFix? = null
    var leaseId: String? = null
    var timerHandle: CancellableTimer? = null

    fun release() {
      val lease = synchronized(lock) { leaseId.also { leaseId = null } }
      val t = synchronized(lock) { timerHandle.also { timerHandle = null } }
      t?.cancel()
      lease?.let { hub.release(it) }
    }

    fun finish(fix: LocationFix?) {
      synchronized(lock) {
        if (settled) return
        settled = true
      }
      release()
      done(fix)
    }

    val lease =
      hub.acquire(
        owner = owner,
        settings = settings,
        onLocation = { fix ->
          val good =
            synchronized(lock) {
              if (settled || !fix.isValid) return@synchronized false
              val prev = best
              if (prev == null || fix.accuracy < prev.accuracy) best = fix
              fix.accuracy <= targetAccuracyM
            }
          if (good) finish(fix)
        },
        onError = { finish(synchronized(lock) { best }) },
      )
    val scheduled = timer.schedule(timeoutMs) { finish(synchronized(lock) { best }) }
    val alreadySettled =
      synchronized(lock) {
        if (!settled) {
          leaseId = lease.leaseId
          timerHandle = scheduled
        }
        settled
      }
    if (alreadySettled) {
      // A fix the hub held settled the request before the lease and timer were stored: release them here.
      scheduled.cancel()
      hub.release(lease.leaseId)
    }
    return Cancellable {
      val wasSettled = synchronized(lock) { settled.also { settled = true } }
      if (!wasSettled) release()
    }
  }
}

/** [FreshFixPort] over the hub: one [SingleFixRequest] per call, a [fallback] when there is no fix (decision 3). */
class HubFreshFixPort(
  private val hub: LocationHub,
  private val timer: LocationTimerScheduler,
  private val owner: String = "geofence-fresh-fix",
  private val timeoutMs: Long = 10_000L,
  private val target: Double = 20.0,
  private val fallback: (() -> TFix?)? = null,
  private val log: GeofenceLog? = null,
) : FreshFixPort {
  override fun request(done: (TFix?) -> Unit) {
    SingleFixRequest.start(hub, owner, SingleFixRequest.HIGH_ONE_SECOND, timer, timeoutMs, target) { fix ->
      val mapped = fix?.let { TFix(it.latitude, it.longitude, it.accuracy, it.timestampMs) }
      val used = mapped ?: fallback?.invoke()
      log?.line("geofence fresh fix: result=" + if (mapped != null) "fix" else if (used != null) "fallback" else "none")
      done(used)
    }
  }
}
