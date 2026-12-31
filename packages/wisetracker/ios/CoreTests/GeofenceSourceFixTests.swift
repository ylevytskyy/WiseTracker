import XCTest

@testable import WiseTrackerCore

private final class SourceHooks: GeofenceRuntimeHooks, @unchecked Sendable {
  private let lock = NSLock()
  private var _fixes: [GeofenceFix] = []
  private var _forces = 0
  var fixes: [GeofenceFix] { lock.withLock { _fixes } }
  var forces: Int { lock.withLock { _forces } }
  func onFix(_ fix: GeofenceFix) { lock.withLock { _fixes.append(fix) } }
  func onForce() { lock.withLock { _forces += 1 } }
  func onStopped() {}
}

private final class EventLog: @unchecked Sendable {
  private let lock = NSLock()
  private var _names: [String] = []
  var names: [String] { lock.withLock { _names } }
  func add(_ n: String) { lock.withLock { _names.append(n) } }
}

private func sourceFix(_ lat: Double = 37.0, accuracy: Double = 50, elapsed: Int64 = 1_000) -> LocationFix {
  LocationFix(
    latitude: lat, longitude: -122.0, accuracy: accuracy, speed: 5.0, timestampMs: 1_700_000_000_000 + elapsed,
    elapsedRealtimeMs: elapsed)
}

@MainActor
final class GeofenceSourceFixTests: XCTestCase {
  private let hooks = SourceHooks()
  private let store = FakeLocationStore()
  private let events = EventLog()

  private func makeRuntime() async throws -> TrackingRuntimeCore {
    let runtime = TrackingRuntimeCore(platform: .ios, locationStore: store, clock: FakeClock(nowMs: 10_000))
    runtime.geofenceHooks = hooks
    let events = self.events
    runtime.attachBridge(bridgeId: "b1") { events.add($0.name) }
    _ = try await runtime.ready(bridgeId: "b1")
    return runtime
  }

  func testAGeofenceSourceFixFeedsTheGeofenceHookOnly() async throws {
    let runtime = try await makeRuntime()
    _ = try await runtime.startGeofences()
    let motionBefore = runtime.currentMotionState
    let odometerBefore = try await runtime.getOdometer()
    let eventsBefore = events.names
    let forcesBefore = hooks.forces
    try await runtime.processGeofenceSourceFix(sourceFix())
    XCTAssertEqual(hooks.fixes, [GeofenceFix(lat: 37.0, lon: -122.0, accuracy: 50, monotonicMs: 1_000, timeMs: 1_700_000_001_000)])
    XCTAssertTrue(store.inserted.isEmpty, "no record")
    XCTAssertEqual(events.names, eventsBefore, "no event")
    let odometerAfter = try await runtime.getOdometer()
    XCTAssertEqual(odometerAfter, odometerBefore)
    XCTAssertEqual(runtime.currentMotionState, motionBefore, "no motion input")
    XCTAssertEqual(hooks.forces, forcesBefore)
  }

  func testAGeofenceSourceFixWhileDisabledIsIgnored() async throws {
    let runtime = try await makeRuntime()
    try await runtime.processGeofenceSourceFix(sourceFix())
    XCTAssertTrue(hooks.fixes.isEmpty)
  }

  func testAnInvalidGeofenceSourceFixIsIgnored() async throws {
    let runtime = try await makeRuntime()
    _ = try await runtime.startGeofences()
    try await runtime.processGeofenceSourceFix(sourceFix(95.0))
    try await runtime.processGeofenceSourceFix(sourceFix(37.0, accuracy: -1))
    XCTAssertTrue(hooks.fixes.isEmpty)
  }
}
