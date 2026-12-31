import XCTest

@testable import WiseTrackerCore

final class GeofenceReconcilerTests: XCTestCase {
  private let registry = FakeGeofenceRegistry()
  private let native = FakeNativeGeofences()
  private let events = FakeGeofenceEvents()
  private let log = FakeGeofenceLog()
  private var reconciler: GeofenceReconciler!

  override func setUp() {
    reconciler = GeofenceReconciler(registry: registry, native: native, events: events, log: log)
  }

  private func desired(_ n: Int64) -> [StoredGeofence] { (1...n).map { sg($0) } }
  private func ev(_ on: [Int64], _ off: [String] = []) -> FakeGeofenceEvents.Event { .init(on: on, off: off) }

  func testAddsEverythingOnFirstReconcileAndReportsItInOneEvent() async throws {
    let failed = try await reconciler.reconcile(desired: desired(3), epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertFalse(failed)
    XCTAssertEqual(native.addCalls, [[1, 2, 3]])
    XCTAssertEqual(Set(registry.rowList.map { $0.state }), [.active])
    XCTAssertEqual(events.events, [ev([1, 2, 3])])
  }

  func testSavesTheAddingRowsBeforeCallingTheNativeAdd() async throws {
    let spy = OrderSpyNative(registry: registry)
    let r = GeofenceReconciler(registry: registry, native: spy, events: events, log: log)
    _ = try await r.reconcile(desired: desired(2), epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertEqual(spy.order, ["native.add after saveAdding:[1, 2]"])
  }

  func testOneOfTwentyAddsFailingReportsNineteenAndTheNextReconcileRetriesIt() async throws {
    native.failAdd = [7]
    let failed = try await reconciler.reconcile(desired: desired(20), epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertTrue(failed)
    XCTAssertEqual(events.events.count, 1)
    XCTAssertEqual(events.events[0].on.count, 19)
    XCTAssertFalse(events.events[0].on.contains(7))
    XCTAssertNil(registry.state(7))
    XCTAssertEqual(registry.rowList.count, 19)

    native.failAdd = []
    native.clearCalls()
    _ = try await reconciler.reconcile(desired: desired(20), epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertEqual(native.addCalls, [[7]])
    XCTAssertEqual(events.events.last, ev([7]))
    XCTAssertEqual(registry.rowList.count, 20)
  }

  func testACrashAfterSaveAddingRetriesTheAddingRowFirstAndNeverExceedsCapacity() async throws {
    for id in Int64(1)...19 { registry.seed(id, .active) }
    registry.seed(20, .adding)  // saveAdding happened, native.add never did
    _ = try await reconciler.reconcile(desired: desired(20), epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertEqual(native.addCalls, [[20]])
    XCTAssertEqual(registry.rowList.count, 20)

    let r2 = FakeGeofenceRegistry()
    let n2 = FakeNativeGeofences()
    r2.seed(1, .active)
    r2.seed(2, .active)
    r2.seed(3, .adding)
    let rec2 = GeofenceReconciler(registry: r2, native: n2, events: FakeGeofenceEvents(), log: log)
    _ = try await rec2.reconcile(desired: [sg(4), sg(1), sg(2), sg(3)], epoch: "e1", capacity: 3, emitEvents: true)
    // Id 4 is fresh but there is no free slot: only the interrupted add is retried.
    XCTAssertEqual(n2.addCalls, [[3]])
    XCTAssertEqual(r2.rowList.count, 3)
  }

  func testAnEpochChangeRemovesAndReAddsEveryGeofence() async throws {
    for id in Int64(1)...3 { registry.seed(id, .active, epoch: "old") }
    _ = try await reconciler.reconcile(desired: desired(3), epoch: "new", capacity: 20, emitEvents: true)
    XCTAssertEqual(native.removeCalls, [["wisetracker.geofence.1", "wisetracker.geofence.2", "wisetracker.geofence.3"]])
    XCTAssertEqual(native.addCalls, [[1, 2, 3]])
    XCTAssertEqual(Set(registry.rowList.map { $0.epoch }), ["new"])
    XCTAssertEqual(Set(registry.rowList.map { $0.state }), [.active])
    XCTAssertTrue(events.events.isEmpty)  // the set the app sees did not change
  }

  func testAReplacedGeofenceWithANewIdAndTheSameIdentifierIsInOnAndOff() async throws {
    registry.seed(1, .active, identifier: "home")
    _ = try await reconciler.reconcile(desired: [sg(2, identifier: "home")], epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertEqual(events.events, [ev([2], ["home"])])
    XCTAssertEqual(registry.ids, [2])
  }

  func testNothingChangedEmitsNoEventAndMakesNoNativeCall() async throws {
    for id in Int64(1)...3 { registry.seed(id, .active) }
    _ = try await reconciler.reconcile(desired: desired(3), epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertTrue(events.events.isEmpty)
    XCTAssertTrue(native.addCalls.isEmpty)
    XCTAssertTrue(native.removeCalls.isEmpty)
  }

  func testAGeofenceNoLongerDesiredIsRemovedAndReportedInOff() async throws {
    for id in Int64(1)...3 { registry.seed(id, .active) }
    _ = try await reconciler.reconcile(desired: [sg(1), sg(3)], epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertEqual(events.events, [ev([], ["g2"])])
    XCTAssertEqual(registry.ids, [1, 3])
  }

  func testAFailedRemovalStaysRemovingIsNotInOffAndIsRetriedNextTime() async throws {
    for id in Int64(1)...2 { registry.seed(id, .active) }
    native.failRemove = [2]
    let failed = try await reconciler.reconcile(desired: [sg(1)], epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertTrue(failed)
    XCTAssertEqual(registry.state(2), .removing)
    XCTAssertTrue(events.events.isEmpty)

    native.failRemove = []
    native.clearCalls()
    _ = try await reconciler.reconcile(desired: [sg(1)], epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertEqual(native.removeCalls, [["wisetracker.geofence.2"]])
    XCTAssertNil(registry.state(2))
    XCTAssertEqual(events.events, [ev([], ["g2"])])
  }

  func testAThrowingNativeAddIsAnUnknownOutcomeSoTheRowsStayAddingAndAreRetriedFirst() async throws {
    native.throwOnAdd = true
    let failed = try await reconciler.reconcile(desired: desired(3), epoch: "e1", capacity: 2, emitEvents: true)
    XCTAssertTrue(failed)
    XCTAssertEqual(registry.ids, [1, 2])
    XCTAssertEqual(Set(registry.rowList.map { $0.state }), [.adding])
    XCTAssertTrue(registry.calls.allSatisfy { !$0.hasPrefix("delete") })
    XCTAssertTrue(events.events.isEmpty)

    native.throwOnAdd = false
    native.clearCalls()
    _ = try await reconciler.reconcile(desired: desired(3), epoch: "e1", capacity: 2, emitEvents: true)
    // The two interrupted adds are retried; id 3 gets no slot because they still hold theirs.
    XCTAssertEqual(native.addCalls, [[1, 2]])
    XCTAssertEqual(Set(registry.rowList.map { $0.state }), [.active])
    XCTAssertEqual(events.events, [ev([1, 2])])
  }

  func testIdsMissingFromAReturnedAddSetAreDeleted() async throws {
    native.failAdd = [2]
    let failed = try await reconciler.reconcile(desired: desired(2), epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertTrue(failed)
    XCTAssertEqual(registry.ids, [1])
  }

  func testClearAllOnAnEmptyRegistryEmitsExactlyOneEmptyEvent() async throws {
    _ = try await reconciler.clearAll(emitEmpty: true)
    XCTAssertEqual(events.events, [ev([])])
    XCTAssertTrue(native.removeCalls.isEmpty)
  }

  func testAThrowingNativeRemoveLeavesRowsRemoving() async throws {
    registry.seed(1, .active)
    native.throwOnRemove = true
    let failed = try await reconciler.reconcile(desired: [], epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertTrue(failed)
    XCTAssertEqual(registry.state(1), .removing)
    XCTAssertTrue(events.events.isEmpty)
  }

  func testFreshAddsAreLimitedToTheFreeSlots() async throws {
    registry.seed(1, .active)
    _ = try await reconciler.reconcile(desired: desired(5), epoch: "e1", capacity: 3, emitEvents: true)
    XCTAssertEqual(native.addCalls, [[2, 3]])
    XCTAssertEqual(registry.rowList.count, 3)
  }

  func testEmitEventsFalseEmitsNothingButStillReconciles() async throws {
    _ = try await reconciler.reconcile(desired: desired(2), epoch: "e1", capacity: 20, emitEvents: false)
    XCTAssertEqual(registry.rowList.count, 2)
    XCTAssertTrue(events.events.isEmpty)
  }

  func testClearAllRemovesEverythingAndEmitsExactlyOneEmptyEvent() async throws {
    for id in Int64(1)...3 { registry.seed(id, .active) }
    _ = try await reconciler.clearAll(emitEmpty: true)
    XCTAssertTrue(registry.rowList.isEmpty)
    XCTAssertEqual(events.events, [ev([])])
  }

  func testClearAllEmitsOneEmptyEventEvenWhenARemovalFailsAndKeepsTheRowRemoving() async throws {
    for id in Int64(1)...3 { registry.seed(id, .active) }
    native.failRemove = [2]
    let failed = try await reconciler.clearAll(emitEmpty: true)
    XCTAssertTrue(failed)
    XCTAssertEqual(registry.ids, [2])
    XCTAssertEqual(registry.state(2), .removing)
    XCTAssertEqual(events.events, [ev([])])
  }

  func testClearAllWithoutEmitEmptyIsSilent() async throws {
    registry.seed(1, .active)
    _ = try await reconciler.clearAll(emitEmpty: false)
    XCTAssertTrue(events.events.isEmpty)
    XCTAssertTrue(registry.rowList.isEmpty)
  }

  func testLogLinesCarryOnlyIdsRequestIdsAndCounts() async throws {
    registry.seed(1, .active, identifier: "secret-home")
    _ = try await reconciler.reconcile(desired: [sg(2, identifier: "secret-work")], epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertFalse(log.lines.isEmpty)
    XCTAssertTrue(log.lines.allSatisfy { !$0.contains("secret") })
  }
}

private final class OrderSpyNative: NativeGeofencePort, @unchecked Sendable {
  let registry: FakeGeofenceRegistry
  private let lock = NSLock()
  private var _order: [String] = []
  var order: [String] { lock.withLock { _order } }
  init(registry: FakeGeofenceRegistry) { self.registry = registry }

  func add(_ list: [StoredGeofence]) async throws -> Set<Int64> {
    let first = registry.calls.first ?? "none"
    lock.withLock { _order.append("native.add after " + first) }
    return Set(list.map { $0.id })
  }

  func remove(_ requestIds: [String]) async throws -> Set<String> { Set(requestIds) }
}
