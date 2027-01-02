package wisetracker.core

/**
 * Where a foreground-service launch request came from. [canWait] says whether pausing briefly
 * before the start is safe (the process lives long enough); [permitsBackgroundStart] says whether
 * Android lets an app that is not visible start a foreground service from this source.
 */
enum class LaunchSource(val canWait: Boolean, val permitsBackgroundStart: Boolean) {
  APP_FOREGROUND(canWait = true, permitsBackgroundStart = true),
  BOOT(canWait = true, permitsBackgroundStart = true),
  PACKAGE_REPLACED(canWait = true, permitsBackgroundStart = true),
  SERVICE_RESTART(canWait = true, permitsBackgroundStart = true),
  NOTIFICATION(canWait = true, permitsBackgroundStart = true),
  ACTIVITY_TRANSITION(canWait = false, permitsBackgroundStart = true),
  GEOFENCE(canWait = false, permitsBackgroundStart = true),
  EXACT_ALARM(canWait = false, permitsBackgroundStart = true),
  // Allowed for an app exempt from battery limits; for any other the OS refuses and the request is kept for a retry.
  MOTION_SENSOR(canWait = false, permitsBackgroundStart = true),
  INEXACT_ALARM(canWait = false, permitsBackgroundStart = false),
  LOCATION_UPDATE(canWait = false, permitsBackgroundStart = false),
  WORKER(canWait = false, permitsBackgroundStart = false),
}

/** One request to bring the foreground service up. Holds ids only, never a coordinate. */
data class LaunchRequest(val requestId: String, val transitionId: Long, val source: LaunchSource)

/** A saved request. [delayUsed] and [failed] survive a process restart. */
data class PendingLaunch(
  val request: LaunchRequest,
  val delayUsed: Boolean = false,
  val failed: Boolean = false,
)

enum class StartResult { STARTED, NOT_ALLOWED, SECURITY }

/** Saved requests; must survive a process restart. */
interface PendingLaunchStore {
  fun upsert(pending: PendingLaunch)

  fun delete(requestId: String)

  fun all(): List<PendingLaunch>
}

interface FgsPermissions {
  /** The manifest declares the foreground service and its location type. */
  fun manifestAllowsLocationService(): Boolean

  /** The runtime location grants are enough to start a location service in this visibility. */
  fun canStartLocationService(appVisible: Boolean): Boolean
}

interface ForegroundServiceStarter {
  fun start(request: LaunchRequest): StartResult

  fun stop()
}

/** The runtime side of a launch: is it still wanted, and what happened. */
interface LaunchController {
  fun stillNeeds(request: LaunchRequest): Boolean

  fun onReady(transitionId: Long)

  fun onDenied(transitionId: Long)
}

/** Holds background work while a launch is in flight. A no-op until Milestone 11. */
interface HeadlessGate {
  fun pause(queueId: String)

  fun resume(queueId: String)
}

interface SignificantChangesPort {
  fun startIfAllowed()
}

interface AppVisibility {
  val isVisible: Boolean
}

interface ProcessInfo {
  val isColdProcess: Boolean
}

/**
 * Starts the location foreground service safely. Every entry point runs on the injected serial
 * [executor]. State lives in the [store], so a new gate after a process restart sees the same
 * pending requests.
 */
class FgsLaunchGate(
  private val store: PendingLaunchStore,
  private val permissions: FgsPermissions,
  private val starter: ForegroundServiceStarter,
  private val controller: LaunchController,
  private val headless: HeadlessGate,
  private val significantChanges: SignificantChangesPort,
  private val visibility: AppVisibility,
  private val process: ProcessInfo,
  private val executor: (() -> Unit) -> Unit,
  private val timers: LocationTimerScheduler,
  private val coldStartDelayMs: Long = DEFAULT_COLD_START_DELAY_MS,
  private val watchdogMs: Long = DEFAULT_WATCHDOG_MS,
) {
  /** True once the manifest was found unable to run a location service. */
  @Volatile var degraded: Boolean = false
    private set

  private val starting = mutableSetOf<String>()
  private val deniedReported = mutableSetOf<String>()
  private val readyIds = mutableSetOf<String>()
  private var stopRequested = false
  private val watchdogs = mutableMapOf<String, CancellableTimer>()

  /** Saves the request, holds headless work, arms the watchdog and tries to start the service. */
  fun request(request: LaunchRequest) {
    executor {
      val pending = PendingLaunch(request)
      store.upsert(pending)
      headless.pause(request.requestId)
      armWatchdog(request.requestId)
      launch(pending, request.source)
    }
  }

  /**
   * Retries the saved requests. Does nothing unless [source] may start a service from the
   * background or the app is visible.
   */
  fun retryPending(source: LaunchSource) {
    executor {
      if (!source.permitsBackgroundStart && !visibility.isVisible) return@executor
      for (pending in store.all()) {
        val id = pending.request.requestId
        if (id in starting) continue
        headless.pause(id)
        armWatchdog(id)
        launch(pending, source)
      }
    }
  }

  /**
   * The service reached the foreground. A late call (after the watchdog) still matches the saved
   * request; an unknown id is only remembered as ready.
   */
  fun onForegroundReady(requestId: String) {
    executor {
      readyIds.add(requestId)
      starting.remove(requestId)
      val saved = savedRequest(requestId)
      if (saved != null) {
        controller.onReady(saved.request.transitionId)
        complete(requestId)
      } else {
        settleStop()
      }
    }
  }

  /** The service could not be promoted to the foreground: handled like a refused start. */
  fun onPromotionFailed(requestId: String) {
    executor {
      if (savedRequest(requestId) != null) fail(requestId) else starting.remove(requestId)
      settleStop()
    }
  }

  /** Stops the service now, or as soon as the launch in flight has resolved. */
  fun requestStop() {
    executor {
      stopRequested = true
      settleStop()
    }
  }

  fun isReady(requestId: String): Boolean = requestId in readyIds

  fun pending(): List<PendingLaunch> = store.all()

  private fun armWatchdog(requestId: String) {
    watchdogs.remove(requestId)?.cancel()
    watchdogs[requestId] = timers.schedule(watchdogMs) { executor { onWatchdog(requestId) } }
  }

  /** The launch did not resolve in time: let headless work run, keep the request for a retry. */
  private fun onWatchdog(requestId: String) {
    watchdogs.remove(requestId)
    if (savedRequest(requestId) == null) return
    starting.remove(requestId)
    headless.resume(requestId)
    settleStop()
  }

  private fun savedRequest(requestId: String): PendingLaunch? =
    store.all().firstOrNull { it.request.requestId == requestId }

  private fun settleStop() {
    if (!stopRequested || starting.isNotEmpty()) return
    stopRequested = false
    starter.stop()
  }

  private fun launch(pending: PendingLaunch, source: LaunchSource) {
    val request = pending.request
    if (starting.isNotEmpty()) return
    val needed =
      try {
        controller.stillNeeds(request)
      } catch (_: Exception) {
        // The runtime did not answer: keep the request for the next retry and start nothing.
        watchdogs.remove(request.requestId)?.cancel()
        headless.resume(request.requestId)
        return
      }
    if (!needed) {
      complete(request.requestId)
      return
    }
    if (!permissions.manifestAllowsLocationService()) {
      degraded = true
      significantChanges.startIfAllowed()
      complete(request.requestId)
      return
    }
    if (!permissions.canStartLocationService(visibility.isVisible)) {
      defer(pending)
      return
    }
    if (process.isColdProcess && source.canWait && !pending.delayUsed) {
      val used = pending.copy(delayUsed = true)
      store.upsert(used)
      timers.schedule(coldStartDelayMs) {
        executor { savedRequest(request.requestId)?.let { launch(it, source) } }
      }
      return
    }
    // A temporary geofence could be armed here as a workaround for refused starts (off by default).
    starting.add(request.requestId)
    when (starter.start(request)) {
      StartResult.STARTED -> Unit
      StartResult.NOT_ALLOWED,
      StartResult.SECURITY -> fail(request.requestId)
    }
  }

  /** The start was refused or the promotion failed: remember it and wait for the next retry. */
  private fun fail(requestId: String) {
    starting.remove(requestId)
    val saved = savedRequest(requestId) ?: return
    val failed = saved.copy(failed = true)
    store.upsert(failed)
    defer(failed)
  }

  /** Keeps the request saved, tells the runtime once, and lets headless work run again. */
  private fun defer(pending: PendingLaunch) {
    val request = pending.request
    if (deniedReported.add(request.requestId)) controller.onDenied(request.transitionId)
    watchdogs.remove(request.requestId)?.cancel()
    headless.resume(request.requestId)
  }

  /** The request is settled: forget it, stop its watchdog and let headless work run. */
  private fun complete(requestId: String) {
    starting.remove(requestId)
    store.delete(requestId)
    watchdogs.remove(requestId)?.cancel()
    headless.resume(requestId)
    launchWaiting()
    settleStop()
  }

  /**
   * Requests made while another launch was starting were left waiting. Launches the first of them
   * that has not been refused or deferred (those wait for [retryPending]).
   */
  private fun launchWaiting() {
    if (starting.isNotEmpty()) return
    for (pending in store.all()) {
      val id = pending.request.requestId
      if (pending.failed || id in deniedReported) continue
      headless.pause(id)
      armWatchdog(id)
      launch(pending, pending.request.source)
      if (starting.isNotEmpty()) return
    }
  }

  companion object {
    const val DEFAULT_COLD_START_DELAY_MS = 1_000L
    const val DEFAULT_WATCHDOG_MS = 10_000L
  }
}
