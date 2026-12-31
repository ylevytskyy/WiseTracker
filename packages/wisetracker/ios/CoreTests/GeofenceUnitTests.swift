import XCTest

@testable import WiseTrackerCore

final class GeofenceUnitTests: XCTestCase {
  private let base: [String: RuntimePayload] = [
    "identifier": .string("a"), "latitude": .double(1), "longitude": .double(2), "radius": .double(3),
  ]

  private func field(_ extra: [String: RuntimePayload]) -> String? {
    if case .invalid(let f, _) = GeofenceValidator.validate(base.merging(extra) { $1 }) { return f }
    return nil
  }

  func testNonFiniteNumbersAreInvalid() {
    XCTAssertEqual(field(["latitude": .double(.nan)]), "latitude")
    XCTAssertEqual(field(["longitude": .double(.infinity)]), "longitude")
    XCTAssertEqual(field(["radius": .double(.infinity)]), "radius")
    XCTAssertEqual(field(["radius": .double(.nan)]), "radius")
    XCTAssertEqual(field(["loiteringDelay": .double(.nan)]), "loiteringDelay")
  }

  func testIntegersAreNumbersAndBooleansAreNot() {
    let r = GeofenceValidator.validate([
      "identifier": .string("a"), "latitude": .int(1), "longitude": .int(2), "radius": .int(3), "loiteringDelay": .int(7),
    ])
    XCTAssertEqual(
      r,
      .valid(
        GeofenceDefinition(
          identifier: "a", latitude: 1, longitude: 2, radius: 3, notifyOnEntry: false, notifyOnExit: false, notifyOnDwell: false,
          loiteringDelayMs: 7, extras: nil)))
    XCTAssertEqual(field(["radius": .bool(true)]), "radius")
    XCTAssertEqual(field(["notifyOnEntry": .int(1)]), "notifyOnEntry")
    XCTAssertEqual(field(["loiteringDelay": .bool(false)]), "loiteringDelay")
  }

  func testEveryInvalidResultHasAReason() {
    guard case .invalid(_, let reason) = GeofenceValidator.validate(base.merging(["vertices": .array([])]) { $1 }) else {
      return XCTFail("expected invalid")
    }
    XCTAssertEqual(reason, "polygon geofences not supported yet")
  }

  func testIntegralDoubleDelayIsValidAndFractionIsNot() {
    XCTAssertNil(field(["loiteringDelay": .double(1.0)]))
    XCTAssertEqual(field(["loiteringDelay": .double(1.5)]), "loiteringDelay")
    XCTAssertEqual(field(["loiteringDelay": .int(-1)]), "loiteringDelay")
  }

  func testRequestIdsArePrefixPlusIdAndParseBack() {
    XCTAssertEqual(GeofenceRequestId.of(42), "wisetracker.geofence.42")
    XCTAssertEqual(GeofenceRequestId.parse("wisetracker.geofence.42"), 42)
    for bad in [
      "", "wisetracker.geofence.", "wisetracker.geofence.0", "wisetracker.geofence.-1", "wisetracker.geofence.4x",
      "wisetracker.geofence.+4", "other.42", "wisetracker.geofence.1.2", " wisetracker.geofence.4",
      "wisetracker.geofence.99999999999999999999", "wisetracker.geofence.\u{0664}",
    ] {
      XCTAssertNil(GeofenceRequestId.parse(bad), bad)
    }
  }

  func testSlotCapacity() {
    XCTAssertEqual(GeofenceSlots.ios(foreignRegionCount: 0), 19)
    XCTAssertEqual(GeofenceSlots.ios(foreignRegionCount: 15), 4)
    XCTAssertEqual(GeofenceSlots.ios(foreignRegionCount: 19), 0)
    XCTAssertEqual(GeofenceSlots.ios(foreignRegionCount: 40), 0)
    XCTAssertEqual(GeofenceSlots.android(lowered: nil), 96)
    XCTAssertEqual(GeofenceSlots.android(lowered: 50), 50)
    XCTAssertEqual(GeofenceSlots.android(lowered: 500), 96)
    XCTAssertEqual(GeofenceSlots.android(lowered: -4), 0)
    XCTAssertEqual(GeofenceSlots.lowerAfterTooMany(currentRegistered: 37), 37)
    XCTAssertEqual(GeofenceSlots.lowerAfterTooMany(currentRegistered: -1), 0)
  }

  func testSelectAllDropsTooLargeRowsAndReturnsTheRestInIdOrder() {
    let rows = [sg(3, radius: 10), sg(1, radius: 900), sg(2, radius: 20)]
    XCTAssertEqual(GeofenceSelector.selectAll(rows, capacity: 10, maxRegisterableRadius: 500).map { $0.id }, [2, 3])
    XCTAssertEqual(GeofenceSelector.selectAll(rows, capacity: 10, maxRegisterableRadius: nil).map { $0.id }, [1, 2, 3])
  }

  func testSearchRadiusAndBoxDistance() {
    XCTAssertEqual(GeofenceSelector.searchRadius(proximityRadius: 1000, accuracy: 50), 1050)
    XCTAssertEqual(GeofenceSelector.searchRadius(proximityRadius: 10, accuracy: -5), 1000)
    XCTAssertEqual(GeofenceSelector.searchRadius(proximityRadius: 5000, accuracy: 100), 5100)
    XCTAssertEqual(GeofenceSelector.boxDistance(searchRadius: 1050, maxStoredRadius: 2000), 3050)
  }

  /// Property: every point within the distance of the centre lies in one of the returned ranges.
  func testGeoBoxContainsEveryPointWithinTheDistance() {
    var rnd = GeofenceTestRandom(seed: 20_261_204)
    let r = 6_371_008.8
    var checked = 0
    for n in 0..<4000 {
      let lat = n % 4 == 0 ? (85 + rnd.unit() * 5) * (rnd.bool() ? 1 : -1) : rnd.unit() * 180 - 90
      let lon = n % 4 == 1 ? (179 + rnd.unit()) * (rnd.bool() ? 1 : -1) : rnd.unit() * 360 - 180
      let distance = n % 7 == 0 ? rnd.unit() * 12_000_000 : rnd.unit() * 300_000
      let ranges = GeoBox.around(lat: lat, lon: lon, distanceM: distance)
      for _ in 0..<5 {
        let d = rnd.unit() * distance
        let bearing = rnd.unit() * 2 * Double.pi
        let la1 = lat * Double.pi / 180
        let lo1 = lon * Double.pi / 180
        let ang = d / r
        let la2 = asin(sin(la1) * cos(ang) + cos(la1) * sin(ang) * cos(bearing))
        let lo2 = lo1 + atan2(sin(bearing) * sin(ang) * cos(la1), cos(ang) - sin(la1) * sin(la2))
        let pLat = la2 * 180 / Double.pi
        var pLon = lo2 * 180 / Double.pi
        while pLon > 180 { pLon -= 360 }
        while pLon < -180 { pLon += 360 }
        if GeoMath.haversineMeters(lat, lon, pLat, pLon) <= distance {
          checked += 1
          let inside = ranges.contains {
            pLat >= $0.minLat - 1e-9 && pLat <= $0.maxLat + 1e-9 && pLon >= $0.minLon - 1e-9 && pLon <= $0.maxLon + 1e-9
          }
          XCTAssertTrue(inside, "(\(pLat),\(pLon)) outside box of (\(lat),\(lon),\(distance)): \(ranges)")
        }
      }
    }
    XCTAssertGreaterThanOrEqual(checked, 2000)
  }

  func testHaversineIsSymmetric() {
    XCTAssertEqual(GeoMath.haversineMeters(10, 20, -5, 100), GeoMath.haversineMeters(-5, 100, 10, 20), accuracy: 1e-6)
  }
}

/// Deterministic generator so the property test is reproducible.
struct GeofenceTestRandom {
  var state: UInt64
  init(seed: UInt64) { state = seed }
  mutating func next() -> UInt64 {
    state &+= 0x9E37_79B9_7F4A_7C15
    var z = state
    z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
    z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
    return z ^ (z >> 31)
  }
  mutating func unit() -> Double { Double(next() >> 11) / Double(1 << 53) }
  mutating func bool() -> Bool { next() & 1 == 1 }
}
