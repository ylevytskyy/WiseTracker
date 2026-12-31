import XCTest

@testable import WiseTrackerCore

/// iOS 27 releases a backgrounded app's keep-alive when its CLLocationManager has a distance filter set
/// ("#cblsPowerSaver ... eligibleForReleasingProcessAssertion", iPhone 13 Pro, 2026-12-15) and suspends it.
/// So the OS filter stays off and the distance filter is applied to the delivered fixes instead.
final class SoftwareDistanceFilterTests: XCTestCase {
  /// 0.0001 degrees of latitude is about 11.1 m.
  private func fix(_ northSteps: Double, at ms: Int64) -> LocationFix {
    LocationFix(
      latitude: 50.4500 + northSteps * 0.0001, longitude: 30.5230, accuracy: 5.0,
      timestampMs: ms, elapsedRealtimeMs: ms)
  }

  func testTheFirstFixAlwaysPasses() {
    var filter = SoftwareDistanceFilter()
    XCTAssertEqual(filter.admit([fix(0, at: 1)], distanceFilterMeters: 10).count, 1)
  }

  func testAFixCloserThanTheFilterToTheLastPassedFixIsDropped() {
    var filter = SoftwareDistanceFilter()
    _ = filter.admit([fix(0, at: 1)], distanceFilterMeters: 10)
    // 0.5 steps is about 5.6 m: under 10 m.
    XCTAssertTrue(filter.admit([fix(0.5, at: 2)], distanceFilterMeters: 10).isEmpty)
  }

  func testDistanceIsMeasuredFromTheLastPassedFixNotTheLastSeenOne() {
    var filter = SoftwareDistanceFilter()
    _ = filter.admit([fix(0, at: 1)], distanceFilterMeters: 10)
    // About 5.6 m, then about 11.1 m from the first fix: the second one passes.
    let passed = filter.admit([fix(0.5, at: 2), fix(1, at: 3)], distanceFilterMeters: 10)
    XCTAssertEqual(passed.map { $0.timestampMs }, [3])
  }

  func testNoFilterPassesEveryFix() {
    var filter = SoftwareDistanceFilter()
    let fixes = [fix(0, at: 1), fix(0, at: 2), fix(0.1, at: 3)]
    XCTAssertEqual(filter.admit(fixes, distanceFilterMeters: 0).count, 3)
  }

  func testAfterResetTheNextFixPassesAgain() {
    var filter = SoftwareDistanceFilter()
    _ = filter.admit([fix(0, at: 1)], distanceFilterMeters: 10)
    filter.reset()
    XCTAssertEqual(filter.admit([fix(0.1, at: 2)], distanceFilterMeters: 10).count, 1)
  }

  func testTheOsDistanceFilterIsAlwaysOff() {
    XCTAssertEqual(SoftwareDistanceFilter.osDistanceFilterMeters(for: 10), 0)
    XCTAssertEqual(SoftwareDistanceFilter.osDistanceFilterMeters(for: 5), 0)
    XCTAssertEqual(SoftwareDistanceFilter.osDistanceFilterMeters(for: 0), 0)
  }
}
