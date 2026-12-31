package test.invalid.wisetracker

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import expo.modules.interfaces.permissions.Permissions
import expo.modules.interfaces.permissions.PermissionsResponse
import wisetracker.core.AccessLevel
import wisetracker.core.DiagLine
import wisetracker.core.DiagSink
import wisetracker.core.FixIntake
import wisetracker.core.FixSaver
import wisetracker.core.Gap
import wisetracker.core.JourneyCore
import wisetracker.core.JourneyError
import wisetracker.core.JourneyRecord
import wisetracker.core.JourneyResult
import wisetracker.core.JourneyRunner
import wisetracker.core.ChangeGate
import wisetracker.core.JourneyStore
import wisetracker.core.LimitAlarm
import wisetracker.core.LimitAlarmSync
import wisetracker.core.MainThreadGate
import wisetracker.core.ServiceAction
import wisetracker.core.ServiceSync
import wisetracker.core.PortFailure
import wisetracker.core.RawFix
import wisetracker.core.SpaceCheck
import wisetracker.core.Status
import wisetracker.core.TrackerEvents

/**
 * One tracker per process: wires the platform adapters to the journey runner and forwards events.
 * Main thread only. The Expo module attaches to it, so a JavaScript reload keeps the same journey.
 * Same design as the iOS TrackerHost.
 */
class TrackerHost private constructor(private val app: Application) : TrackerEvents {
  companion object {
    /** Longest time limit the host allows until the host can configure it (spec default: 12 hours). */
    const val MAX_LIMIT_MS = 12L * 60 * 60 * 1000

    /** Until milestone 2 adds the trusted time check, every journey starts with this source. */
    const val TIME_SOURCE = "development"

    @Volatile private var instance: TrackerHost? = null

    fun get(context: Context): TrackerHost =
      instance ?: synchronized(this) {
        instance ?: TrackerHost(context.applicationContext as Application).also { instance = it }
      }
  }

  private val isRelease = (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0
  private val clock = MonotonicClock()
  private val tracker = LocationTracker(app)
  private val keys = JourneyKeys()
  private val opened: OpenedStores? =
    // No fallback folder: if the library folder can't be created, start is refused.
    StoreBootstrap.open({ LocationStore.defaultDirectory(app) }, keys)
  val runner: JourneyRunner
  private val intake: FixIntake

  /** Diagnostics lines (tag WiseTracker); null unless the build is debuggable. */
  val diag: DiagSink? = if (isRelease) null else AndroidDiag
  private var emit: ((String, Map<String, Any?>) -> Unit)? = null
  private val handler = Handler(Looper.getMainLooper())
  private var timerOn = false
  private var launched = false
  private var lastSystem: Pair<Boolean, AccessLevel>? = null
  private val alarmSync = LimitAlarmSync(AndroidLimitAlarm(app))
  private val postedStatus = ChangeGate<Status>()

  /** The runtime notification replaced the journey one, so it is not posted again on every sync. */
  private var runtimeNotificationPosted = false

  /** The deadline of a journey that is starting (the core has not returned its record yet). */
  private var startingDeadlineMs: Long? = null

  init {
    val stateStore: JourneyStore = opened?.state ?: UnavailableStateStore
    val space: SpaceCheck = opened?.state ?: UnavailableStateStore
    val saver: FixSaver = opened?.let { LocationFixSaver(it.locations) } ?: UnavailableSaver
    val core = JourneyCore(clock, stateStore, keys, tracker, space, isRelease)
    runner = JourneyRunner(core, clock, saver, this, diag)
    intake = FixIntake(runner, { tracker.stopTracking() }, { afterCommand() })
    tracker.diag = diag
    diag?.log(DiagLine.processStart(android.os.Process.myPid()))
    tracker.onFailure = { trackingFailed() }
    tracker.deadlineMs = { startingDeadlineMs ?: runner.current?.deadlineMs }
    val filter =
      IntentFilter().apply {
        addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
        addAction(LocationManager.MODE_CHANGED_ACTION)
      }
    val receiver =
      object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = systemChanged()
      }
    if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    else app.registerReceiver(receiver, filter)
  }

  /** The first call in a process is the process's launch: a new process never records. */
  fun ensureLaunched() {
    MainThread.gate.assertOn()
    if (launched) return
    launched = true
    runner.onLaunch(true)
    systemChanged()
  }

  /** Called by the module when it is created. */
  fun attach(emit: (String, Map<String, Any?>) -> Unit) {
    MainThread.gate.assertOn()
    this.emit = emit
    if (launched) runner.onLaunch(false) else ensureLaunched()
    updateTimer()
    systemChanged()
  }

  fun detach() {
    MainThread.gate.assertOn()
    emit = null
  }

  // MARK: Commands

  fun start(id: String, owner: String, timeLimitMs: Long): Map<String, Any?> {
    MainThread.gate.assertOn()
    if (opened == null) throw TrackerError("STORE_UNAVAILABLE")
    ensureLaunched()
    startingDeadlineMs = clock.nowMs() + timeLimitMs
    val result =
      try {
        runner.start(id, owner, timeLimitMs, MAX_LIMIT_MS, tracker.accessLevel, TIME_SOURCE)
      } finally {
        startingDeadlineMs = null
      }
    afterCommand()
    return json(result)
  }

  fun end(id: String): Map<String, Any?> {
    MainThread.gate.assertOn()
    ensureLaunched()
    val result = runner.end(id)
    afterCommand()
    return json(result)
  }

  fun resume(id: String): Map<String, Any?> {
    MainThread.gate.assertOn()
    ensureLaunched()
    val result = runner.resume(id)
    afterCommand()
    return json(result)
  }

  fun status(): Map<String, Any?>? {
    MainThread.gate.assertOn()
    ensureLaunched()
    runner.tick("status")
    afterCommand()
    return runner.current?.let { statusJson(it) }
  }

  /** The End action of the notification: ends the journey here, without JavaScript. */
  fun endFromNotification() {
    MainThread.gate.assertOn()
    val id = runner.current?.id ?: return
    runner.end(id)
    afterCommand()
  }

  /** The alarm at the time limit went off: end the journey natively if it is due. */
  fun limitReached() {
    MainThread.gate.assertOn()
    diag?.log(DiagLine.limitAlarm(clock.nowMs(), runner.current?.deadlineMs ?: -1))
    runner.tick("alarm")
    afterCommand()
  }

  /**
   * The platform could not start or keep location updates after the request was accepted (the
   * service refused to start foreground, or the updates request failed): pause, never stay active.
   */
  fun trackingFailed() {
    MainThread.gate.assertOn()
    runner.onTrackingFailed()
    afterCommand()
  }

  /** The service posted (or reposted) its notification for this status. */
  fun notificationPosted(status: Status) {
    runtimeNotificationPosted = false
    postedStatus.changed(status)
  }

  fun serviceStopped() {
    runtimeNotificationPosted = false
    postedStatus.reset()
  }

  /** The journey is live and the service should keep running (an ending one retries its save). */
  fun serviceWanted(): Boolean =
    when (runner.current?.status) {
      Status.ACTIVE, Status.PAUSED, Status.ENDING -> true
      else -> false
    }

  val notificationsAllowed: Boolean
    get() = app.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

  /**
   * Two steps, as Android requires: foreground location (plus notifications) first, then
   * background location on its own. Answers with the level and whether it is precise.
   */
  fun requestAccess(permissions: Permissions?, always: Boolean, completion: (Map<String, Any?>) -> Unit) {
    MainThread.gate.assertOn()
    fun state(): Map<String, Any?> =
      mapOf(
        "level" to tracker.accessLevel.wire,
        "precise" to tracker.precise,
        "notificationsAllowed" to notificationsAllowed,
      )

    fun granted(p: String) = app.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
    fun ask(list: List<String>, then: () -> Unit) {
      if (permissions == null || list.isEmpty()) {
        then()
        return
      }
      permissions.askForPermissions({ _: Map<String, PermissionsResponse> -> then() }, *list.toTypedArray())
    }

    val first = mutableListOf<String>()
    if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
      first.add(Manifest.permission.ACCESS_FINE_LOCATION)
      first.add(Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
      first.add(Manifest.permission.POST_NOTIFICATIONS)
    }
    ask(first) {
      val needBackground =
        always && granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
          !granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
      if (needBackground) {
        ask(listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
          systemChanged()
          completion(state())
        }
      } else {
        systemChanged()
        completion(state())
      }
    }
  }

  fun locations(owner: String, journeyId: String): List<Map<String, Any?>> {
    MainThread.gate.assertOn()
    val store = opened?.locations ?: throw TrackerError("STORE_UNAVAILABLE")
    try {
      return store.read(owner, journeyId).map {
        mapOf(
          "id" to it.id,
          "journeyId" to it.journeyId,
          "recordedAtMs" to it.details.wallTimeMs,
          "latitude" to it.details.latitude,
          "longitude" to it.details.longitude,
          "horizontalAccuracyM" to it.details.accuracyM,
        )
      }
    } catch (e: Exception) {
      throw TrackerError(JourneyError.STORE_UNREADABLE.name)
    }
  }

  // MARK: Platform input

  /** Fixes from the location broadcast, in order. The core rejects any that arrive after End or the limit. */
  fun onFixes(locations: List<android.location.Location>, receivedProtectedMs: Long, receivedWallMs: Long) {
    MainThread.gate.assertOn()
    diag?.log(DiagLine.delivery("receiver", locations.size))
    intake.onFixes(locations.map { LocationConverter.rawFix(it, receivedProtectedMs, receivedWallMs) })
  }

  /** Location Services or a permission may have changed: tell the core, as the iOS host does. */
  fun systemChanged() {
    MainThread.gate.assertOn()
    val system = Pair(tracker.locationServicesOn, tracker.accessLevel)
    if (system == lastSystem) return
    lastSystem = system
    runner.onSystemState(system.first, system.second)
    afterCommand()
  }

  private fun afterCommand() {
    updateTimer()
    alarmSync.sync(runner.current)
    syncService()
  }

  private fun live(): Boolean =
    when (runner.current?.status) {
      Status.ACTIVE, Status.PAUSED, Status.NEEDS_RESUME, Status.ENDING -> true
      else -> false
    }

  private val tickRunnable =
    object : Runnable {
      override fun run() {
        timerOn = false
        val system = Pair(tracker.locationServicesOn, tracker.accessLevel)
        if (system != lastSystem) systemChanged()
        runner.tick()
        afterCommand()
      }
    }

  /**
   * Ticks every second while a journey is live, so the time limit and delays are seen even when no
   * fix arrives. Stops when there is nothing to watch.
   */
  private fun updateTimer() {
    if (live() && !timerOn) {
      timerOn = true
      handler.postDelayed(tickRunnable, 1000)
    } else if (!live() && timerOn) {
      handler.removeCallbacks(tickRunnable)
      timerOn = false
    }
  }

  /** Keeps the service and its notification in step with the journey. */
  private fun syncService() {
    val nm = app.getSystemService(NotificationManager::class.java)
    for (action in ServiceSync.actions(serviceWanted(), TrackingService.running, FgsWiring.runtimeWantsService)) {
      when (action) {
        ServiceAction.POST_IF_CHANGED -> {
          val status = runner.current?.status ?: continue
          // Re-post only when what the notification shows changes.
          runtimeNotificationPosted = false
          if (postedStatus.changed(status)) nm.notify(TrackingNotification.ID, TrackingNotification.build(app, status))
        }
        // The journey is over but the runtime keeps the service: swap the End notification for the runtime one.
        ServiceAction.REPOST_RUNTIME_NOTIFICATION -> {
          if (!runtimeNotificationPosted) {
            runtimeNotificationPosted = true
            postedStatus.reset()
            nm.notify(TrackingNotification.ID, TrackingNotification.buildRuntime(app))
          }
        }
        ServiceAction.STOP_SERVICE -> app.stopService(Intent(app, TrackingService::class.java))
        // Also clears a stale notification that was never (or is no longer) a foreground one.
        ServiceAction.CANCEL_NOTIFICATION -> {
          nm.cancel(TrackingNotification.ID)
          postedStatus.reset()
          runtimeNotificationPosted = false
        }
      }
    }
  }

  // MARK: TrackerEvents

  override fun status(record: JourneyRecord) {
    emit?.invoke("status", statusJson(record))
  }

  override fun location(journeyId: String, count: Int, recordedAtMs: Long, ageMs: Long) {
    emit?.invoke(
      "location",
      mapOf("journeyId" to journeyId, "count" to count, "recordedAtMs" to recordedAtMs, "ageMs" to ageMs),
    )
  }

  override fun gap(journeyId: String, gap: Gap) {
    emit?.invoke("gap", mapOf("journeyId" to journeyId) + gapJson(gap))
  }

  override fun error(journeyId: String, code: String) {
    emit?.invoke("error", mapOf("journeyId" to journeyId, "code" to code))
  }

  override fun delayed(journeyId: String, sinceMs: Long) {
    emit?.invoke("delayed", mapOf("journeyId" to journeyId, "sinceMs" to sinceMs))
  }

  // MARK: JSON shapes (types.ts)

  private fun gapJson(g: Gap): Map<String, Any?> =
    mapOf("fromMs" to g.fromMs, "toMs" to g.toMs, "reason" to g.reason.wire)

  fun statusJson(r: JourneyRecord): Map<String, Any?> =
    mapOf(
      "id" to r.id,
      "owner" to r.owner,
      "status" to r.status.wire,
      "mode" to r.mode?.wire,
      "pauseReason" to r.pauseReason?.wire,
      "needsResume" to r.needsResume,
      "offers" to r.offers.map { it.wire },
      "startedAtMs" to r.startedAtMs,
      "deadlineMs" to r.deadlineMs,
      "lastLocationAtMs" to r.lastLocationAtMs,
      "gaps" to r.gaps.map { gapJson(it) },
      "endReason" to r.endReason?.wire,
      "savedCount" to runner.savedLocationCount,
      // Android only: false means the End action may be hidden (notifications refused).
      "notificationsAllowed" to notificationsAllowed,
    )

  /** A failed command throws its stable error code; a successful one returns the journey status. */
  private fun json(result: JourneyResult): Map<String, Any?> {
    result.error?.let { throw TrackerError(it.name) }
    val state = result.state ?: throw TrackerError(JourneyError.NOT_FOUND.name)
    return statusJson(state)
  }
}

/** Stands in when the library folder could not be created: nothing is ever saved or loaded. */
private object UnavailableStateStore : JourneyStore, SpaceCheck {
  override fun save(record: JourneyRecord) = throw PortFailure()
  override fun load(): JourneyRecord? = throw PortFailure()
  override fun clear() = throw PortFailure()
  override fun endSpaceReserved() = false
}

/** Stands in when the location database could not be opened: every save fails (a gap, never plaintext). */
private object UnavailableSaver : FixSaver {
  override fun save(fix: RawFix, owner: String, journeyId: String, savedAtMs: Long) = throw PortFailure()
  override fun count(owner: String, journeyId: String) = 0
}

/** The one thread the journey runner lives on: the main thread. */
object MainThread {
  val gate =
    MainThreadGate(
      { Looper.myLooper() == Looper.getMainLooper() },
      { Handler(Looper.getMainLooper()).post(it) },
    )
}

/**
 * Ends a journey at its time limit even when the phone sleeps with no fixes arriving. Inexact and
 * allowed while idle, so no exact-alarm permission is needed; the gate and the tick still reject
 * late fixes. The deadline is on the protected clock, which is elapsedRealtime.
 */
private class AndroidLimitAlarm(private val app: Application) : LimitAlarm {
  private val manager = app.getSystemService(android.app.AlarmManager::class.java)

  private fun intent() =
    android.app.PendingIntent.getService(
      app, 3, Intent(app, TrackingService::class.java).setAction(TrackingService.ACTION_LIMIT),
      android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
    )

  override fun set(atProtectedMs: Long) {
    manager.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, atProtectedMs, intent())
  }

  override fun cancel() {
    manager.cancel(intent())
  }
}
