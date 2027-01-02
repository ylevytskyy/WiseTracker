package test.invalid.wisetracker

import android.Manifest
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import wisetracker.core.AndroidMotionEffectExecutor
import wisetracker.core.AppVisibility
import wisetracker.core.DefaultLocationTimerScheduler
import wisetracker.core.FgsLaunchGate
import wisetracker.core.FgsPermissions
import wisetracker.core.ForegroundServiceStarter
import wisetracker.core.HeadlessGate
import wisetracker.core.LaunchController
import wisetracker.core.LaunchRequest
import wisetracker.core.LaunchSource
import wisetracker.core.LocationHub
import wisetracker.core.MotionConfig
import wisetracker.core.MotionEffect
import wisetracker.core.MotionInput
import wisetracker.core.MotionPhase
import wisetracker.core.MotionState
import wisetracker.core.NormalizedConfig
import wisetracker.core.TrackingMode
import wisetracker.core.PendingLaunch
import wisetracker.core.PendingLaunchStore
import wisetracker.core.ProcessInfo
import wisetracker.core.ServiceStartDecision
import wisetracker.core.StartResult
import wisetracker.core.SyncTrigger
import wisetracker.core.TrackingRuntimeCore

/** Saved launch requests in SharedPreferences. Holds ids and flags only, never a coordinate. */
class SharedPrefsPendingLaunchStore(private val prefs: SharedPreferences) : PendingLaunchStore {
  @Synchronized
  override fun upsert(pending: PendingLaunch) {
    val items = all().filter { it.request.requestId != pending.request.requestId } + pending
    save(items)
  }

  @Synchronized
  override fun delete(requestId: String) {
    save(all().filter { it.request.requestId != requestId })
  }

  @Synchronized
  override fun all(): List<PendingLaunch> {
    val raw = prefs.getString(KEY, null) ?: return emptyList()
    return try {
      val array = JSONArray(raw)
      (0 until array.length()).mapNotNull { i ->
        val o = array.getJSONObject(i)
        val source = runCatching { LaunchSource.valueOf(o.getString("source")) }.getOrNull() ?: return@mapNotNull null
        PendingLaunch(
          request = LaunchRequest(o.getString("id"), o.getLong("transition"), source),
          delayUsed = o.optBoolean("delayUsed", false),
          failed = o.optBoolean("failed", false),
        )
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  private fun save(items: List<PendingLaunch>) {
    val array = JSONArray()
    for (p in items) {
      array.put(
        JSONObject()
          .put("id", p.request.requestId)
          .put("transition", p.request.transitionId)
          .put("source", p.request.source.name)
          .put("delayUsed", p.delayUsed)
          .put("failed", p.failed)
      )
    }
    // commit(): the gate calls this on its own thread, and the answer must be on disk before it goes on.
    prefs.edit().putString(KEY, array.toString()).commit()
  }

  companion object {
    const val KEY = "pending"
    const val FILE = "wisetracker_fgs_pending"
  }
}

/** Manifest and runtime-grant checks for starting a location foreground service. */
class AndroidFgsPermissions(private val context: Context) : FgsPermissions {
  @Suppress("DEPRECATION")
  override fun manifestAllowsLocationService(): Boolean {
    val requested =
      try {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions
      } catch (_: Exception) {
        null
      }?.toSet() ?: return false
    if (Manifest.permission.FOREGROUND_SERVICE !in requested) return false
    return Build.VERSION.SDK_INT < 34 || FOREGROUND_SERVICE_LOCATION in requested
  }

  override fun canStartLocationService(appVisible: Boolean): Boolean {
    val fineOrCoarse = granted(Manifest.permission.ACCESS_FINE_LOCATION) || granted(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (!fineOrCoarse) return false
    return appVisible || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
  }

  private fun granted(permission: String) =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

  private companion object {
    const val FOREGROUND_SERVICE_LOCATION = "android.permission.FOREGROUND_SERVICE_LOCATION"
  }
}

/** Starts [TrackingService] as a foreground service and turns a refusal into a [StartResult]. */
class AndroidServiceStarter(private val context: Context) : ForegroundServiceStarter {
  override fun start(request: LaunchRequest): StartResult =
    try {
      val intent =
        Intent(context, TrackingService::class.java)
          .setAction(TrackingService.ACTION_RUNTIME)
          .putExtra(TrackingService.EXTRA_LAUNCH_ID, request.requestId)
      ContextCompat.startForegroundService(context, intent)
      StartResult.STARTED
    } catch (_: SecurityException) {
      StartResult.SECURITY
    } catch (_: IllegalStateException) {
      // Includes ForegroundServiceStartNotAllowedException (API 31+).
      StartResult.NOT_ALLOWED
    }

  override fun stop() = FgsWiring.stopServiceIfUnwanted(context)
}

/**
 * The app counts as visible only while its process is in the foreground or visible state. A process
 * that only holds a foreground service ranks lower (importance 125) and counts as hidden. Asked of
 * the system at each call, so it is exact even when asked after the first activity started.
 */
object AppVisibilityTracker : AppVisibility {
  override val isVisible: Boolean
    get() {
      val info = ActivityManager.RunningAppProcessInfo()
      ActivityManager.getMyMemoryState(info)
      return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
        info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }
}

/** The process counts as cold when it started moments ago. */
class AndroidProcessInfo : ProcessInfo {
  override val isColdProcess: Boolean
    get() = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime() < COLD_WINDOW_MS

  private companion object {
    const val COLD_WINDOW_MS = 5_000L
  }
}

/** Headless work is not built until Milestone 11, so holding and releasing it does nothing. */
object NoopHeadlessGate : HeadlessGate {
  override fun pause(queueId: String) = Unit

  override fun resume(queueId: String) = Unit
}

/** Connects the runtime's motion effects to the launch gate and the foreground service. */
internal object FgsWiring {
  @Volatile var gate: FgsLaunchGate? = null
    private set

  /** Whether tracking itself needs the service now; read by [TrackingService] at each start. */
  @Volatile var runtimeWantsService = false

  /** True once this process has read the runtime state (a restore or a motion change). */
  @Volatile var stateKnown = false

  /** The one effect executor of this process; set by [install]. */
  @Volatile var executor: AndroidMotionEffectExecutor? = null
    private set

  fun install(context: Context, runtime: TrackingRuntimeCore, hub: LocationHub, slc: SlcLocationProvider) {
    val app = context.applicationContext as Application
    val launchGate =
      FgsLaunchGate(
        store = SharedPrefsPendingLaunchStore(app.getSharedPreferences(SharedPrefsPendingLaunchStore.FILE, Context.MODE_PRIVATE)),
        permissions = AndroidFgsPermissions(app),
        starter = AndroidServiceStarter(app),
        controller = RuntimeLaunchController(runtime),
        headless = NoopHeadlessGate,
        significantChanges = slc,
        visibility = AppVisibilityTracker,
        process = AndroidProcessInfo(),
        executor = { task -> gateExecutor.execute { task() } },
        timers = DefaultLocationTimerScheduler(),
      )
    gate = launchGate
    val diag = AndroidMotion.diag(app)
    val motion =
      AndroidMotionEffectExecutor(
        runtime = HeartbeatSyncRuntime(runtime),
        locationHub = hub,
        activityRecognition = AndroidActivityRecognitionPort(app, diag),
        geofence = AndroidStationaryGeofencePort(app),
        alarms = AndroidAlarmPort(app),
        alarmStore = SharedPrefsAlarmStore(app.getSharedPreferences(SharedPrefsAlarmStore.FILE, Context.MODE_PRIVATE)),
        watchdogWork = AndroidStationaryWatchdogPort(app, diag),
        slc = slc,
        gate = launchGate,
        visibility = AppVisibilityTracker,
        clock = MonotonicClock(),
        bootIdProvider = { AndroidBootId.current(app) },
        timerScheduler = DefaultLocationTimerScheduler(),
        diag = diag,
        departure = AndroidDepartureSensors(app, AppVisibilityTracker),
      )
    executor = motion
    // Keeps the service bookkeeping around the executor; the executor maps every effect, FGS ones included.
    runtime.onMotionEffects = { effects, state, config ->
      val sticky = MotionConfig.from(config, startMoving = false).notificationSticky
      runtimeWantsService = ServiceStartDecision.runtimeWantsService(state, sticky, geofenceHighAccuracy(config))
      stateKnown = true
      motion.execute(effects, state, config)
      requestGeofenceService(runtime, state)
      // A motion transition just recorded its fix; motionchange bypasses the sync threshold.
      if (effects.any { it is MotionEffect.RecordTransitionFix }) AndroidSync.request(SyncTrigger.MOTION_CHANGE)
    }
    runtime.onElasticityChanged = { motion.handleElasticityChanged(it) }
    runtime.onConfigCommitted = { result, config ->
      if ("app.notification" in result.changedKeys) {
        // Before the executor may ask for the service: a start the runtime does not want stops itself.
        val sticky = MotionConfig.from(config, startMoving = false).notificationSticky
        runtimeWantsService =
          ServiceStartDecision.runtimeWantsService(runtime.currentMotionState, sticky, geofenceHighAccuracy(config))
        stateKnown = true
        if (!runtimeWantsService) stopServiceIfUnwanted(app)
      }
      motion.handleConfigCommitted(result, config)
      if ("geolocation.geofenceModeHighAccuracy" in result.changedKeys) syncGeofenceService(app, runtime, runtime.currentMotionState, config)
    }
  }

  /** Re-reads what the runtime wants after a restore; returns through [stopServiceIfUnwanted]. */
  fun refreshAfterRestore(context: Context, runtime: TrackingRuntimeCore) {
    runtime.motionStateSnapshot().whenComplete { state, err ->
      if (err != null || state == null) {
        // Nothing to go on: stop assuming the runtime wants the service, so it can wind down.
        runtimeWantsService = false
        stateKnown = true
        stopServiceIfUnwanted(context)
        return@whenComplete
      }
      val sticky = MotionConfig.from(runtime.currentConfig, startMoving = false).notificationSticky
      runtimeWantsService = ServiceStartDecision.runtimeWantsService(state, sticky, geofenceHighAccuracy(runtime.currentConfig))
      stateKnown = true
      requestGeofenceService(runtime, state)
      stopServiceIfUnwanted(context)
    }
  }

  /** The option `geolocation.geofenceModeHighAccuracy`; Android only, so no platform check here. */
  fun geofenceHighAccuracy(config: NormalizedConfig): Boolean = (config.valueAt("geolocation.geofenceModeHighAccuracy") as? Boolean) ?: false

  /**
   * Geofences-only mode with high accuracy needs the service. The request goes through the launch gate like tracking's: a start
   * the OS refuses from the background is logged by the gate and retried on the next foreground.
   */
  private fun requestGeofenceService(runtime: TrackingRuntimeCore, state: MotionState) {
    if (!runtimeWantsService || state.phase != MotionPhase.GEOFENCES_ONLY) return
    if (TrackingService.running) {
      // Already in the foreground: nothing to start, so the high-accuracy updates may run.
      runtime.geofenceServiceAccepted()
      return
    }
    val source = runtime.currentWakeSource ?: if (AppVisibilityTracker.isVisible) LaunchSource.APP_FOREGROUND else LaunchSource.LOCATION_UPDATE
    gate?.request(LaunchRequest("fgs-geofence-${state.transitionId}", state.transitionId, source))
  }

  /** The option changed while in geofences-only mode: bring the service up, or let it go. Runs on the runtime queue. */
  private fun syncGeofenceService(app: Application, runtime: TrackingRuntimeCore, state: MotionState, config: NormalizedConfig) {
    if (state.trackingMode != TrackingMode.GEOFENCES) return
    runtimeWantsService = ServiceStartDecision.runtimeWantsService(state, false, geofenceHighAccuracy(config))
    stateKnown = true
    if (runtimeWantsService) requestGeofenceService(runtime, state) else stopServiceIfUnwanted(app)
  }

  /** Stops the service unless a journey or the runtime still needs it. Runs on the main thread. */
  fun stopServiceIfUnwanted(context: Context) {
    val app = context.applicationContext
    MainThread.gate.postAsync {
      if (!runtimeWantsService && !TrackerHost.get(app).serviceWanted()) {
        app.stopService(Intent(app, TrackingService::class.java))
      }
    }
  }

  private val gateExecutor = Executors.newSingleThreadExecutor { Thread(it, "wisetracker-fgs-gate").apply { isDaemon = true } }
}

/** Answers the gate's questions from the runtime and feeds the outcome back as motion input. */
private class RuntimeLaunchController(private val runtime: TrackingRuntimeCore) : LaunchController {
  override fun stillNeeds(request: LaunchRequest): Boolean {
    // Runs on the gate thread, never the runtime queue, so waiting here cannot deadlock.
    val state = runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS)
    val config = runtime.currentConfig
    return ServiceStartDecision.launchStillNeeded(
      state,
      request.transitionId,
      notificationSticky = MotionConfig.from(config, startMoving = false).notificationSticky,
      geofenceHighAccuracy = FgsWiring.geofenceHighAccuracy(config),
      serviceRunning = TrackingService.running,
    )
  }

  override fun onReady(transitionId: Long) {
    runtime.submitMotionInput(MotionInput.ForegroundReady(transitionId))
    // Geofences-only high accuracy starts only after an accepted service start; the runtime ignores this outside that mode.
    runtime.geofenceServiceAccepted()
  }

  override fun onDenied(transitionId: Long) {
    runtime.submitMotionInput(MotionInput.ForegroundDenied(transitionId))
    runtime.geofenceServiceRefused()
  }
}
