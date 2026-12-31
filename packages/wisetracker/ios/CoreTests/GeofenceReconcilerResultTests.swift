import XCTest

@testable import WiseTrackerCore

final class GeofenceReconcilerResultTests: XCTestCase {
  private let registry = FakeGeofenceRegistry()
  private let native = FakeNativeGeofences()
  private var reconciler: GeofenceReconciler!

  override func setUp() {
    reconciler = GeofenceReconciler(registry: registry, native: native, events: FakeGeofenceEvents(), log: FakeGeofenceLog())
  }

  func testTheResultNamesTheIdsRegisteredByThisCallOnly() async throws {
    let first = try await reconciler.reconcileResult(desired: [sg(1), sg(2)], epoch: "e1", capacity: 20, emitEvents: false)
    XCTAssertEqual(first.onIds, [1, 2])
    XCTAssertFalse(first.failed)
    let second = try await reconciler.reconcileResult(desired: [sg(1), sg(2), sg(3)], epoch: "e1", capacity: 20, emitEvents: false)
    XCTAssertEqual(second.onIds, [3])
    let third = try await reconciler.reconcileResult(desired: [sg(1), sg(2), sg(3)], epoch: "e1", capacity: 20, emitEvents: false)
    XCTAssertEqual(third.onIds, [])
  }

  func testAFailedAddIsNotInTheResultAndAnADDINGRetryIsReportedWhenItSucceeds() async throws {
    native.failAdd = [2]
    let first = try await reconciler.reconcileResult(desired: [sg(1), sg(2)], epoch: "e1", capacity: 20, emitEvents: false)
    XCTAssertEqual(first.onIds, [1])
    XCTAssertTrue(first.failed)
    native.failAdd = []
    let second = try await reconciler.reconcileResult(desired: [sg(1), sg(2)], epoch: "e1", capacity: 20, emitEvents: false)
    XCTAssertEqual(second.onIds, [2])
  }

  func testARowReAddedUnderANewEpochIsAddedButNotInTheChangeOnList() async throws {
    registry.seed(1, .active, epoch: "e0")
    let events = FakeGeofenceEvents()
    let r = GeofenceReconciler(registry: registry, native: native, events: events, log: FakeGeofenceLog())
    let result = try await r.reconcileResult(desired: [sg(1)], epoch: "e1", capacity: 20, emitEvents: true)
    XCTAssertEqual(result.addedIds, [1])
    XCTAssertEqual(result.onIds, [], "the geofenceschange on-list is unchanged")
    XCTAssertEqual(result.removedIds, [1])
    XCTAssertTrue(events.events.isEmpty)
    XCTAssertEqual(native.addCalls, [[1]])
  }

  func testAddedIdsHoldFreshAndRetriedRowsAndNotFailedOnes() async throws {
    registry.seed(1, .adding)
    native.failAdd = [3]
    let result = try await reconciler.reconcileResult(desired: [sg(1), sg(2), sg(3)], epoch: "e1", capacity: 20, emitEvents: false)
    XCTAssertEqual(result.addedIds, [1, 2])
    XCTAssertEqual(result.onIds, [1, 2])
    XCTAssertTrue(result.removedIds.isEmpty)
  }

  func testRemovedIdsNameTheRowsThisCallTriedToRemove() async throws {
    registry.seed(1, .active)
    registry.seed(2, .active)
    let result = try await reconciler.reconcileResult(desired: [sg(2)], epoch: "e1", capacity: 20, emitEvents: false)
    XCTAssertEqual(result.removedIds, [1])
    XCTAssertTrue(result.addedIds.isEmpty)
  }

  func testTheBoolReconcileStillReportsFailure() async throws {
    native.failAdd = [1]
    let failed = try await reconciler.reconcile(desired: [sg(1)], epoch: "e1", capacity: 20, emitEvents: false)
    XCTAssertTrue(failed)
  }
}
