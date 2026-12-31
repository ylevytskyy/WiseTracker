import XCTest

@testable import WiseTrackerCore

final class GeofenceLaunchCleanupTests: XCTestCase {
  private func g(_ id: Int) -> String { "wisetracker.geofence.\(id)" }

  func testCountsOwnedStationaryAndForeignRegionsAndFindsNoOrphansWhenEveryOwnedRegionHasARow() {
    let plan = GeofenceLaunchCleanup.plan(
      regionIdentifiers: [g(1), g(2), "wisetracker.stationary.7", "com.other.region", "home"],
      registeredRequestIds: [g(1), g(2)])
    XCTAssertEqual(plan, .init(owned: 2, stationary: 1, foreign: 2, orphans: []))
  }

  func testAGeofenceRegionWithoutARowIsAnOrphan() {
    let plan = GeofenceLaunchCleanup.plan(regionIdentifiers: [g(1), g(9)], registeredRequestIds: [g(1)])
    XCTAssertEqual(plan.orphans, [g(9)])
    XCTAssertEqual(plan.owned, 1)
  }

  func testAMalformedGeofenceRegionIdIsAnOrphanToo() {
    let plan = GeofenceLaunchCleanup.plan(regionIdentifiers: ["wisetracker.geofence.abc"], registeredRequestIds: [])
    XCTAssertEqual(plan.orphans, ["wisetracker.geofence.abc"])
  }

  func testARowWithoutARegionIsNotCountedAndCreatesNoOrphan() {
    let plan = GeofenceLaunchCleanup.plan(regionIdentifiers: [], registeredRequestIds: [g(1)])
    XCTAssertEqual(plan, .init(owned: 0, stationary: 0, foreign: 0, orphans: []))
  }

  func testStationaryRegionsAreNeverOrphansEvenWithoutRows() {
    let plan = GeofenceLaunchCleanup.plan(regionIdentifiers: ["wisetracker.stationary.3"], registeredRequestIds: [])
    XCTAssertEqual(plan.orphans, [])
    XCTAssertEqual(plan.stationary, 1)
  }

  func testOtherWisetrackerPrefixedRegionsAreNeitherForeignNorOrphans() {
    let plan = GeofenceLaunchCleanup.plan(regionIdentifiers: ["wisetracker.future.1"], registeredRequestIds: [])
    XCTAssertEqual(plan, .init(owned: 0, stationary: 0, foreign: 0, orphans: []))
  }

  func testOrphansKeepTheOrderOfTheRegionList() {
    let plan = GeofenceLaunchCleanup.plan(regionIdentifiers: [g(5), g(3), g(4)], registeredRequestIds: [g(4)])
    XCTAssertEqual(plan.orphans, [g(5), g(3)])
  }

  func testForeignCountFeedsTheIosCapacity() {
    let plan = GeofenceLaunchCleanup.plan(
      regionIdentifiers: ["a", "b", "wisetracker.stationary.1"], registeredRequestIds: [])
    XCTAssertEqual(GeofenceSlots.ios(foreignRegionCount: plan.foreign), 17)
  }
}
