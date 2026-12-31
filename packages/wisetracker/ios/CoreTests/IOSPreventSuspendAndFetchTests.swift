import XCTest
@testable import WiseTrackerCore

final class FakeBackgroundFetchTaskHandle: BackgroundFetchTaskHandle, @unchecked Sendable {
  private let lock = NSLock()
  private var _completions: [Bool] = []
  private var _expirationHandler: (@Sendable () -> Void)?

  var completions: [Bool] {
    lock.withLock { _completions }
  }

  func setTaskCompleted(success: Bool) {
    lock.withLock { _completions.append(success) }
  }

  func setExpirationHandler(_ handler: (@Sendable () -> Void)?) {
    lock.withLock { _expirationHandler = handler }
  }

  func triggerExpiration() {
    let handler = lock.withLock { _expirationHandler }
    handler?()
  }
}

@MainActor
final class IOSPreventSuspendAndFetchTests: XCTestCase {
  func testPreventSuspendIgnoresUnlimitedReadingAndRenewsAt10sWithTransientLease() async throws {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub)
    var events: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { events.append($0) }
    _ = try await runtime.ready(
      bridgeId: "b1",
      config: [
        "preventSuspend": .bool(true),
        "pausesLocationUpdatesAutomatically": .bool(true),
      ]
    )
    _ = try await runtime.start()

    let locationPort = FakeIOSLocationSurvivalPort()
    locationPort.authorizationLevel = .always
    locationPort.hasBackgroundLocationMode = true
    let bgTaskPort = FakeIOSBackgroundTaskPort()
    let appStatePort = FakeIOSAppStatePort()
    appStatePort.isBackground = true
    let scheduler = ManualMotionTimerScheduler()

    var recoverCalls = 0
    let controller = PreventSuspendController(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      backgroundTaskPort: bgTaskPort,
      appStatePort: appStatePort,
      timerScheduler: scheduler,
      recoverWithRegionMonitoring: { recoverCalls += 1 }
    )

    // Brief "unlimited" reading must NOT stop renewal: schedules 1000 ms re-check.
    bgTaskPort.backgroundTimeRemaining = .greatestFiniteMagnitude
    controller.startIfNeeded()
    XCTAssertTrue(controller.isActive)
    XCTAssertEqual(bgTaskPort.begunNames, ["preventSuspend"])
    XCTAssertEqual(bgTaskPort.activeTasks.count, 1)
    let unlimitedCheck = scheduler.scheduled.first(where: { $0.delayMs == 1_000 })
    XCTAssertNotNil(unlimitedCheck)

    // Remaining time drops to 25 s -> schedules check at (25 - 10) = 15 s (15_000 ms).
    bgTaskPort.backgroundTimeRemaining = 25.0
    unlimitedCheck?.fire()
    let tenSecCheck = scheduler.scheduled.last(where: { !$0.cancelled && $0.delayMs == 15_000 })
    XCTAssertNotNil(tenSecCheck)

    // Remaining time hits 9.5 s (<= 10 s) -> acquires transient low-precision lease,
    // starts replacement background task, ends old task (id 1), releases transient lease.
    bgTaskPort.backgroundTimeRemaining = 9.5
    tenSecCheck?.fire()
    // Deliver a location so the transient lease confirms updates started.
    hub.deliverLocations([
      LocationFix(latitude: 50.45, longitude: 30.52, accuracy: 25.0, timestampMs: 1_000, elapsedRealtimeMs: 1_000)
    ])
    try? await Task.sleep(nanoseconds: 15_000_000)

    XCTAssertEqual(bgTaskPort.begunNames, ["preventSuspend", "preventSuspend"])
    XCTAssertEqual(bgTaskPort.endedIds, [1])
    XCTAssertEqual(bgTaskPort.activeTasks.count, 1)
    XCTAssertEqual(hub.activeLeaseCount, 0)
    XCTAssertEqual(recoverCalls, 0)

    // Heartbeat timer (default 60 s = 60_000 ms) emits a "heartbeat" event.
    let heartbeatTimer = scheduler.scheduled.first(where: { !$0.cancelled && $0.delayMs == 60_000 })
    XCTAssertNotNil(heartbeatTimer)
    heartbeatTimer?.fire()
    XCTAssertTrue(events.contains(where: { $0.name == "heartbeat" }))

    // Stopping invalidates generation and ends the current background task.
    controller.stop()
    XCTAssertFalse(controller.isActive)
    XCTAssertTrue(bgTaskPort.activeTasks.isEmpty)
  }

  func testPreventSuspendExpirationRecoversWithRegionMonitoringAndStops() async throws {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub)
    _ = try await runtime.setConfig(["preventSuspend": .bool(true)])
    _ = try await runtime.start()

    let locationPort = FakeIOSLocationSurvivalPort()
    locationPort.authorizationLevel = .always
    let bgTaskPort = FakeIOSBackgroundTaskPort()
    let appStatePort = FakeIOSAppStatePort()
    appStatePort.isBackground = true
    let scheduler = ManualMotionTimerScheduler()

    var recoverCalls = 0
    let controller = PreventSuspendController(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      backgroundTaskPort: bgTaskPort,
      appStatePort: appStatePort,
      timerScheduler: scheduler,
      recoverWithRegionMonitoring: { recoverCalls += 1 }
    )

    controller.startIfNeeded()
    XCTAssertTrue(controller.isActive)

    bgTaskPort.expireTask(1)
    XCTAssertEqual(recoverCalls, 1)
    XCTAssertFalse(controller.isActive)
    XCTAssertTrue(bgTaskPort.activeTasks.isEmpty)
  }

  func testBackgroundFetchSchedulesNextBeforeWorkAndCompletesExactlyOnce() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    let bgFetchPort = FakeIOSBackgroundFetchPort()
    var auditCalled = 0

    let coordinator = IOSBackgroundFetchCoordinator(
      runtime: runtime,
      backgroundFetchPort: bgFetchPort,
      onAuditPosition: { auditCalled += 1 }
    )

    let task = FakeBackgroundFetchTaskHandle()
    coordinator.handle(task)
    // Schedules next immediately before async work finishes.
    XCTAssertEqual(bgFetchPort.scheduledDates.count, 1)

    try? await Task.sleep(nanoseconds: 25_000_000)
    XCTAssertEqual(auditCalled, 1)
    XCTAssertEqual(task.completions, [true])

    // Late expiration after completion must NEVER call setTaskCompleted a second time.
    task.triggerExpiration()
    XCTAssertEqual(task.completions, [true])
  }

  func testBackgroundFetchExpirationCancelsWorkAndCompletesOnceWithFalse() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    let bgFetchPort = FakeIOSBackgroundFetchPort()

    let coordinator = IOSBackgroundFetchCoordinator(
      runtime: runtime,
      backgroundFetchPort: bgFetchPort,
      onAuditPosition: {
        try? await Task.sleep(nanoseconds: 500_000_000)
      }
    )

    let task = FakeBackgroundFetchTaskHandle()
    coordinator.handle(task)
    task.triggerExpiration()
    try? await Task.sleep(nanoseconds: 25_000_000)
    XCTAssertEqual(task.completions, [false])
  }

  func testPreventSuspendHandlesInvalidBackgroundTaskAndRenewalTimeout() async throws {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub)
    _ = try await runtime.setConfig(["preventSuspend": .bool(true)])
    _ = try await runtime.start()

    let locationPort = FakeIOSLocationSurvivalPort()
    locationPort.authorizationLevel = .always
    let bgTaskPort = FakeIOSBackgroundTaskPort()
    let appStatePort = FakeIOSAppStatePort()
    appStatePort.isBackground = true
    let scheduler = ManualMotionTimerScheduler()

    var recoverCalls = 0
    let controller = PreventSuspendController(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      backgroundTaskPort: bgTaskPort,
      appStatePort: appStatePort,
      timerScheduler: scheduler,
      leaseStartTimeoutMs: 5_000,
      recoverWithRegionMonitoring: { recoverCalls += 1 }
    )

    // Case 1: OS refuses initial background task (.invalid -> nil).
    bgTaskPort.refuseNextBegin = true
    controller.startIfNeeded()
    XCTAssertFalse(controller.isActive)
    XCTAssertEqual(recoverCalls, 1)

    // Case 2: Initial task succeeds, then renewal times out after 5 s -> recovers & stops.
    bgTaskPort.backgroundTimeRemaining = 9.0
    controller.startIfNeeded()
    XCTAssertTrue(controller.isActive)
    let checkTimer = scheduler.scheduled.last(where: { !$0.cancelled && $0.delayMs == 100 })
    checkTimer?.fire()
    let timeoutTimer = scheduler.scheduled.last(where: { !$0.cancelled && $0.delayMs == 5_000 })
    XCTAssertNotNil(timeoutTimer)
    timeoutTimer?.fire()
    XCTAssertEqual(recoverCalls, 2)
    XCTAssertFalse(controller.isActive)
    XCTAssertEqual(hub.activeLeaseCount, 0)
  }

  func testPreventSuspendRenewsOnTheNextFixWhenAnotherClientIsAlreadyStreaming() async throws {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub)
    _ = try await runtime.setConfig(["preventSuspend": .bool(true)])
    _ = try await runtime.start()

    let otherLease = hub.acquire(
      owner: "existing-watch",
      settings: LocationStreamSettings(accuracy: .medium, distanceFilterMeters: 0),
      onLocation: { _ in },
      onError: { _ in }
    )
    defer { hub.release(otherLease.leaseId) }

    let locationPort = FakeIOSLocationSurvivalPort()
    locationPort.authorizationLevel = .always
    let bgTaskPort = FakeIOSBackgroundTaskPort()
    bgTaskPort.backgroundTimeRemaining = 9.0
    let appStatePort = FakeIOSAppStatePort()
    appStatePort.isBackground = true
    let scheduler = ManualMotionTimerScheduler()

    let controller = PreventSuspendController(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      backgroundTaskPort: bgTaskPort,
      appStatePort: appStatePort,
      timerScheduler: scheduler,
      recoverWithRegionMonitoring: {}
    )

    controller.startIfNeeded()
    let checkTimer = scheduler.scheduled.last(where: { !$0.cancelled && $0.delayMs == 100 })
    checkTimer?.fire()

    // A running stream alone does not extend iOS background time: renewing on it without a fix looped every 0.2 s
    // until the task expired (iPhone 13 Pro desk test, 2026-12-15 08:57). The renewal waits for the stream's next fix.
    XCTAssertEqual(bgTaskPort.begunNames, ["preventSuspend"], "renewed before any fix arrived")

    hub.deliverLocations([
      LocationFix(latitude: 50.45, longitude: 30.52, accuracy: 25.0, timestampMs: 1_000, elapsedRealtimeMs: 1_000)
    ])
    try? await Task.sleep(nanoseconds: 15_000_000)

    XCTAssertEqual(bgTaskPort.begunNames, ["preventSuspend", "preventSuspend"])
    XCTAssertEqual(bgTaskPort.endedIds, [1])
    XCTAssertEqual(hub.activeLeaseCount, 1, "the other client's lease stays; the renewal lease is released")
    controller.stop()
  }

  func testBackgroundFetchAfterRebootWithStartOnBootFalseStopsTracking() async throws {
    let store = InMemorySurvivalConfigStore()
    let cfg = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["startOnBoot": .bool(false), "stopOnTerminate": .bool(false)],
      reset: false,
      platform: .ios
    ).current
    store.loadResult = .loaded(cfg)
    store.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")

    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store, bootIdProvider: { "boot-2" })
    let bgFetchPort = FakeIOSBackgroundFetchPort()
    let bootStore = FakeIOSBootStorePort()
    bootStore.savedBootId = "boot-1"

    let survival = IOSSurvivalCoordinator(
      runtime: runtime,
      locationPort: FakeIOSLocationSurvivalPort(),
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: bgFetchPort,
      appStatePort: FakeIOSAppStatePort(),
      bootStore: bootStore,
      bootIdProvider: { "boot-2" }
    )
    let fetchCoordinator = IOSBackgroundFetchCoordinator(
      runtime: runtime,
      backgroundFetchPort: bgFetchPort,
      onRestore: { await survival.performRestore(entryReason: .backgroundFetch) }
    )

    let task = FakeBackgroundFetchTaskHandle()
    fetchCoordinator.handle(task)
    try? await Task.sleep(nanoseconds: 25_000_000)

    let state = try await runtime.getState()
    XCTAssertFalse(state.enabled)
    XCTAssertEqual(task.completions, [true])
  }
}
