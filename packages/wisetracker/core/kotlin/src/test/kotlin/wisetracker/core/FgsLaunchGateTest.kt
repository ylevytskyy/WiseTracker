package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FgsLaunchGateTest {
  private val h = GateHarness()
  private val req = LaunchRequest("r1", 7L, LaunchSource.APP_FOREGROUND)

  @Test
  fun requestRunsOnTheSerialExecutorOnly() {
    h.gate.request(req)
    assertEquals(emptyList(), h.log)
    h.drain()
    assertTrue(h.log.isNotEmpty())
  }

  @Test
  fun requestSavesThePendingLaunchBeforeAnythingElseThenPausesArmsTheWatchdogAndStarts() {
    h.gate.request(req)
    h.drain()
    assertEquals(listOf("store.upsert:r1", "headless.pause:r1", "watchdog.arm", "starter.start:r1"), h.log)
    assertEquals(GateHarness.WATCHDOG_MS, h.timers.scheduled.single().delayMs)
  }

  @Test
  fun aSecondRequestWhileOneIsStartingDoesNotStartTheServiceAgain() {
    h.gate.request(req)
    h.gate.request(LaunchRequest("r2", 8L, LaunchSource.APP_FOREGROUND))
    h.drain()
    assertEquals(1, h.starter.starts.size)
    assertEquals(setOf("r1", "r2"), h.store.items.keys)
  }

  @Test
  fun aRequestTheRuntimeNoLongerNeedsCompletesWithoutStarting() {
    h.controller.needed = false
    h.gate.request(req)
    h.drain()
    assertEquals(0, h.starter.starts.size)
    assertTrue(h.store.items.isEmpty())
    assertTrue(h.timers.scheduled.isEmpty(), "watchdog must be cancelled")
    assertEquals(listOf("r1"), h.headless.resumed)
  }

  @Test
  fun aManifestWithoutLocationServicePermissionsNeverStartsAndFallsBackToSignificantChanges() {
    h.permissions.manifest = false
    h.gate.request(req)
    h.drain()
    assertEquals(0, h.starter.starts.size)
    assertEquals(1, h.significant.calls)
    assertTrue(h.gate.degraded)
    assertTrue(h.store.items.isEmpty())
    assertEquals(listOf("r1"), h.headless.resumed)
  }

  @Test
  fun missingLocationPermissionDefersReportsDeniedKeepsPendingAndResumesHeadless() {
    h.permissions.canStart = false
    h.gate.request(req)
    h.drain()
    assertEquals(0, h.starter.starts.size)
    assertEquals(listOf(7L), h.controller.denied)
    assertEquals(setOf("r1"), h.store.items.keys)
    assertEquals(listOf("r1"), h.headless.resumed)
    assertEquals(listOf(false), h.permissions.visibleArgs)
  }

  @Test
  fun thePermissionCheckSeesWhetherTheAppIsVisible() {
    h.visibility.isVisible = true
    h.permissions.canStart = false
    h.gate.request(req)
    h.drain()
    assertEquals(listOf(true), h.permissions.visibleArgs)
  }

  @Test
  fun aColdProcessWaitsOnceForTheColdStartDelayAndMarksItUsedBeforeTheRetry() {
    h.process.isColdProcess = true
    h.gate.request(req)
    h.drain()
    assertEquals(0, h.starter.starts.size)
    assertTrue(h.store.items.getValue("r1").delayUsed)
    h.timers.scheduled.single { it.delayMs == GateHarness.COLD_DELAY_MS }.block()
    h.drain()
    assertEquals(1, h.starter.starts.size)
  }

  @Test
  fun theColdStartDelayIsNotUsedTwiceForTheSameRequest() {
    h.process.isColdProcess = true
    h.store.upsert(PendingLaunch(req, delayUsed = true))
    h.gate.retryPending(LaunchSource.APP_FOREGROUND)
    h.drain()
    assertEquals(1, h.starter.starts.size)
    assertTrue(h.timers.scheduled.none { it.delayMs == GateHarness.COLD_DELAY_MS })
  }

  @Test
  fun aSourceThatCannotWaitStartsAtOnceEvenInAColdProcess() {
    h.process.isColdProcess = true
    h.gate.request(LaunchRequest("r1", 7L, LaunchSource.GEOFENCE))
    h.drain()
    assertEquals(1, h.starter.starts.size)
  }

  @Test
  fun aRefusedStartMarksTheRequestFailedKeepsItPendingAndReportsDeniedOnce() {
    h.starter.result = StartResult.NOT_ALLOWED
    h.gate.request(req)
    h.drain()
    assertTrue(h.store.items.getValue("r1").failed)
    assertEquals(listOf(7L), h.controller.denied)
    assertEquals(listOf("r1"), h.headless.resumed)
  }

  @Test
  fun aSecurityExceptionOnStartIsTreatedLikeARefusal() {
    h.starter.result = StartResult.SECURITY
    h.gate.request(req)
    h.drain()
    assertTrue(h.store.items.getValue("r1").failed)
    assertEquals(listOf(7L), h.controller.denied)
  }

  @Test
  fun deniedIsReportedOnlyOncePerRequestAcrossRetries() {
    h.permissions.canStart = false
    h.gate.request(req)
    h.drain()
    h.gate.retryPending(LaunchSource.APP_FOREGROUND)
    h.drain()
    assertEquals(listOf(7L), h.controller.denied)
  }

  @Test
  fun retryPendingRunsOnlyWhenTheSourcePermitsABackgroundStartOrTheAppIsVisible() {
    h.permissions.canStart = false
    h.gate.request(req)
    h.drain()
    h.permissions.canStart = true

    h.gate.retryPending(LaunchSource.LOCATION_UPDATE)
    h.drain()
    assertEquals(0, h.starter.starts.size)

    h.visibility.isVisible = true
    h.gate.retryPending(LaunchSource.LOCATION_UPDATE)
    h.drain()
    assertEquals(1, h.starter.starts.size)
  }

  @Test
  fun retryPendingStartsFromASourceThatPermitsBackgroundStartWhileTheAppIsHidden() {
    h.store.upsert(PendingLaunch(req))
    h.gate.retryPending(LaunchSource.GEOFENCE)
    h.drain()
    assertEquals(1, h.starter.starts.size)
  }

  @Test
  fun readyTellsTheRuntimeOnceCompletesTheRequestAndStopsTheWatchdog() {
    h.gate.request(req)
    h.drain()
    h.gate.onForegroundReady("r1")
    h.drain()
    assertEquals(listOf(7L), h.controller.ready)
    assertTrue(h.store.items.isEmpty())
    assertEquals(listOf("r1"), h.headless.resumed)
    assertTrue(h.timers.scheduled.isEmpty())
    assertTrue(h.gate.isReady("r1"))
  }

  @Test
  fun aLateReadyAfterTheWatchdogStillMatchesTheSavedRequest() {
    h.gate.request(req)
    h.drain()
    h.fireTimers()
    h.gate.onForegroundReady("r1")
    h.drain()
    assertEquals(listOf(7L), h.controller.ready)
    assertTrue(h.store.items.isEmpty())
  }

  @Test
  fun aReadyForAnUnknownRequestOnlyMarksItReady() {
    h.gate.onForegroundReady("zzz")
    h.drain()
    assertTrue(h.gate.isReady("zzz"))
    assertEquals(emptyList(), h.controller.ready)
  }

  @Test
  fun theWatchdogWhileStartingResumesHeadlessKeepsTheRequestAndAllowsTheNextRetry() {
    h.gate.request(req)
    h.drain()
    h.fireTimers()
    assertEquals(listOf("r1"), h.headless.resumed)
    assertEquals(setOf("r1"), h.store.items.keys)
    h.gate.retryPending(LaunchSource.APP_FOREGROUND)
    h.drain()
    assertEquals(2, h.starter.starts.size)
  }

  @Test
  fun aStopRequestedWhileStartingWaitsUntilTheLaunchIsReady() {
    h.gate.request(req)
    h.drain()
    h.gate.requestStop()
    h.drain()
    assertEquals(0, h.starter.stops)
    h.gate.onForegroundReady("r1")
    h.drain()
    assertEquals(1, h.starter.stops)
  }

  @Test
  fun aStopRequestedWhileStartingAlsoWaitsForAFailure() {
    h.gate.request(req)
    h.drain()
    h.gate.requestStop()
    h.gate.onPromotionFailed("r1")
    h.drain()
    assertEquals(1, h.starter.stops)
  }

  @Test
  fun aStopRequestedWhenNothingIsStartingStopsAtOnce() {
    h.gate.requestStop()
    h.drain()
    assertEquals(1, h.starter.stops)
  }

  @Test
  fun aFailedPromotionIsHandledLikeARefusedStart() {
    h.gate.request(req)
    h.drain()
    h.gate.onPromotionFailed("r1")
    h.drain()
    assertTrue(h.store.items.getValue("r1").failed)
    assertEquals(listOf(7L), h.controller.denied)
    assertEquals(listOf("r1"), h.headless.resumed)
  }

  @Test
  fun aSecondRequestMadeWhileTheFirstWasStartingIsLaunchedOnceTheFirstIsReady() {
    h.gate.request(req)
    h.gate.request(LaunchRequest("r2", 8L, LaunchSource.APP_FOREGROUND))
    h.drain()
    assertEquals(listOf("r1"), h.starter.starts.map { it.requestId })
    h.gate.onForegroundReady("r1")
    h.drain()
    assertEquals(listOf("r1", "r2"), h.starter.starts.map { it.requestId })
    assertEquals(setOf("r2"), h.store.items.keys)
  }

  @Test
  fun aRequestThatWasRefusedIsNotRetriedAutomaticallyWhenAnotherOneCompletes() {
    h.starter.result = StartResult.NOT_ALLOWED
    h.gate.request(req)
    h.drain()
    h.starter.result = StartResult.STARTED
    h.gate.request(LaunchRequest("r2", 8L, LaunchSource.APP_FOREGROUND))
    h.drain()
    h.gate.onForegroundReady("r2")
    h.drain()
    assertEquals(listOf("r1", "r2"), h.starter.starts.map { it.requestId })
  }

  @Test
  fun aFailingNeedsCheckLeavesTheRequestPendingStartsNothingAndLetsHeadlessRun() {
    h.controller.failNeedsCheck = true
    h.gate.request(req)
    h.drain()
    assertEquals(0, h.starter.starts.size)
    assertEquals(setOf("r1"), h.store.items.keys)
    assertEquals(listOf("r1"), h.headless.resumed)
    assertEquals(emptyList(), h.controller.denied)
  }

  @Test
  fun aRetryForARequestTheRuntimeNoLongerNeedsCompletesItWithoutStarting() {
    h.store.upsert(PendingLaunch(req))
    h.controller.needed = false
    h.gate.retryPending(LaunchSource.APP_FOREGROUND)
    h.drain()
    assertEquals(0, h.starter.starts.size)
    assertTrue(h.store.items.isEmpty())
  }

  @Test
  fun aPromotionFailureForAnUnknownRequestChangesNothingAndReportsNothing() {
    h.gate.onPromotionFailed("zzz")
    h.drain()
    assertEquals(emptyList(), h.controller.denied)
    assertTrue(h.store.items.isEmpty())
    assertEquals(0, h.starter.stops)
  }

  @Test
  fun aStopRequestedAfterTheWatchdogFiredStopsAtOnce() {
    h.gate.request(req)
    h.drain()
    h.fireTimers()
    h.gate.requestStop()
    h.drain()
    assertEquals(1, h.starter.stops)
  }

  @Test
  fun aNewGateOnTheSameStoreSeesTheSavedRequestsAfterAProcessRestart() {
    h.permissions.canStart = false
    h.gate.request(req)
    h.drain()
    h.permissions.canStart = true

    val restarted = h.newGate()
    assertEquals(listOf(req), restarted.pending().map { it.request })
    restarted.retryPending(LaunchSource.BOOT)
    h.drain()
    assertEquals(1, h.starter.starts.size)
    assertFalse(h.starter.starts.isEmpty())
  }
}

/** Fakes and a harness shared by the gate tests. [log] records the order of the main calls. */
class GateHarness {
  val log = mutableListOf<String>()
  val tasks = ArrayDeque<() -> Unit>()
  val store = FakeLaunchStore(log)
  val permissions = FakePermissions()
  val starter = FakeStarter(log)
  val controller = FakeController()
  val headless = FakeHeadless(log)
  val significant = FakeSignificant()
  val visibility = FakeVisibility()
  val process = FakeProcess()
  val timers = FakeTimerScheduler()

  val gate = newGate()

  fun newGate(sharedStore: PendingLaunchStore = store, withTimers: LocationTimerScheduler = loggingTimers()) =
    FgsLaunchGate(
      store = sharedStore,
      permissions = permissions,
      starter = starter,
      controller = controller,
      headless = headless,
      significantChanges = significant,
      visibility = visibility,
      process = process,
      executor = { tasks.addLast(it) },
      timers = withTimers,
      coldStartDelayMs = COLD_DELAY_MS,
      watchdogMs = WATCHDOG_MS,
    )

  private fun loggingTimers() =
    object : LocationTimerScheduler {
      override fun schedule(delayMs: Long, block: () -> Unit): CancellableTimer {
        if (delayMs == WATCHDOG_MS) log.add("watchdog.arm")
        return timers.schedule(delayMs, block)
      }
    }

  fun drain() {
    while (tasks.isNotEmpty()) tasks.removeFirst()()
  }

  /** Fires every scheduled timer, then runs what they queued on the executor. */
  fun fireTimers() {
    timers.fireAll()
    drain()
  }

  companion object {
    const val COLD_DELAY_MS = 1_000L
    const val WATCHDOG_MS = 10_000L
  }
}

class FakeLaunchStore(private val log: MutableList<String>) : PendingLaunchStore {
  val items = linkedMapOf<String, PendingLaunch>()

  override fun upsert(pending: PendingLaunch) {
    log.add("store.upsert:${pending.request.requestId}")
    items[pending.request.requestId] = pending
  }

  override fun delete(requestId: String) {
    items.remove(requestId)
  }

  override fun all(): List<PendingLaunch> = items.values.toList()
}

class FakePermissions : FgsPermissions {
  var manifest = true
  var canStart = true
  val visibleArgs = mutableListOf<Boolean>()

  override fun manifestAllowsLocationService() = manifest

  override fun canStartLocationService(appVisible: Boolean): Boolean {
    visibleArgs.add(appVisible)
    return canStart
  }
}

class FakeStarter(private val log: MutableList<String>) : ForegroundServiceStarter {
  var result = StartResult.STARTED
  val starts = mutableListOf<LaunchRequest>()
  var stops = 0

  override fun start(request: LaunchRequest): StartResult {
    log.add("starter.start:${request.requestId}")
    starts.add(request)
    return result
  }

  override fun stop() {
    stops += 1
  }
}

class FakeController : LaunchController {
  var needed = true
  var failNeedsCheck = false
  val ready = mutableListOf<Long>()
  val denied = mutableListOf<Long>()

  override fun stillNeeds(request: LaunchRequest): Boolean {
    if (failNeedsCheck) throw java.util.concurrent.TimeoutException("runtime did not answer")
    return needed
  }

  override fun onReady(transitionId: Long) {
    ready.add(transitionId)
  }

  override fun onDenied(transitionId: Long) {
    denied.add(transitionId)
  }
}

class FakeHeadless(private val log: MutableList<String>) : HeadlessGate {
  val paused = mutableListOf<String>()
  val resumed = mutableListOf<String>()

  override fun pause(queueId: String) {
    log.add("headless.pause:$queueId")
    paused.add(queueId)
  }

  override fun resume(queueId: String) {
    resumed.add(queueId)
  }
}

class FakeSignificant : SignificantChangesPort {
  var calls = 0

  override fun startIfAllowed() {
    calls += 1
  }
}

class FakeVisibility : AppVisibility {
  override var isVisible = false
}

class FakeProcess : ProcessInfo {
  override var isColdProcess = false
}
