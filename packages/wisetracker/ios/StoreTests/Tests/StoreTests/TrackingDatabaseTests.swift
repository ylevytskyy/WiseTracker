import Foundation
import XCTest

final class TrackingDatabaseTests: XCTestCase {
  private var dir: URL!

  override func setUpWithError() throws {
    dir = FileManager.default.temporaryDirectory.appendingPathComponent("wt-db-\(UUID().uuidString)", isDirectory: true)
  }

  override func tearDownWithError() throws {
    try? FileManager.default.removeItem(at: dir)
  }

  func testTwoSeparateDatabasesWalModeSchemaAndOdometerPersistence() throws {
    let tracking = try TrackingDatabase(directory: dir)
    let logs = try LogsDatabase(directory: dir)

    XCTAssertNotEqual(tracking.dbURL.path, logs.dbURL.path)
    XCTAssertEqual(tracking.pragmaString("journal_mode").lowercased(), "wal")
    XCTAssertEqual(tracking.pragmaInt("busy_timeout"), 5000)
    XCTAssertEqual(logs.pragmaString("journal_mode").lowercased(), "wal")

    let tables = tracking.tableNames()
    XCTAssertTrue(tables.contains("location"))
    XCTAssertTrue(tables.contains("geofence"))
    XCTAssertTrue(tables.contains("monitored_geofence"))
    XCTAssertTrue(tables.contains("odometer_state"))

    try tracking.saveOdometerState(stateJson: "{\"distance\":123.4}", updatedAtMs: 1_700_000_000_000)
    let logId = try logs.append(createdAtMs: 1_700_000_000_000, level: 2, tag: "Test", message: "hello")
    XCTAssertGreaterThan(logId, 0)

    tracking.close()
    logs.close()

    // Reopen and verify persistence
    let tracking2 = try TrackingDatabase(directory: dir)
    let logs2 = try LogsDatabase(directory: dir)
    XCTAssertEqual(
      try tracking2.loadOdometerState(),
      OdometerSnapshot(stateJson: "{\"distance\":123.4}", updatedAtMs: 1_700_000_000_000))
    let entries = try logs2.query(limit: 10)
    XCTAssertEqual(entries.count, 1)
    XCTAssertEqual(entries.first?.message, "hello")

    // Prune logs older than 3 days
    try logs2.prune(nowMs: 1_700_000_000_000 + 4 * LogsDatabase.msPerDay, maxDays: 3)
    XCTAssertTrue(try logs2.query(limit: 10).isEmpty)
  }

  func testDualJsonPersistModeAndPruningByInsertedAtAndMaxRecords() throws {
    let db = try TrackingDatabase(directory: dir)
    let now: Int64 = 1_700_000_000_000

    // persistMode = Geofence skips tracking, persists geofence
    let geoOnly = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["persistence": .object(["persistMode": .string("Geofence"), "maxDaysToPersist": .int(2)])],
      reset: true,
      platform: .ios
    ).current

    let skipped = try db.insertLocation(
      LocationRecordInput(
        uuid: "u-skip", source: .tracking, occurredAtMs: now, insertedAtMs: now,
        recordJson: "{\"uuid\":\"u-skip\"}", payloadJson: "{\"p\":1}"),
      enabled: true, config: geoOnly, nowMs: now)
    XCTAssertEqual(skipped, .skipped)

    let insertedGeo = try db.insertLocation(
      LocationRecordInput(
        uuid: "u-geo", source: .geofence, event: "geofence", occurredAtMs: now, insertedAtMs: now,
        recordJson: "{\"uuid\":\"u-geo\"}", payloadJson: "{\"g\":1}"),
      enabled: true, config: geoOnly, nowMs: now)
    if case .inserted(_, let uuid) = insertedGeo {
      XCTAssertEqual(uuid, "u-geo")
    } else {
      XCTFail("expected geofence insert")
    }

    // maxRecordsToPersist = 0 disables all persistence, even manualInsert
    let zeroCap = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["persistence": .object(["maxRecordsToPersist": .int(0)])],
      reset: true,
      platform: .ios
    ).current
    XCTAssertEqual(
      try db.insertLocation(
        LocationRecordInput(
          uuid: "u-zero", source: .manualInsert, occurredAtMs: now, insertedAtMs: now,
          recordJson: "{}", payloadJson: "{}"),
        enabled: true, config: zeroCap, nowMs: now),
      .skipped)

    // maxRecordsToPersist = 2 evicts oldest by id ASC
    try db.destroyLocations()
    let cap2 = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["persistence": .object(["maxRecordsToPersist": .int(2), "maxDaysToPersist": .int(5)])],
      reset: true,
      platform: .ios
    ).current

    for i in 1...4 {
      _ = try db.insertLocation(
        LocationRecordInput(
          uuid: "u-\(i)",
          source: .tracking,
          // Old occurred_at must NOT cause premature age eviction; inserted_at is recent
          occurredAtMs: now - 30 * TrackingDatabase.msPerDay,
          insertedAtMs: now + Int64(i * 1000),
          recordJson: "{\"seq\":\(i)}",
          payloadJson: "{\"upload\":\(i)}"
        ),
        enabled: true, config: cap2, nowMs: now + Int64(i * 1000))
    }

    let remaining = try db.getLocations(order: .asc)
    XCTAssertEqual(remaining.map(\.uuid), ["u-3", "u-4"])
    XCTAssertEqual(remaining.first?.recordJson, "{\"seq\":3}")
    XCTAssertEqual(remaining.first?.payloadJson, "{\"upload\":3}")

    // maxDaysToPersist prunes by inserted_at
    try db.prune(nowMs: now + 6 * TrackingDatabase.msPerDay, maxDaysToPersist: 5, maxRecordsToPersist: -1)
    XCTAssertEqual(try db.getCount(), 0)
  }

  func testDestroyLocationsCountsEveryRowIncludingClaimedAndRenderFailedAndLeavesAnEmptyQueue() throws {
    let db = try TrackingDatabase(directory: dir)
    let cfg = ConfigNormalizer.defaults(platform: .ios)
    let now: Int64 = 1_700_000_000_000
    XCTAssertEqual(try db.destroyLocations(), 0)

    for i in 1...3 {
      _ = try db.insertLocation(
        LocationRecordInput(
          uuid: "q-\(i)", source: .tracking, occurredAtMs: now, insertedAtMs: now + Int64(i),
          recordJson: "{\"uuid\":\"q-\(i)\"}", payloadJson: "{\"seq\":\(i)}"),
        enabled: true, config: cfg, nowMs: now + Int64(i))
    }
    _ = try db.insertLocation(
      LocationRecordInput(
        uuid: "q-bad", source: .tracking, occurredAtMs: now, insertedAtMs: now + 4,
        recordJson: "{\"uuid\":\"q-bad\"}", payloadJson: nil, renderError: "Unknown tag"),
      enabled: true, config: cfg, nowMs: now + 4)
    // One row is claimed by an in-flight upload: it is deleted too.
    let claim = try db.claim(limit: 1, order: .asc, sessionId: "session-A", nowMs: now + 10)
    XCTAssertEqual(claim.records.map(\.uuid), ["q-1"])

    XCTAssertEqual(try db.destroyLocations(), 4)
    XCTAssertEqual(try db.getCount(), 0)
    XCTAssertTrue(try db.reloadClaim(claimId: claim.claimId, order: .asc, sessionId: "session-A").records.isEmpty)
    XCTAssertEqual(try db.destroyClaim(claimId: claim.claimId), 0)
    XCTAssertEqual(try db.destroyLocations(), 0)
  }

  func testClaimDestroyUnlockRenderErrorExclusionAndCrashRecovery() throws {
    let db = try TrackingDatabase(directory: dir)
    let cfg = ConfigNormalizer.defaults(platform: .ios)
    let now: Int64 = 1_700_000_000_000

    for i in 1...3 {
      _ = try db.insertLocation(
        LocationRecordInput(
          uuid: "valid-\(i)", source: .tracking, occurredAtMs: now, insertedAtMs: now + Int64(i),
          recordJson: "{\"uuid\":\"valid-\(i)\"}", payloadJson: "{\"seq\":\(i)}"),
        enabled: true, config: cfg, nowMs: now + Int64(i))
    }
    // Render-failed record: payload_json is nil, render_error is non-nil
    _ = try db.insertLocation(
      LocationRecordInput(
        uuid: "bad-template", source: .tracking, occurredAtMs: now, insertedAtMs: now + 4,
        recordJson: "{\"uuid\":\"bad-template\"}", payloadJson: nil, renderError: "Unknown tag"),
      enabled: true, config: cfg, nowMs: now + 4)

    XCTAssertEqual(try db.getCount(), 4)

    // Claim 2 records in ASC order
    let claim1 = try db.claim(limit: 2, order: .asc, sessionId: "session-A", nowMs: now + 10)
    XCTAssertEqual(claim1.records.map(\.uuid), ["valid-1", "valid-2"])

    // Second claim gets only the remaining render-valid unlocked record; bad-template is excluded
    let claim2 = try db.claim(limit: 5, order: .asc, sessionId: "session-A", nowMs: now + 11)
    XCTAssertEqual(claim2.records.map(\.uuid), ["valid-3"])

    // Confirm claim1 -> deletes only valid-1 and valid-2
    let deleted = try db.destroyClaim(claimId: claim1.claimId)
    XCTAssertEqual(deleted, 2)
    XCTAssertEqual(try db.getCount(), 2) // valid-3 + bad-template

    // Unlock claim2 on failure -> valid-3 becomes claimable again
    let unlocked = try db.unlockClaim(claimId: claim2.claimId)
    XCTAssertEqual(unlocked, 1)

    // Re-claim valid-3 in session-A, then simulate process crash (close & reopen with session-B)
    let crashedClaim = try db.claim(limit: 1, order: .desc, sessionId: "session-A", nowMs: now + 20)
    XCTAssertEqual(crashedClaim.records.map(\.uuid), ["valid-3"])
    db.close()

    let reopened = try TrackingDatabase(directory: dir)
    // Before recovery, valid-3 is locked
    let emptyClaim = try reopened.claim(limit: 5, order: .asc, sessionId: "session-B", nowMs: now + 30)
    XCTAssertTrue(emptyClaim.records.isEmpty)

    // Startup recovery unlocks stale session-A locks
    let recoveredCount = try reopened.recoverStaleClaims(currentSessionId: "session-B")
    XCTAssertEqual(recoveredCount, 1)

    let afterRecovery = try reopened.claim(limit: 5, order: .asc, sessionId: "session-B", nowMs: now + 31)
    XCTAssertEqual(afterRecovery.records.map(\.uuid), ["valid-3"])
    // Recovery for same session must NOT unlock current session's active claim
    XCTAssertEqual(try reopened.recoverStaleClaims(currentSessionId: "session-B"), 0)

    // Unlimited claim (limit: nil) and zero claim (limit: 0)
    _ = try reopened.unlockClaim(claimId: afterRecovery.claimId)
    let zeroClaim = try reopened.claim(limit: 0, order: .asc, sessionId: "session-B", nowMs: now + 32)
    XCTAssertTrue(zeroClaim.records.isEmpty)
    let unlimitedClaim = try reopened.claim(limit: nil, order: .asc, sessionId: "session-B", nowMs: now + 33)
    XCTAssertEqual(unlimitedClaim.records.map(\.uuid), ["valid-3"])

    // maxDaysToPersist == 0 skips insert and purges existing records; huge maxDays does not overflow
    let zeroDays = ConfigNormalizer.commit(
      current: cfg, incoming: ["persistence": .object(["maxDaysToPersist": .int(0)])], reset: false, platform: .ios
    ).current
    XCTAssertEqual(
      try reopened.insertLocation(
        LocationRecordInput(
          uuid: "u-zero-days", source: .tracking, occurredAtMs: now, insertedAtMs: now + 40,
          recordJson: "{}", payloadJson: "{}"),
        enabled: true, config: zeroDays, nowMs: now + 40),
      .skipped)
    XCTAssertEqual(try reopened.getCount(), 0)

    try reopened.prune(nowMs: now + 50, maxDaysToPersist: Int.max, maxRecordsToPersist: -1)
  }
}
