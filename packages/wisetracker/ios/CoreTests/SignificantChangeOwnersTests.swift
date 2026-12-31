import XCTest

@testable import WiseTrackerCore

final class SignificantChangeOwnersTests: XCTestCase {
  func testTheFirstOwnerStartsMonitoring() {
    var owners = SignificantChangeOwners()
    XCTAssertEqual(owners.setGeofence(true), .start)
  }

  func testASecondOwnerDoesNotStartAgain() {
    var owners = SignificantChangeOwners()
    _ = owners.setMotion(true)
    XCTAssertNil(owners.setGeofence(true))
  }

  func testAMotionStopKeepsMonitoringWhileTheGeofenceOwnerIsOn() {
    var owners = SignificantChangeOwners()
    _ = owners.setMotion(true)
    _ = owners.setGeofence(true)
    XCTAssertNil(owners.setMotion(false))
  }

  func testAGeofenceOffKeepsMonitoringWhileMotionIsOn() {
    var owners = SignificantChangeOwners()
    _ = owners.setMotion(true)
    _ = owners.setGeofence(true)
    XCTAssertNil(owners.setGeofence(false))
  }

  func testBothOffStopsMonitoring() {
    var owners = SignificantChangeOwners()
    _ = owners.setMotion(true)
    _ = owners.setGeofence(true)
    _ = owners.setMotion(false)
    XCTAssertEqual(owners.setGeofence(false), .stop)
  }

  func testAStopWithNoOwnerStillStopsSoALeftoverFromADeadProcessGoesAway() {
    var owners = SignificantChangeOwners()
    XCTAssertEqual(owners.setMotion(false), .stop)
    XCTAssertEqual(owners.setMotion(false), .stop)
  }

  func testRepeatingAnOnCallDoesNothing() {
    var owners = SignificantChangeOwners()
    XCTAssertEqual(owners.setMotion(true), .start)
    XCTAssertNil(owners.setMotion(true))
  }
}
