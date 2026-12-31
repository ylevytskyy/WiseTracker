import XCTest

@testable import WiseTrackerCore

@MainActor
final class GeofencePortsInitialTests: XCTestCase {
  func testGeofenceSettingsCarriesTheInitialTriggerOptionFromConfig() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios, clock: FakeClock(nowMs: 10_000))
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1")
    XCTAssertTrue(runtime.geofenceSettings().initialTriggerEntry, "default config is true")
    _ = try await runtime.setConfig(["geolocation": .object(["geofenceInitialTriggerEntry": .bool(false)])])
    XCTAssertFalse(runtime.geofenceSettings().initialTriggerEntry)
  }

}

final class PendingGeofenceCallbacksTests: XCTestCase {
  func testTheCallbackBufferKeepsTheNewest32AndDrainsInOrder() {
    var buffer = PendingGeofenceCallbacks()
    for i in 1...40 { buffer.append(PendingGeofenceCallbacks.Entry(requestId: "r\(i)", action: .ENTER, receivedAtMs: Int64(i))) }
    let drained = buffer.drain()
    XCTAssertEqual(drained.count, 32)
    XCTAssertEqual(drained.first?.requestId, "r9")
    XCTAssertEqual(drained.last?.requestId, "r40")
    XCTAssertTrue(buffer.drain().isEmpty)
  }
}
