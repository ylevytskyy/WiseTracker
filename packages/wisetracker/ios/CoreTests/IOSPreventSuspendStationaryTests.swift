import XCTest

@testable import WiseTrackerCore

/// iOS, family-demo Precise: the engine entered Stationary in the background with `preventSuspend` on, so the process is
/// kept alive by the background-task renewal and the phone must notice a walk of tens of metres without the OS waking it.
@MainActor
final class IOSPreventSuspendStationaryTests: XCTestCase {
  final class StepClock: ProtectedClock, @unchecked Sendable {
    var now: Int64 = 1_000
    func nowMs() -> Int64 { now }
  }

  struct Rig {
    let runtime: TrackingRuntimeCore
    let executor: IOSMotionEffectExecutor
    let controller: PreventSuspendController
    let hub: LocationHub
    let activity: FakeIOSMotionActivityPort
    let motionScheduler: ManualMotionTimerScheduler
    let controllerScheduler: ManualMotionTimerScheduler
    let bgTasks: FakeIOSBackgroundTaskPort
    let appState: FakeIOSAppStatePort
    let provider: FakeLocationProviderForMotion
  }

  func settle() async { try? await Task.sleep(nanoseconds: 25_000_000) }

  /// Wired as RuntimeHost wires it: the executor's start and stop hooks drive the controller. The phone is in the background.
  /// The anchor is the transition fix at 50.4501, 30.5234 (accuracy 10 m).
  func enterStationary(preventSuspend: Bool, background: Bool = true) async throws -> Rig {
    let clock = StepClock()
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, clock: clock)
    let port = FakeIOSLocationSurvivalPort()
    port.authorizationLevel = .always
    port.hasBackgroundLocationMode = true
    let activity = FakeIOSMotionActivityPort()
    let motionScheduler = ManualMotionTimerScheduler()
    let controllerScheduler = ManualMotionTimerScheduler()
    let bgTasks = FakeIOSBackgroundTaskPort()
    let appState = FakeIOSAppStatePort()
    appState.isBackground = background
    let executor = IOSMotionEffectExecutor(
      runtime: runtime, locationHub: hub, locationPort: port, activityPort: activity, timerScheduler: motionScheduler)
    executor.attach()
    let controller = PreventSuspendController(
      runtime: runtime, locationHub: hub, locationPort: port, backgroundTaskPort: bgTasks, appStatePort: appState,
      timerScheduler: controllerScheduler, recoverWithRegionMonitoring: {})
    executor.onStartPreventSuspendAndHeartbeat = { controller.startIfNeeded() }
    executor.onStopPreventSuspendAndHeartbeat = { controller.stop() }
    executor.onMotionStateWillApply = { motion, config in controller.syncKeepAlive(motion: motion, config: config) }

    _ = try await runtime.setConfig([
      "isMoving": .bool(true), "stopOnTerminate": .bool(false), "preventSuspend": .bool(preventSuspend),
    ])
    _ = try await runtime.start()
    hub.deliverLocations([
      LocationFix(latitude: 50.4500, longitude: 30.5230, accuracy: 10.0, timestampMs: 500, elapsedRealtimeMs: 500)
    ])
    await settle()
    activity.emit(MotionActivity(type: .still, confidence: 100, timestampMs: 1_000))
    await settle()
    clock.now += 300_000
    motionScheduler.fireLastActive()
    await settle()
    hub.deliverLocations([
      LocationFix(latitude: 50.4501, longitude: 30.5234, accuracy: 10.0, timestampMs: 2_000, elapsedRealtimeMs: 2_000)
    ])
    await settle()
    XCTAssertEqual(runtime.currentMotionState.phase, .stationary)
    return Rig(
      runtime: runtime, executor: executor, controller: controller, hub: hub, activity: activity,
      motionScheduler: motionScheduler, controllerScheduler: controllerScheduler, bgTasks: bgTasks, appState: appState,
      provider: provider)
  }

  /// Lets the renewal fire (9 s of background time left) and delivers one fix to the transient low-precision lease.
  func renew(_ rig: Rig, with fix: LocationFix) async {
    rig.bgTasks.backgroundTimeRemaining = 9.0
    rig.controllerScheduler.scheduled.last(where: { !$0.cancelled && $0.delayMs == 20_000 })?.fire()
    rig.hub.deliverLocations([fix])
    await settle()
  }

  private func fix(lat: Double, accuracy: Double) -> LocationFix {
    LocationFix(latitude: lat, longitude: 30.5234, accuracy: accuracy, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
  }

  func testStationaryWithPreventSuspendKeepsTheBackgroundTaskAndHeartbeatRunning() async throws {
    let rig = try await enterStationary(preventSuspend: true)
    XCTAssertTrue(rig.controller.isActive)
    XCTAssertEqual(rig.bgTasks.begunNames, ["preventSuspend"])
    XCTAssertNotNil(rig.controllerScheduler.scheduled.first(where: { !$0.cancelled && $0.delayMs == 60_000 }), "the derived heartbeat is 60 s")
    XCTAssertTrue(rig.activity.isStarted, "motion updates keep running while stationary")
  }

  /// iOS 27 keeps an app running in the background only if a location stream is already running when it leaves the screen;
  /// one started afterwards is refused ("Denying process assertion", iPhone 13 Pro, 2026-12-15 09:22 and 09:34) and the app is
  /// suspended about 30 s later. Precise therefore holds a stream for as long as it is still, on screen too.
  func testStationaryWithPreventSuspendKeepsALocationStreamRunning() async throws {
    let rig = try await enterStationary(preventSuspend: true)
    XCTAssertEqual(rig.hub.activeLeaseCount, 1, "a keep-alive stream runs while stationary")
    rig.controller.stop()
    XCTAssertEqual(rig.hub.activeLeaseCount, 1, "returning to the screen keeps the stream, so it is running at the next exit")
    _ = try await rig.runtime.stop()
    await settle()
    XCTAssertEqual(rig.hub.activeLeaseCount, 0, "stopping tracking releases it")
  }

  func testTheKeepAliveStreamAlsoRunsWhileTheAppIsOnScreen() async throws {
    let rig = try await enterStationary(preventSuspend: true, background: false)
    XCTAssertEqual(rig.hub.activeLeaseCount, 1)
  }

  func testTheTrackingStreamHandsOverToTheKeepAliveWithoutStopping() async throws {
    let rig = try await enterStationary(preventSuspend: true)
    XCTAssertEqual(rig.provider.stopCount, 0, "a stopped stream cannot be restarted in the background")
    XCTAssertTrue(rig.provider.isStreaming)
  }

  func testWithoutPreventSuspendNoStreamRunsWhileStationary() async throws {
    let rig = try await enterStationary(preventSuspend: false)
    XCTAssertEqual(rig.hub.activeLeaseCount, 0)
  }

  func testAKeepAliveFixClearlyAwayFromTheAnchorMakesTheEngineCheckForADeparture() async throws {
    let rig = try await enterStationary(preventSuspend: true)
    // About 67 m north of the anchor with 20 m accuracy, delivered by the running stream with no renewal due.
    rig.hub.deliverLocations([fix(lat: 50.4507, accuracy: 20)])
    await settle()
    XCTAssertNotNil(rig.runtime.currentMotionState.pendingExitVerificationTransitionId, "a fresh verification fix was asked for")
  }

  /// A relaunch restores "stationary" from the saved flags without the anchor (iPhone 13 Pro, 2026-12-15 09:53: "departure
  /// check skipped ... anchor=false"), so no walk could ever be measured. The first keep-alive fix becomes the anchor.
  func testAfterARelaunchTheFirstKeepAliveFixBecomesTheAnchorAndAWalkIsNoticed() async throws {
    let store = InMemorySurvivalConfigStore()
    store.loadResult = .loaded(
      ConfigNormalizer.commit(
        current: ConfigNormalizer.defaults(platform: .ios), incoming: ["preventSuspend": .bool(true)], reset: false,
        platform: .ios
      ).current)
    store.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")
    let hub = LocationHub(provider: FakeLocationProviderForMotion())
    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store, locationHub: hub, bootIdProvider: { "boot-1" })
    _ = try await runtime.restore(.appLaunch)
    XCTAssertEqual(runtime.currentMotionState.phase, .stationary)
    XCTAssertNil(runtime.currentMotionState.stationaryAnchor, "the relaunch has no anchor")
    let port = FakeIOSLocationSurvivalPort()
    port.authorizationLevel = .always
    let appState = FakeIOSAppStatePort()
    appState.isBackground = true
    let controller = PreventSuspendController(
      runtime: runtime, locationHub: hub, locationPort: port, backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      appStatePort: appState, timerScheduler: ManualMotionTimerScheduler(), recoverWithRegionMonitoring: {})
    controller.syncKeepAlive(motion: runtime.currentMotionState, config: runtime.currentConfig)

    hub.deliverLocations([fix(lat: 50.4501, accuracy: 10)])
    await settle()
    XCTAssertNotNil(runtime.currentMotionState.stationaryAnchor, "the first fix anchors the still phone")
    XCTAssertNil(runtime.currentMotionState.pendingExitVerificationTransitionId)

    hub.deliverLocations([fix(lat: 50.4507, accuracy: 20)])  // about 67 m north
    await settle()
    XCTAssertNotNil(runtime.currentMotionState.pendingExitVerificationTransitionId, "the walk is checked")
  }

  /// A walk at 1.4 m/s was re-anchored every 19 s and never departed (iPhone 13 Pro desk walk, 2026-12-15 10:00): a fix just
  /// past the radius asked for a check whose fresh fix was "unclear" (27 m, 5 m accuracy), and that moved the anchor. A check
  /// is asked for only once a fix is clearly outside, as the check itself decides.
  func testAKeepAliveFixJustPastTheRadiusWaitsUntilTheWalkIsClearlyOutside() async throws {
    let rig = try await enterStationary(preventSuspend: true)
    rig.hub.deliverLocations([fix(lat: 50.450343, accuracy: 5)])  // about 27 m north, 5 m accuracy
    await settle()
    XCTAssertNil(rig.runtime.currentMotionState.pendingExitVerificationTransitionId, "not clearly outside yet")
    rig.hub.deliverLocations([fix(lat: 50.450460, accuracy: 5)])  // about 40 m north
    await settle()
    XCTAssertNotNil(rig.runtime.currentMotionState.pendingExitVerificationTransitionId, "clearly outside: checked")
  }

  func testStationaryWithoutPreventSuspendStartsNoBackgroundTask() async throws {
    let rig = try await enterStationary(preventSuspend: false)
    XCTAssertFalse(rig.controller.isActive)
    XCTAssertTrue(rig.bgTasks.begunNames.isEmpty)
  }

  func testWalkingActivityWhileStationaryDepartsOnceAFreshFixIsOutsideTheRegion() async throws {
    let rig = try await enterStationary(preventSuspend: true)
    rig.activity.emit(MotionActivity(type: .walking, confidence: 100, timestampMs: 5_000))
    await settle()
    XCTAssertFalse(rig.runtime.currentMotionState.isMoving, "activity alone does not depart: the distance is checked first")
    rig.hub.deliverLocations([fix(lat: 50.4560, accuracy: 10)])
    await settle()
    XCTAssertTrue(rig.runtime.currentMotionState.isMoving)
    XCTAssertFalse(rig.controller.isActive, "moving ends the stationary background task")
  }

  func testRenewalFixClearlyAwayFromTheAnchorMakesTheEngineCheckForADeparture() async throws {
    let rig = try await enterStationary(preventSuspend: true)
    // About 67 m north of the anchor with 20 m accuracy: more than the 25 m radius and than the fix's own accuracy.
    await renew(rig, with: fix(lat: 50.4507, accuracy: 20))
    XCTAssertNotNil(rig.runtime.currentMotionState.pendingExitVerificationTransitionId, "a fresh verification fix was asked for")
    rig.hub.deliverLocations([fix(lat: 50.4507, accuracy: 8)])
    await settle()
    XCTAssertTrue(rig.runtime.currentMotionState.isMoving, "a walk of tens of metres is a departure while the app is alive")
    XCTAssertFalse(rig.controller.isActive)
  }

  func testRenewalFixInsideTheRegionOrTooPoorToTellDoesNotCheckForADeparture() async throws {
    let rig = try await enterStationary(preventSuspend: true)
    await renew(rig, with: fix(lat: 50.45014, accuracy: 10))  // about 4 m away
    XCTAssertNil(rig.runtime.currentMotionState.pendingExitVerificationTransitionId)
    await renew(rig, with: fix(lat: 50.4506, accuracy: 150))  // about 56 m away, but a 150 m fix
    XCTAssertNil(rig.runtime.currentMotionState.pendingExitVerificationTransitionId)
    XCTAssertFalse(rig.runtime.currentMotionState.isMoving)
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
  }

  func testTheDepartureCheckOfARenewalFixIsLoggedWithoutCoordinates() async throws {
    let store = MemoryLogStore()
    let logger = EngineLogger(queue: BoundedLogQueue(store: store, capacity: 500, clock: { 9_000 }))
    logger.level = LogLevel.parse("Debug")
    EngineLog.install(logger)
    defer { EngineLog.install(.disabled) }
    let rig = try await enterStationary(preventSuspend: true)
    await renew(rig, with: fix(lat: 50.4507, accuracy: 20))
    logger.flush()
    let lines = store.lines
    XCTAssertTrue(lines.contains { $0.hasPrefix("preventSuspend start") }, "got \(lines)")
    XCTAssertTrue(lines.contains("preventSuspend renewal fix dist=67m acc=20m check=exit"), "got \(lines)")
    for line in lines {
      XCTAssertFalse(line.contains("50.45"), "a coordinate reached the log: \(line)")
      XCTAssertFalse(line.contains("30.52"), "a coordinate reached the log: \(line)")
    }
  }
}
