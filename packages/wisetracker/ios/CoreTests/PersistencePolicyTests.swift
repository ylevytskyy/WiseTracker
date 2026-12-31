import XCTest

@testable import WiseTrackerCore

final class PersistencePolicyTests: XCTestCase {
  func testSampleAndMaxRecordsZeroNeverPersist() {
    let defaultCfg = ConfigNormalizer.defaults(platform: .ios)
    XCTAssertFalse(
      PersistencePolicy.shouldPersist(
        source: .tracking, sample: true, enabled: true, config: defaultCfg))

    let zeroCap = ConfigNormalizer.commit(
      current: defaultCfg,
      incoming: ["persistence": .object(["maxRecordsToPersist": .int(0)])],
      reset: false,
      platform: .ios
    ).current

    XCTAssertFalse(PersistencePolicy.shouldPersist(source: .tracking, enabled: true, config: zeroCap))
    XCTAssertFalse(
      PersistencePolicy.shouldPersist(
        source: .currentPosition, requestedPersist: true, enabled: true, config: zeroCap))
    XCTAssertFalse(
      PersistencePolicy.shouldPersist(source: .manualInsert, enabled: true, config: zeroCap))
  }

  func testPersistModeGatesEachSourceCorrectly() {
    let base = ConfigNormalizer.defaults(platform: .ios)

    let locationOnly = ConfigNormalizer.commit(
      current: base, incoming: ["persistMode": .string("Location")], reset: false, platform: .ios
    ).current
    XCTAssertTrue(PersistencePolicy.shouldPersist(source: .tracking, enabled: true, config: locationOnly))
    XCTAssertTrue(PersistencePolicy.shouldPersist(source: .motionchange, enabled: true, config: locationOnly))
    XCTAssertFalse(PersistencePolicy.shouldPersist(source: .geofence, enabled: true, config: locationOnly))

    let geofenceOnly = ConfigNormalizer.commit(
      current: base, incoming: ["persistMode": .string("Geofence")], reset: false, platform: .ios
    ).current
    XCTAssertFalse(PersistencePolicy.shouldPersist(source: .tracking, enabled: true, config: geofenceOnly))
    XCTAssertTrue(PersistencePolicy.shouldPersist(source: .geofence, enabled: true, config: geofenceOnly))
    XCTAssertTrue(
      PersistencePolicy.shouldPersist(
        source: .currentPosition, requestedPersist: true, enabled: false, config: geofenceOnly))
    XCTAssertTrue(PersistencePolicy.shouldPersist(source: .manualInsert, enabled: false, config: geofenceOnly))

    let noneMode = ConfigNormalizer.commit(
      current: base, incoming: ["persistMode": .string("None")], reset: false, platform: .ios
    ).current
    XCTAssertFalse(PersistencePolicy.shouldPersist(source: .tracking, enabled: true, config: noneMode))
    XCTAssertFalse(PersistencePolicy.shouldPersist(source: .geofence, enabled: true, config: noneMode))
    XCTAssertTrue(PersistencePolicy.shouldPersist(source: .manualInsert, enabled: false, config: noneMode))
  }
}
