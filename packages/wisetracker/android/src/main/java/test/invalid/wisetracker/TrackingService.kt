package test.invalid.wisetracker

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import wisetracker.core.DiagLine
import wisetracker.core.EngineLog
import wisetracker.core.LaunchSource
import wisetracker.core.ServiceStartDecision
import wisetracker.core.Status

/**
 * The foreground service (type location) that keeps the process alive while a journey is live or
 * the tracking runtime is moving, and shows the ongoing notification. One service serves both: the
 * journey API (with its End action) and the runtime, which starts it through the FgsLaunchGate.
 * A journey alone is not sticky: if Android ends it, nothing restarts it and the next process
 * offers only End. While the runtime wants the service it is sticky, and a restart with no intent
 * restores the runtime. Every start reaches startForeground; the location updates and the journey
 * logic live in TrackerHost. The time limit alarm also arrives here (ACTION_LIMIT).
 */
class TrackingService : Service() {
  private var cachedKey: String? = null
  private var cachedNotification: Notification? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    running = true
    TrackerHost.get(this).diag?.log(DiagLine.service("start"))
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val action = intent?.action
    val systemRestart = intent == null
    val launchId = intent?.getStringExtra(EXTRA_LAUNCH_ID)
    // A fresh process (system restart, a runtime launch, End action, limit alarm) has not read the runtime state yet:
    // assume it still wants the service until the restore below says otherwise.
    val runtimeRestored = FgsWiring.stateKnown
    if (!runtimeRestored && (intent == null || launchId != null || action == ACTION_END || action == ACTION_LIMIT)) {
      FgsWiring.runtimeWantsService = true
    }
    val host = TrackerHost.get(this)
    host.ensureLaunched()
    when (action) {
      ACTION_END -> host.endFromNotification()
      ACTION_LIMIT -> host.limitReached()
    }
    val journeyWants = host.serviceWanted()
    val runtimeWants = FgsWiring.runtimeWantsService
    // Promote first: the system allows only a few seconds, and the runtime (keystore, database,
    // location client) is built after this.
    if (action == ACTION_START || launchId != null || intent == null || journeyWants || runtimeWants) {
      val journeyStatus = host.runner.current?.status
      val forJourney = action == ACTION_START || journeyWants
      val status = journeyStatus ?: Status.ACTIVE
      try {
        ServiceCompat.startForeground(
          this, TrackingNotification.ID, notificationFor(forJourney, status),
          ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
        )
        if (forJourney) host.notificationPosted(status)
      } catch (e: Exception) {
        host.diag?.log(DiagLine.error(host.runner.current?.id, "FOREGROUND_REFUSED"))
        if (launchId != null) FgsWiring.gate?.onPromotionFailed(launchId)
        stopSelf()
        // Only a journey must not stay active; a runtime launch reports through the gate.
        if (forJourney) host.trackingFailed()
        return START_NOT_STICKY
      }
    }
    val runtime =
      try {
        RuntimeHolder.get(this)
      } catch (e: Exception) {
        host.diag?.log(DiagLine.error(host.runner.current?.id, "RUNTIME_UNAVAILABLE"))
        FgsWiring.runtimeWantsService = false
        FgsWiring.stateKnown = true
        null
      }
    val plan =
      if (runtime == null) ServiceStartDecision.decide(false, journeyWants, false)
      else ServiceStartDecision.decide(intent == null, journeyWants, runtimeWants, runtimeRestored)
    if (runtime != null) {
      val gate = FgsWiring.gate
      if (launchId != null) gate?.onForegroundReady(launchId)
      plan.restoreReason?.let { reason ->
        runtime.restore(reason).whenComplete { _, err ->
          // A sticky restart is a process start too: rows recovered at open get their drain.
          AndroidSync.requestAfterRestore(err)
          if (err == null && systemRestart) {
            // The system restarted this process (a null intent): its first restore, so the restore policy runs
            // (Decision 11) and entries an earlier wake left behind replay, oldest first, off the runtime
            // queue. Only then do pending launches retry. A failed restore skips the policy: it would clean up
            // on defaults.
            SavedCommandRunner.pool.execute {
              runCatching { AndroidRestore.afterServiceRestart(applicationContext) }
              gate?.retryPending(LaunchSource.SERVICE_RESTART)
            }
          } else {
            gate?.retryPending(LaunchSource.SERVICE_RESTART)
          }
          FgsWiring.refreshAfterRestore(this, runtime)
        }
      }
    }
    if (plan.stopSelf) {
      stopForeground(STOP_FOREGROUND_REMOVE)
      stopSelf(startId)
    }
    return if (plan.sticky) START_STICKY else START_NOT_STICKY
  }

  /** Builds a notification only when what it shows changes; repeated starts reuse the last one. */
  private fun notificationFor(forJourney: Boolean, status: Status): Notification {
    val key = if (forJourney) "journey:$status" else "runtime"
    cachedNotification?.takeIf { cachedKey == key }?.let { return it }
    val built = if (forJourney) TrackingNotification.build(this, status) else TrackingNotification.buildRuntime(this)
    cachedKey = key
    cachedNotification = built
    return built
  }

  override fun onDestroy() {
    running = false
    TrackerHost.get(this).apply {
      diag?.log(DiagLine.service("stop"))
      serviceStopped()
    }
    // The process may be cached or killed right after the service stops: give the log writer a moment to store what is queued.
    EngineLog.current.flush(AndroidEngineLog.STOP_FLUSH_TIMEOUT_MS)
    stopForeground(STOP_FOREGROUND_REMOVE)
    super.onDestroy()
  }

  companion object {
    const val ACTION_START = "test.invalid.wisetracker.START"
    const val ACTION_END = "test.invalid.wisetracker.END"
    const val ACTION_LIMIT = "test.invalid.wisetracker.LIMIT"

    /** The runtime asks for the service (through the launch gate). */
    const val ACTION_RUNTIME = "test.invalid.wisetracker.RUNTIME"

    /** The id of the saved launch request this start answers. */
    const val EXTRA_LAUNCH_ID = "test.invalid.wisetracker.LAUNCH_ID"

    @Volatile var running = false

    fun startIntent(context: Context): Intent =
      Intent(context, TrackingService::class.java).setAction(ACTION_START)
  }
}
