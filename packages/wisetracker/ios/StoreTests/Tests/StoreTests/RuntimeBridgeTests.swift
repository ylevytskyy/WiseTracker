import XCTest

@MainActor
final class RuntimeBridgeTests: XCTestCase {
  func testBridgeReloadPreservesTrackingAndFlushes100EventBufferOnSimulator() async throws {
    let runtime = TrackingRuntimeCore()
    var b1Events: [TrackingEvent<RuntimePayload>] = []
    var b2Events: [TrackingEvent<RuntimePayload>] = []

    runtime.attachBridge(bridgeId: "sim-b1") { b1Events.append($0) }
    _ = try await runtime.ready(bridgeId: "sim-b1", config: ["distanceFilter": .int(15)])
    let started = try await runtime.start()
    XCTAssertTrue(started.enabled)

    try await runtime.watchPosition(bridgeId: "sim-b1", watchId: "sim-watch-1", options: [:])
    XCTAssertEqual(runtime.activeWatchIds, ["sim-watch-1"])

    // Simulate JS reload on device: bridge 1 detaches
    runtime.detachBridge(bridgeId: "sim-b1")
    let afterDetach = try await runtime.getState()
    XCTAssertTrue(afterDetach.enabled)
    XCTAssertTrue(runtime.activeWatchIds.isEmpty)

    // Emit 110 locations + 3 heartbeats while detached/not-ready
    for i in 1...110 {
      runtime.emitEvent(name: "location", payload: .object(["seq": .int(i)]))
    }
    for i in 1...3 {
      runtime.emitEvent(name: "heartbeat", payload: .object(["seq": .int(i)]))
    }

    // Bridge 2 attaches and calls ready(reset: false)
    runtime.attachBridge(bridgeId: "sim-b2") { b2Events.append($0) }
    let restored = try await runtime.ready(bridgeId: "sim-b2", config: ["reset": .bool(false)])
    XCTAssertTrue(restored.enabled)

    let locEvents = b2Events.filter { $0.name == "location" }
    let hbEvents = b2Events.filter { $0.name == "heartbeat" }
    XCTAssertEqual(locEvents.count, 100)
    XCTAssertEqual(locEvents.first?.payload, .object(["seq": .int(11)]))
    XCTAssertEqual(locEvents.last?.payload, .object(["seq": .int(110)]))
    XCTAssertEqual(hbEvents.count, 3)
  }
}
