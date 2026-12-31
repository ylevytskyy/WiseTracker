import XCTest

@testable import WiseTrackerCore

private final class RecordingHooks: GeofenceRuntimeHooks, @unchecked Sendable {
  private let lock = NSLock()
  private var _fixes: [GeofenceFix] = []
  private var _forces = 0
  private var _stops = 0
  var fixes: [GeofenceFix] { lock.withLock { _fixes } }
  var forces: Int { lock.withLock { _forces } }
  var stops: Int { lock.withLock { _stops } }
  func reset() { lock.withLock { _fixes = []; _forces = 0; _stops = 0 } }
  func onFix(_ fix: GeofenceFix) { lock.withLock { _fixes.append(fix) } }
  func onForce() { lock.withLock { _forces += 1 } }
  func onStopped() { lock.withLock { _stops += 1 } }
}

private let filterConfig: [String: RuntimePayload] = [
  "geolocation": .object([
    "distanceFilter": .int(10),
    "filter": .object([
      "policy": .string("Conservative"),
      "trackingAccuracyThreshold": .int(100),
      "odometerUseKalmanFilter": .bool(false),
    ]),
  ])
]

private func fix(_ lat: Double, accuracy: Double = 8, elapsed: Int64 = 1_000) -> LocationFix {
  LocationFix(
    latitude: lat, longitude: -122.0, accuracy: accuracy, speed: 5.0, timestampMs: 1_700_000_000_000 + elapsed,
    elapsedRealtimeMs: elapsed)
}

@MainActor
final class GeofenceRuntimeHooksTests: XCTestCase {
  private let hooks = RecordingHooks()

  private func makeRuntime(hub: LocationHub? = nil, clock: ProtectedClock = FakeClock(nowMs: 10_000), timer: LocationTimerScheduler? = nil)
    -> TrackingRuntimeCore
  {
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, clock: clock, timerScheduler: timer)
    runtime.geofenceHooks = hooks
    runtime.attachBridge(bridgeId: "b1") { _ in }
    return runtime
  }

  // MARK: fixes

  func testAnAcceptedTrackingFixFeedsTheHook() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1", config: filterConfig)
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    hooks.reset()
    let decision = try await runtime.processTrackingFix(fix(37.0, accuracy: 8, elapsed: 2_000))
    guard case .accept = decision else { return XCTFail("expected accept, got \(decision)") }
    XCTAssertEqual(hooks.fixes, [GeofenceFix(lat: 37.0, lon: -122.0, accuracy: 8, monotonicMs: 2_000, timeMs: 1_700_000_002_000)])
  }

  func testAFilterRejectedTrackingFixFeedsTheHook() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1", config: filterConfig)
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    hooks.reset()
    let decision = try await runtime.processTrackingFix(fix(37.0, accuracy: 150, elapsed: 3_000))
    guard case .reject = decision else { return XCTFail("expected reject, got \(decision)") }
    XCTAssertEqual(hooks.fixes, [GeofenceFix(lat: 37.0, lon: -122.0, accuracy: 150, monotonicMs: 3_000, timeMs: 1_700_000_003_000)])
  }

  func testAFixWhileDisabledIsIgnoredAndDoesNotFeedTheHook() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1", config: filterConfig)
    hooks.reset()
    let decision = try await runtime.processTrackingFix(fix(37.0, elapsed: 4_000))
    XCTAssertEqual(decision, .ignore(reason: "disabled"))
    XCTAssertTrue(hooks.fixes.isEmpty)
  }

  func testTheTransitionFixOfAMotionChangeFeedsTheHook() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1", config: filterConfig)
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    let tid = runtime.currentMotionState.transitionId
    hooks.reset()
    let anchor = MotionAnchor(latitude: 37.5, longitude: -122.5, accuracy: 15, timestampMs: 1_700_000_005_000, elapsedRealtimeMs: 5_000)
    _ = try await runtime.submitMotionInput(.transitionFixResult(transitionId: tid, fix: anchor))
    XCTAssertEqual(hooks.fixes, [GeofenceFix(lat: 37.5, lon: -122.5, accuracy: 15, monotonicMs: 5_000, timeMs: 1_700_000_005_000)])
  }

  func testAGetCurrentPositionFixFeedsTheHookWhileEnabled() async throws {
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let clock = FakeClock(nowMs: 50_000)
    let runtime = makeRuntime(hub: hub, clock: clock, timer: FakeTimerScheduler())
    _ = try await runtime.ready(bridgeId: "b1")
    _ = try await runtime.start()
    hooks.reset()
    let task = Task { @MainActor in try await runtime.getCurrentPosition(options: ["samples": .int(1)]) }
    for _ in 0..<20 where hub.activeLeaseCount == 0 { await Task.yield() }
    hub.deliverLocations([fix(48.0, accuracy: 12, elapsed: 50_100)])
    _ = try await task.value
    XCTAssertEqual(hooks.fixes, [GeofenceFix(lat: 48.0, lon: -122.0, accuracy: 12, monotonicMs: 50_100, timeMs: 1_700_000_050_100)])
  }

  func testAGetCurrentPositionFixWhileDisabledDoesNotFeedTheHook() async throws {
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let runtime = makeRuntime(hub: hub, clock: FakeClock(nowMs: 50_000), timer: FakeTimerScheduler())
    _ = try await runtime.ready(bridgeId: "b1")
    hooks.reset()
    let task = Task { @MainActor in try await runtime.getCurrentPosition(options: ["samples": .int(1)]) }
    for _ in 0..<20 where hub.activeLeaseCount == 0 { await Task.yield() }
    hub.deliverLocations([fix(48.0, accuracy: 12, elapsed: 50_100)])
    _ = try await task.value
    XCTAssertTrue(hooks.fixes.isEmpty)
  }

  func testEachWatchPositionFixFeedsTheHookWhileEnabled() async throws {
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let runtime = makeRuntime(hub: hub, clock: FakeClock(nowMs: 20_000), timer: FakeTimerScheduler())
    _ = try await runtime.ready(bridgeId: "b1")
    _ = try await runtime.start()
    try await runtime.watchPosition(bridgeId: "b1", watchId: "w-1", options: ["interval": .int(1000)])
    hooks.reset()
    hub.deliverLocations([fix(48.0, accuracy: 9, elapsed: 26_000), fix(48.1, accuracy: 9, elapsed: 27_000)])
    XCTAssertEqual(
      hooks.fixes,
      [
        GeofenceFix(lat: 48.0, lon: -122.0, accuracy: 9, monotonicMs: 26_000, timeMs: 1_700_000_026_000),
        GeofenceFix(lat: 48.1, lon: -122.0, accuracy: 9, monotonicMs: 27_000, timeMs: 1_700_000_027_000),
      ])
  }

  func testAWatchPositionFixWhileDisabledDoesNotFeedTheHook() async throws {
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let runtime = makeRuntime(hub: hub, clock: FakeClock(nowMs: 20_000), timer: FakeTimerScheduler())
    _ = try await runtime.ready(bridgeId: "b1")
    try await runtime.watchPosition(bridgeId: "b1", watchId: "w-1", options: ["interval": .int(1000)])
    hooks.reset()
    hub.deliverLocations([fix(48.0, accuracy: 9, elapsed: 26_000)])
    XCTAssertTrue(hooks.fixes.isEmpty)
  }

  // MARK: forced evaluations

  func testReadyForcesOneEvaluation() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1")
    XCTAssertEqual(hooks.forces, 1)
    XCTAssertEqual(hooks.stops, 0)
  }

  func testRestoreForcesOneEvaluation() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.restore(.appLaunch)
    XCTAssertEqual(hooks.forces, 1)
  }

  func testStartForcesOneEvaluation() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1")
    hooks.reset()
    _ = try await runtime.start()
    XCTAssertEqual(hooks.forces, 1)
    XCTAssertEqual(hooks.stops, 0)
  }

  func testStartGeofencesForcesOneEvaluation() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1")
    hooks.reset()
    _ = try await runtime.startGeofences()
    XCTAssertEqual(hooks.forces, 1)
    XCTAssertEqual(hooks.stops, 0)
  }

  func testEnteringStationaryForcesOneEvaluation() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1")
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    hooks.reset()
    _ = try await runtime.changePace(isMoving: true)
    XCTAssertEqual(hooks.forces, 0, "a pace change that keeps the phase must not force")
    _ = try await runtime.changePace(isMoving: false)
    XCTAssertEqual(runtime.currentMotionState.phase, .settling)
    hooks.reset()
    let tid = runtime.currentMotionState.transitionId
    _ = try await runtime.submitMotionInput(.stationaryRegionArmed(transitionId: tid, success: true, anchor: nil))
    XCTAssertEqual(runtime.currentMotionState.phase, .stationary)
    XCTAssertEqual(hooks.forces, 1)
    XCTAssertEqual(hooks.stops, 0)
  }

  func testStopCallsOnStoppedOnceAndDoesNotForce() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1")
    _ = try await runtime.start()
    hooks.reset()
    _ = try await runtime.stop()
    XCTAssertEqual(hooks.stops, 1)
    XCTAssertEqual(hooks.forces, 0)
  }

  func testNoHooksInstalledIsHarmless() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1")
    _ = try await runtime.start()
    _ = try await runtime.stop()
  }

  // MARK: settings

  func testGeofenceSettingsReadsEnabledModeAndProximityRadius() async throws {
    let runtime = makeRuntime()
    _ = try await runtime.ready(bridgeId: "b1")
    XCTAssertEqual(
      runtime.geofenceSettings(), GeofenceSettings(enabled: false, trackingMode: .location, proximityRadius: 2000))
    _ = try await runtime.setConfig(["geolocation": .object(["geofenceProximityRadius": .int(1500)])])
    _ = try await runtime.startGeofences()
    XCTAssertEqual(
      runtime.geofenceSettings(), GeofenceSettings(enabled: true, trackingMode: .geofences, proximityRadius: 1500))
    _ = try await runtime.start()
    XCTAssertEqual(runtime.geofenceSettings().trackingMode, .location)
  }
}
