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

  private func makeExecutor(nowMs: Int64 = 10_000) async throws -> (IOSMotionEffectExecutor, TrackingRuntimeCore) {
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, locationStore: store, clock: FakeClock(nowMs: nowMs))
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

  /// How old the location was that iOS handed over on the 2027-01-02 walk: it saw the app relaunch at 19:03 and gave
  /// the place of 14:26, which was then recorded and uploaded as a new point.
  private static let hoursMs: Int64 = 16_599_000

  func testAnOldLocationIosHandsOverIsNotRecorded() async throws {
    let (executor, runtime) = try await makeExecutor(nowMs: 1_000 + Self.hoursMs)
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    executor.handleSignificantLocationUpdate([slcFix(37.0)])
    await settle { events.names.contains("location") }
    XCTAssertFalse(events.names.contains("location"))
    XCTAssertTrue(store.inserted.isEmpty, "a place from hours ago is not a new point")
    XCTAssertEqual(hooks.fixes.count, 1, "the geofences still get it")
  }

  func testALocationFiveMinutesOldIsStillRecorded() async throws {
    let (executor, runtime) = try await makeExecutor(nowMs: 1_000 + 300_000)
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    executor.handleSignificantLocationUpdate([slcFix(37.0)])
    await settle { events.names.contains("location") }
    XCTAssertEqual(store.inserted.count, 1)
  }

  // With more geofences than iOS has places, this can be the only position that picks the nearest ones.
  func testAnOldLocationInGeofencesModeStillFeedsGeofences() async throws {
    let (executor, runtime) = try await makeExecutor(nowMs: 1_000 + Self.hoursMs)
    _ = try await runtime.startGeofences()
    executor.handleSignificantLocationUpdate([slcFix(37.0)])
    await settle { !hooks.fixes.isEmpty }
    XCTAssertEqual(hooks.fixes.count, 1)
  }

  func testAnOldFirstFixOfTheRegularStreamIsNotRecorded() async throws {
    let now = 1_000 + Self.hoursMs
    let (_, runtime) = try await makeExecutor(nowMs: now)
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    _ = try await runtime.processTrackingFix(slcFix(37.0))
    XCTAssertTrue(store.inserted.isEmpty, "a cached place from hours ago is not a new point")

    func fix(_ lat: Double, secondsAgo: Int64) -> LocationFix {
      LocationFix(
        latitude: lat, longitude: -122.0, accuracy: 10, speed: 1.0, timestampMs: 1_700_000_001_000,
        elapsedRealtimeMs: now - secondsAgo * 1_000)
    }
    _ = try await runtime.processTrackingFix(fix(37.001, secondsAgo: 300))
    _ = try await runtime.processTrackingFix(fix(37.002, secondsAgo: 200))
    XCTAssertEqual(store.inserted.count, 2)
  }

  /// iOS hands over several points at once after a pause. Each used to be queued by a task of its own, so they could swap
  /// places, and the filter drops a point older than the last one.
  func testPointsThatComeTogetherAreAllRecordedInOrder() async throws {
    for round in 0..<20 {
      let points = try await recordedTimes(stopAtOnce: false)
      XCTAssertEqual(points, (2...10).map { $0 * 30_000 }, "round \(round)")
    }
  }

  func testPointsThatCameBeforeAStopAreRecorded() async throws {
    let points = try await recordedTimes(stopAtOnce: true)
    XCTAssertEqual(points, (2...10).map { $0 * 30_000 })
  }

  /// Delivers points 2-6 and 7-10 right after each other on a running track. Returns the times of those recorded.
  private func recordedTimes(stopAtOnce: Bool) async throws -> [Int64] {
    let store = FakeLocationStore()
    let hub = LocationHub(provider: FakeLocationProviderForMotion())
    let runtime = TrackingRuntimeCore(
      platform: .ios, locationHub: hub, locationStore: store, clock: FakeClock(nowMs: 310_000))
    let executor = IOSMotionEffectExecutor(
      runtime: runtime, locationHub: hub, locationPort: FakeIOSLocationSurvivalPort(),
      activityPort: FakeIOSMotionActivityPort(), timerScheduler: ManualMotionTimerScheduler())
    executor.attach()
    _ = try await runtime.setConfig(["isMoving": .bool(true)])
    _ = try await runtime.start()
    func deliver(_ numbers: ClosedRange<Int64>) {
      hub.deliverLocations(
        numbers.map {
          LocationFix(
            latitude: 50 + Double($0) * 0.0005, longitude: 30, accuracy: 8, speed: 2, timestampMs: $0 * 30_000,
            elapsedRealtimeMs: $0 * 30_000)
        })
    }
    deliver(1...1)
    try? await Task.sleep(nanoseconds: 15_000_000)
    let before = store.inserted.count
    deliver(2...6)
    deliver(7...10)
    if stopAtOnce { _ = try await runtime.stop() }
    try? await Task.sleep(nanoseconds: 30_000_000)
    return store.inserted.dropFirst(before).map(\.occurredAtMs)
  }

  func testAFixThatComesLateInARunningTrackIsRecorded() async throws {
    let clock = FakeClock(nowMs: 10_000)
    let runtime = TrackingRuntimeCore(platform: .ios, locationStore: store, clock: clock)
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    _ = try await runtime.processTrackingFix(slcFix(37.0))
    clock.currentMs = 2_000_000
    _ = try await runtime.processTrackingFix(
      LocationFix(latitude: 37.001, longitude: -122.0, accuracy: 10, timestampMs: 1_700_000_061_000, elapsedRealtimeMs: 61_000))
    XCTAssertEqual(store.inserted.count, 2, "30 minutes late, but newer than the last point")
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
