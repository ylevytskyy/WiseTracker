import XCTest

@testable import WiseTrackerCore

private final class OrderLog: @unchecked Sendable {
  private let lock = NSLock()
  private var _items: [String] = []
  var items: [String] { lock.withLock { _items } }
  func add(_ s: String) { lock.withLock { _items.append(s) } }
  func clear() { lock.withLock { _items = [] } }
}

private final class OrderHooks: GeofenceRuntimeHooks, @unchecked Sendable {
  let order: OrderLog
  init(_ order: OrderLog) { self.order = order }
  func onFix(_ fix: GeofenceFix) {}
  func onForce() { order.add("force") }
  func onStopped() {}
  func prepareGeofences() async { order.add("prepare") }
}

/// prepareGeofences suspends until released, like a worker busy with a long reconcile.
private final class BlockedPrepareHooks: GeofenceRuntimeHooks, @unchecked Sendable {
  private let lock = NSLock()
  private var continuation: CheckedContinuation<Void, Never>?
  private var released = false
  func onFix(_ fix: GeofenceFix) {}
  func onForce() {}
  func onStopped() {}
  func prepareGeofences() async {
    await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in
      let resumeNow = lock.withLock { () -> Bool in
        if released { return true }
        continuation = k
        return false
      }
      if resumeNow { k.resume() }
    }
  }
  func release() {
    let k = lock.withLock { () -> CheckedContinuation<Void, Never>? in
      released = true
      defer { continuation = nil }
      return continuation
    }
    k?.resume()
  }
}

@MainActor
final class GeofenceModeSwitchOrderTests: XCTestCase {
  func testStartGeofencesPreparesTheGeofenceWakeSourceBeforeTheMotionEffectsRun() async throws {
    let order = OrderLog()
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: nil, clock: FakeClock(nowMs: 10_000))
    runtime.geofenceHooks = OrderHooks(order)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    runtime.onMotionEffects = { _, _, _ in order.add("effects") }
    _ = try await runtime.ready(bridgeId: "b1")
    _ = try await runtime.start()
    order.clear()
    _ = try await runtime.startGeofences()
    let items = order.items
    guard let prepare = items.firstIndex(of: "prepare"), let effects = items.firstIndex(of: "effects") else {
      return XCTFail("expected prepare and effects, got \(items)")
    }
    XCTAssertLessThan(prepare, effects, "rule 6: the geofence owner comes on before the motion SLC owner goes off")
  }

  func testStartGeofencesCompletesWhileTheGeofenceWorkerIsBlocked() async throws {
    let hooks = BlockedPrepareHooks()
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: nil, clock: FakeClock(nowMs: 10_000))
    runtime.geofenceHooks = hooks
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1")
    let done = XCTestExpectation(description: "startGeofences returned")
    let task = Task { @MainActor in
      _ = try await runtime.startGeofences()
      done.fulfill()
    }
    await fulfillment(of: [done], timeout: 8)
    hooks.release()
    _ = try? await task.value
    // A later runtime command is not stalled either.
    _ = try await runtime.stop()
  }

  func testStartDoesNotPrepareTheGeofenceWakeSource() async throws {
    let order = OrderLog()
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: nil, clock: FakeClock(nowMs: 10_000))
    runtime.geofenceHooks = OrderHooks(order)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1")
    order.clear()
    _ = try await runtime.start()
    XCTAssertFalse(order.items.contains("prepare"))
  }
}
