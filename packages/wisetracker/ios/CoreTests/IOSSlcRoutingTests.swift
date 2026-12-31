import XCTest

@testable import WiseTrackerCore

private final class RoutingHooks: GeofenceRuntimeHooks, @unchecked Sendable {
  private let lock = NSLock()
  private var _fixes: [GeofenceFix] = []
  var fixes: [GeofenceFix] { lock.withLock { _fixes } }
  func onFix(_ fix: GeofenceFix) { lock.withLock { _fixes.append(fix) } }
  func onForce() {}
  func onStopped() {}
  /// While `holdPrepare` is set, prepareGeofences suspends (as a busy geofence worker does) until `release()`.
  private var _holdPrepare = false
  private var _prepareStarted = false
  var prepareStarted: Bool { lock.withLock { _prepareStarted } }
  func hold() { lock.withLock { _holdPrepare = true } }
  func release() { lock.withLock { _holdPrepare = false } }
  func prepareGeofences() async {
    lock.withLock { _prepareStarted = true }
    while lock.withLock({ _holdPrepare }) { try? await Task.sleep(nanoseconds: 2_000_000) }
  }
}

private final class RoutedEvents: @unchecked Sendable {
  private let lock = NSLock()
  private var _names: [String] = []
  var names: [String] { lock.withLock { _names } }
  func add(_ n: String) { lock.withLock { _names.append(n) } }
}

@MainActor
final class IOSSlcRoutingTests: XCTestCase {
  private let hooks = RoutingHooks()
  private let store = FakeLocationStore()
  private let events = RoutedEvents()

  private func makeExecutor() async throws -> (IOSMotionEffectExecutor, TrackingRuntimeCore) {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, locationStore: store, clock: FakeClock(nowMs: 10_000))
    runtime.geofenceHooks = hooks
    let events = self.events
    runtime.attachBridge(bridgeId: "b1") { events.add($0.name) }
    _ = try await runtime.ready(bridgeId: "b1")
    let executor = IOSMotionEffectExecutor(
      runtime: runtime, locationHub: hub, locationPort: FakeIOSLocationSurvivalPort(), activityPort: FakeIOSMotionActivityPort(),
      timerScheduler: ManualMotionTimerScheduler())
    return (executor, runtime)
  }

  private func slcFix(_ lat: Double) -> LocationFix {
    LocationFix(
      latitude: lat, longitude: -122.0, accuracy: 100, speed: 5.0, timestampMs: 1_700_000_001_000, elapsedRealtimeMs: 1_000)
  }

  private func settle(until done: () -> Bool) async {
    for _ in 0..<500 where !done() { try? await Task.sleep(nanoseconds: 2_000_000) }
    try? await Task.sleep(nanoseconds: 20_000_000)
  }

  func testASignificantChangeFixInGeofencesModeFeedsGeofencesOnly() async throws {
    let (executor, runtime) = try await makeExecutor()
    _ = try await runtime.startGeofences()
    executor.handleSignificantLocationUpdate([slcFix(37.0)])
    await settle { !hooks.fixes.isEmpty }
    XCTAssertEqual(hooks.fixes.count, 1)
    XCTAssertTrue(store.inserted.isEmpty, "no tracking record")
    XCTAssertFalse(events.names.contains("location"))
  }

  // Review finding 3: the mode must be read on the runtime queue, not before it. A fix that arrives while startGeofences()
  // waits for the geofence worker is queued behind the switch, so it must be routed by the mode the switch sets.
  func testASignificantChangeFixArrivingWhileStartGeofencesIsQueuedFeedsGeofencesOnly() async throws {
    let (executor, runtime) = try await makeExecutor()
    hooks.hold()
    let switched = Task { _ = try await runtime.startGeofences() }
    await settle { hooks.prepareStarted }
    executor.handleSignificantLocationUpdate([slcFix(37.0)])
    try? await Task.sleep(nanoseconds: 50_000_000)  // the executor's routing task runs while the switch is still queued
    hooks.release()
    try await switched.value
    await settle { !hooks.fixes.isEmpty }
    XCTAssertTrue(store.inserted.isEmpty, "no tracking record")
    XCTAssertFalse(events.names.contains("location"))
    XCTAssertEqual(hooks.fixes.count, 1)
  }

  func testASignificantChangeFixInLocationModeStillGoesThroughTracking() async throws {
    let (executor, runtime) = try await makeExecutor()
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    executor.handleSignificantLocationUpdate([slcFix(37.0)])
    await settle { events.names.contains("location") }
    XCTAssertTrue(events.names.contains("location"))
    XCTAssertEqual(store.inserted.count, 1)
  }
}
