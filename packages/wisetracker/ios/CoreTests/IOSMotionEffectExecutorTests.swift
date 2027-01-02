import XCTest
@testable import WiseTrackerCore

@MainActor
final class FakeIOSMotionActivityPort: IOSMotionActivityPort {
  var isAuthorized: Bool = true
  var isStarted: Bool = false
  var startCount = 0
  var stopCount = 0
  private var handler: (@MainActor (MotionActivity) -> Void)?

  func startUpdates(_ handler: @escaping @MainActor (MotionActivity) -> Void) {
    isStarted = true
    startCount += 1
    self.handler = handler
  }

  func stopUpdates() {
    isStarted = false
    stopCount += 1
    self.handler = nil
  }

  func emit(_ activity: MotionActivity) {
    handler?(activity)
  }
}

@MainActor
final class FakeLocationProviderForMotion: LocationProviderPort {
  var hasForegroundPermission: Bool = true
  var isApproximateOnly: Bool = false
  var lastMergedSettings: MergedStreamSettings?
  var isStreaming = false
  var startCount = 0
  var stopCount = 0

  func startOrUpdateStream(_ settings: MergedStreamSettings) {
    isStreaming = true
    startCount += 1
    lastMergedSettings = settings
  }

  func stopStream() {
    isStreaming = false
    stopCount += 1
  }
}

@MainActor
final class ManualMotionTimerScheduler: LocationTimerScheduler {
  final class Entry {
    var cancelled = false
    let fire: @MainActor () -> Void
    let delayMs: Int64

    init(delayMs: Int64, fire: @escaping @MainActor () -> Void) {
      self.delayMs = delayMs
      self.fire = fire
    }
  }

  var scheduled: [Entry] = []

  func schedule(delayMs: Int64, block: @escaping @MainActor () -> Void) -> CancellableTimer {
    let e = Entry(delayMs: delayMs, fire: block)
    scheduled.append(e)
    return CancellableTimer {
      e.cancelled = true
    }
  }

  func fireLastActive() {
    if let e = scheduled.last(where: { !$0.cancelled }) {
      e.fire()
    }
  }
}

@MainActor
final class IOSMotionEffectExecutorTests: XCTestCase {
  func testArmStationaryRegionConfirmsNewMonitoringBeforeRemovingOldRegion() async throws {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub)
    let locationPort = FakeIOSLocationSurvivalPort()
    let activityPort = FakeIOSMotionActivityPort()
    let scheduler = ManualMotionTimerScheduler()

    let executor = IOSMotionEffectExecutor(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      activityPort: activityPort,
      timerScheduler: scheduler
    )

    let anchor1 = MotionAnchor(latitude: 50.45, longitude: 30.52, accuracy: 8.0)
    let anchor2 = MotionAnchor(latitude: 50.46, longitude: 30.53, accuracy: 8.0)

    // Advance runtime to transitionId 1, then arm region 1 (radius 10m should clamp to 25m on iOS).
    _ = try await runtime.start()
    let tid1 = runtime.currentMotionState.transitionId
    executor.execute(
      effects: [.armStationaryRegion(transitionId: tid1, anchor: anchor1, radiusMeters: 10.0)],
      motionState: runtime.currentMotionState,
      config: runtime.currentConfig
    )
    XCTAssertEqual(executor.activeStationaryRegionId, "wisetracker.stationary.\(tid1)")
    XCTAssertEqual(locationPort.armedRegions.last?.radius, 25.0)
    XCTAssertTrue(locationPort.removedRegionIds.isEmpty)

    // Advance runtime to transitionId 2: must confirm new monitoring BEFORE removing region 1.
    _ = try await runtime.changePace(isMoving: true)
    let tid2 = runtime.currentMotionState.transitionId
    locationPort.callOrder.removeAll()
    executor.execute(
      effects: [.armStationaryRegion(transitionId: tid2, anchor: anchor2, radiusMeters: 60.0)],
      motionState: runtime.currentMotionState,
      config: runtime.currentConfig
    )
    XCTAssertEqual(executor.activeStationaryRegionId, "wisetracker.stationary.\(tid2)")
    XCTAssertEqual(
      locationPort.callOrder,
      ["armRegion:wisetracker.stationary.\(tid2)", "removeRegion:wisetracker.stationary.\(tid1)"]
    )

    // Advance runtime to transitionId 3: if arming fails, keep region 2 active (never remove old region on failure).
    _ = try await runtime.changePace(isMoving: false)
    let tid3 = runtime.currentMotionState.transitionId
    locationPort.callOrder.removeAll()
    locationPort.armResults = [false]
    executor.execute(
      effects: [.armStationaryRegion(transitionId: tid3, anchor: anchor1, radiusMeters: 40.0)],
      motionState: runtime.currentMotionState,
      config: runtime.currentConfig
    )
    XCTAssertEqual(executor.activeStationaryRegionId, "wisetracker.stationary.\(tid2)")
    XCTAssertEqual(locationPort.callOrder, ["armRegion:wisetracker.stationary.\(tid3)"])
  }

  func testStopTimeoutKeepsLowPrecisionUpdatesAliveAndSettlesWithoutStoppingOtherClients() async throws {
    final class StepClock: ProtectedClock, @unchecked Sendable {
      var now: Int64 = 1_000
      func nowMs() -> Int64 { now }
    }
    let clock = StepClock()
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, clock: clock)
    let locationPort = FakeIOSLocationSurvivalPort()
    locationPort.authorizationLevel = .whenInUse
    let activityPort = FakeIOSMotionActivityPort()
    let scheduler = ManualMotionTimerScheduler()

    let executor = IOSMotionEffectExecutor(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      activityPort: activityPort,
      timerScheduler: scheduler
    )
    executor.attach()

    // Simulate an unrelated watchPosition client sharing LocationHub.
    let otherLease = hub.acquire(
      owner: "unrelated-watch",
      settings: LocationStreamSettings(accuracy: .medium, distanceFilterMeters: 0),
      onLocation: { _ in },
      onError: { _ in }
    )

    _ = try await runtime.setConfig([
      "isMoving": .bool(true),
      "stopTimeout": .int(5),
      "stationaryRadius": .int(30),
    ])
    _ = try await runtime.start()
    XCTAssertTrue(executor.isContinuousStreamActive)
    XCTAssertTrue(activityPort.isStarted)

    // Complete Starting -> Tracking by delivering the initial transition fix.
    hub.deliverLocations([
      LocationFix(
        latitude: 50.4500,
        longitude: 30.5230,
        accuracy: 10.0,
        timestampMs: 500,
        elapsedRealtimeMs: 500
      )
    ])
    try? await Task.sleep(nanoseconds: 15_000_000)
    XCTAssertEqual(runtime.currentMotionState.phase, .tracking)

    // Still activity starts stopTimeout and switches tracking lease to low-precision (WhenInUse safe).
    activityPort.emit(MotionActivity(type: .still, confidence: 100, timestampMs: 1_000))
    try? await Task.sleep(nanoseconds: 15_000_000)

    XCTAssertTrue(executor.isLowPrecisionActive)
    XCTAssertFalse(executor.isContinuousStreamActive)
    XCTAssertEqual(runtime.currentMotionState.phase, .stopPending)

    // Advance clock past 5-minute stopTimeout and fire timer -> enters Settling and requests transition fix.
    clock.now += 300_000
    scheduler.fireLastActive()
    try? await Task.sleep(nanoseconds: 15_000_000)
    XCTAssertEqual(runtime.currentMotionState.phase, .settling)

    // Deliver accurate transition fix (<= 20m) -> arms stationary region and enters Stationary.
    hub.deliverLocations([
      LocationFix(
        latitude: 50.4501,
        longitude: 30.5234,
        accuracy: 10.0,
        timestampMs: 2_000,
        elapsedRealtimeMs: 2_000
      )
    ])
    try? await Task.sleep(nanoseconds: 25_000_000)

    XCTAssertEqual(runtime.currentMotionState.phase, .stationary)
    XCTAssertFalse(runtime.currentMotionState.isMoving)
    XCTAssertNotNil(executor.activeStationaryRegionId)
    XCTAssertEqual(locationPort.armedRegions.last?.radius, 30.0)
    // Motion leases released, but unrelated watch client is still streaming!
    XCTAssertFalse(executor.isContinuousStreamActive)
    XCTAssertFalse(executor.isLowPrecisionActive)
    XCTAssertTrue(provider.isStreaming)
    XCTAssertEqual(hub.activeLeaseCount, 1)

    hub.release(otherLease.leaseId)
    XCTAssertFalse(provider.isStreaming)
  }

  func testMovingWithStopOnTerminateFalseKeepsSlcActiveAndExitRestartsTracking() async throws {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub)
    let locationPort = FakeIOSLocationSurvivalPort()
    locationPort.authorizationLevel = .always
    let activityPort = FakeIOSMotionActivityPort()
    let scheduler = ManualMotionTimerScheduler()

    let executor = IOSMotionEffectExecutor(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      activityPort: activityPort,
      timerScheduler: scheduler
    )
    executor.attach()

    _ = try await runtime.setConfig(["stopOnTerminate": .bool(false), "stationaryRadius": .int(25)])
    _ = try await runtime.start()

    // Deliver initial transition fix so we settle into Stationary with an armed region.
    hub.deliverLocations([
      LocationFix(
        latitude: 50.4500,
        longitude: 30.5200,
        accuracy: 8.0,
        timestampMs: 1_000,
        elapsedRealtimeMs: 1_000
      )
    ])
    try? await Task.sleep(nanoseconds: 25_000_000)
    XCTAssertEqual(runtime.currentMotionState.phase, .stationary)
    let stationaryId = try XCTUnwrap(executor.activeStationaryRegionId)

    // Exit stationary region clearly outside (> 25m + accuracy).
    let exitFix = LocationFix(
      latitude: 50.4520,
      longitude: 30.5200,
      accuracy: 8.0,
      timestampMs: 5_000,
      elapsedRealtimeMs: 5_000
    )
    executor.handleStationaryRegionExit(identifier: stationaryId, lastLocation: exitFix)
    try? await Task.sleep(nanoseconds: 25_000_000)

    // Deliver transition fix for Starting -> Tracking.
    hub.deliverLocations([exitFix])
    try? await Task.sleep(nanoseconds: 25_000_000)

    XCTAssertEqual(runtime.currentMotionState.phase, .tracking)
    XCTAssertTrue(runtime.currentMotionState.isMoving)
    XCTAssertTrue(executor.isContinuousStreamActive)
    // SLC kept active while moving with Always + stopOnTerminate: false to survive OS kills.
    XCTAssertTrue(executor.isSlcActive)
    XCTAssertGreaterThanOrEqual(locationPort.slcStartCount, 1)
    // Old stationary region removed once moving.
    XCTAssertNil(executor.activeStationaryRegionId)
    XCTAssertTrue(locationPort.removedRegionIds.contains(stationaryId))
  }

  func testDisableStopDetectionSetsPausesAutomaticallyAndHandlesSystemPause() async throws {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub)
    let locationPort = FakeIOSLocationSurvivalPort()
    let activityPort = FakeIOSMotionActivityPort()
    let scheduler = ManualMotionTimerScheduler()

    let executor = IOSMotionEffectExecutor(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      activityPort: activityPort,
      timerScheduler: scheduler
    )
    executor.attach()

    _ = try await runtime.setConfig([
      "isMoving": .bool(true),
      "disableStopDetection": .bool(true),
      "pausesLocationUpdatesAutomatically": .bool(true),
    ])
    _ = try await runtime.start()
    XCTAssertEqual(locationPort.pausesAutomaticallyHistory.last, true)

    // Complete Starting -> Tracking with initial transition fix.
    hub.deliverLocations([
      LocationFix(
        latitude: 50.4500,
        longitude: 30.5230,
        accuracy: 10.0,
        timestampMs: 500,
        elapsedRealtimeMs: 500
      )
    ])
    try? await Task.sleep(nanoseconds: 15_000_000)
    XCTAssertEqual(runtime.currentMotionState.phase, .tracking)

    executor.handleSystemDidPauseLocationUpdates()
    try? await Task.sleep(nanoseconds: 20_000_000)
    XCTAssertEqual(runtime.currentMotionState.phase, .settling)
  }

  func testCancellingStopTimeoutRestoresContinuousStreamAndEmitsLocations() async throws {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, clock: FakeClock(nowMs: 10_000))
    var locationEvents = 0
    runtime.attachBridge(bridgeId: "b1") { evt in
      if evt.name == "location" { locationEvents += 1 }
    }
    _ = try await runtime.ready(
      bridgeId: "b1",
      config: ["isMoving": .bool(true), "stopTimeout": .int(5)]
    )

    let locationPort = FakeIOSLocationSurvivalPort()
    let activityPort = FakeIOSMotionActivityPort()
    let scheduler = ManualMotionTimerScheduler()
    let executor = IOSMotionEffectExecutor(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      activityPort: activityPort,
      timerScheduler: scheduler
    )
    executor.attach()

    _ = try await runtime.start()
    hub.deliverLocations([
      LocationFix(latitude: 50.4500, longitude: 30.5200, accuracy: 8.0, timestampMs: 1_000, elapsedRealtimeMs: 1_000)
    ])
    try? await Task.sleep(nanoseconds: 15_000_000)
    XCTAssertEqual(runtime.currentMotionState.phase, .tracking)

    // Still -> switches to low-precision lease.
    activityPort.emit(MotionActivity(type: .still, confidence: 100, timestampMs: 2_000))
    try? await Task.sleep(nanoseconds: 15_000_000)
    XCTAssertTrue(executor.isLowPrecisionActive)
    XCTAssertFalse(executor.isContinuousStreamActive)

    // Walking cancels stopTimeout -> must restore continuous stream and release low-precision lease!
    activityPort.emit(MotionActivity(type: .walking, confidence: 100, timestampMs: 3_000))
    try? await Task.sleep(nanoseconds: 15_000_000)
    XCTAssertEqual(runtime.currentMotionState.phase, .tracking)
    XCTAssertTrue(executor.isContinuousStreamActive)
    XCTAssertFalse(executor.isLowPrecisionActive)

    let beforeCount = locationEvents
    hub.deliverLocations([
      LocationFix(latitude: 50.4510, longitude: 30.5200, accuracy: 8.0, speed: 3.0, timestampMs: 5_000, elapsedRealtimeMs: 5_000)
    ])
    try? await Task.sleep(nanoseconds: 20_000_000)
    XCTAssertEqual(locationEvents, beforeCount + 1)
  }

  func testStationaryExitAfterColdRelaunchSeedsAnchorFromRegionAndTransitionsToMoving() async throws {
    let store = InMemorySurvivalConfigStore()
    let cfg = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["stopOnTerminate": .bool(false), "stationaryRadius": .int(25)],
      reset: false,
      platform: .ios
    ).current
    store.loadResult = .loaded(cfg)
    store.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")

    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store, locationHub: hub)
    let locationPort = FakeIOSLocationSurvivalPort()
    let activityPort = FakeIOSMotionActivityPort()
    let scheduler = ManualMotionTimerScheduler()
    let executor = IOSMotionEffectExecutor(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      activityPort: activityPort,
      timerScheduler: scheduler
    )
    executor.attach()

    // Cold restore while stationary: stationaryAnchor is nil.
    _ = try await runtime.restore(.appLaunch)
    XCTAssertEqual(runtime.currentMotionState.phase, .stationary)
    XCTAssertNil(runtime.currentMotionState.stationaryAnchor)

    // Exit region delivers the CLCircularRegion center + a clearly outside fix -> transitions to Moving!
    let exitedRegion = MonitoredRegionSnapshot(
      identifier: StationaryRegionId.make(transitionId: 4),
      latitude: 50.4500,
      longitude: 30.5200,
      radiusMeters: 25.0
    )
    let exitFix = LocationFix(
      latitude: 50.4525,
      longitude: 30.5200,
      accuracy: 8.0,
      timestampMs: 5_000,
      elapsedRealtimeMs: 5_000
    )
    executor.handleStationaryRegionExit(region: exitedRegion, lastLocation: exitFix)
    try? await Task.sleep(nanoseconds: 20_000_000)

    hub.deliverLocations([exitFix])
    try? await Task.sleep(nanoseconds: 20_000_000)

    XCTAssertEqual(runtime.currentMotionState.phase, .tracking)
    XCTAssertTrue(runtime.currentMotionState.isMoving)
  }

  func testArmStationaryRegionTimeoutAndStaleCompletionDoNotLeakOrOverwriteNewerRegion() async throws {
    @MainActor
    final class DeferredArmLocationPort: FakeIOSLocationSurvivalPort {
      var deferredCompletions: [String: @MainActor (Bool) -> Void] = [:]
      override func armStationaryRegion(
        identifier: String,
        anchor: MotionAnchor,
        radiusMeters: Double,
        completion: @escaping @MainActor (Bool) -> Void
      ) {
        armedRegions.append((identifier, anchor, radiusMeters))
        deferredCompletions[identifier] = completion
      }
    }

    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub)
    let locationPort = DeferredArmLocationPort()
    let activityPort = FakeIOSMotionActivityPort()
    let scheduler = ManualMotionTimerScheduler()
    let executor = IOSMotionEffectExecutor(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      activityPort: activityPort,
      timerScheduler: scheduler,
      armRegionTimeoutMs: 5_000
    )
    executor.attach()

    _ = try await runtime.start() // transitionId 1, settling
    hub.deliverLocations([
      LocationFix(latitude: 50.45, longitude: 30.52, accuracy: 8.0, timestampMs: 1_000, elapsedRealtimeMs: 1_000)
    ])
    try? await Task.sleep(nanoseconds: 15_000_000)
    XCTAssertNotNil(locationPort.deferredCompletions["wisetracker.stationary.1"])

    // Force move to transition 2 before region 1 finishes arming.
    _ = try await runtime.changePace(isMoving: true)
    let staleCompletion = locationPort.deferredCompletions["wisetracker.stationary.1"]
    staleCompletion?(true)

    // Stale region 1 completion must NOT overwrite activeStationaryRegionId and MUST remove the stale region!
    XCTAssertNil(executor.activeStationaryRegionId)
    XCTAssertTrue(locationPort.removedRegionIds.contains("wisetracker.stationary.1"))
  }

  func testElasticityAndSetConfigUpdateActiveStreamAndPreventSuspend() async throws {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, clock: FakeClock(nowMs: 10_000))
    let locationPort = FakeIOSLocationSurvivalPort()
    let activityPort = FakeIOSMotionActivityPort()
    let scheduler = ManualMotionTimerScheduler()

    var preventStopCalls = 0
    let executor = IOSMotionEffectExecutor(
      runtime: runtime,
      locationHub: hub,
      locationPort: locationPort,
      activityPort: activityPort,
      timerScheduler: scheduler
    )
    executor.onStopPreventSuspendAndHeartbeat = { preventStopCalls += 1 }
    executor.attach()

    _ = try await runtime.setConfig(["isMoving": .bool(true), "distanceFilter": .int(10)])
    _ = try await runtime.start()
    hub.deliverLocations([
      LocationFix(latitude: 50.45, longitude: 30.52, accuracy: 8.0, speed: 0.0, timestampMs: 1_000, elapsedRealtimeMs: 1_000)
    ])
    try? await Task.sleep(nanoseconds: 15_000_000)
    XCTAssertEqual(provider.lastMergedSettings?.distanceFilterMeters, 10.0)

    // High speed triggers elasticity -> updates LocationHub stream distanceFilter.
    _ = try await runtime.processTrackingFix(
      LocationFix(latitude: 50.451, longitude: 30.52, accuracy: 8.0, speed: 25.0, timestampMs: 2_000, elapsedRealtimeMs: 2_000)
    )
    XCTAssertGreaterThan(provider.lastMergedSettings?.distanceFilterMeters ?? 0, 10.0)

    // Runtime setConfig changes desiredAccuracy and disables preventSuspend -> applied immediately.
    _ = try await runtime.setConfig(["desiredAccuracy": .int(100), "preventSuspend": .bool(false)])
    XCTAssertEqual(provider.lastMergedSettings?.accuracy, .low)
    XCTAssertGreaterThanOrEqual(preventStopCalls, 1)

    // Stopping removes any active stationary region.
    _ = try await runtime.stop()
    XCTAssertFalse(executor.isContinuousStreamActive)
  }
}
