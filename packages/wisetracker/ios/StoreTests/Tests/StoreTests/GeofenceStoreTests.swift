import Foundation
import SQLite3
import XCTest

/// A second connection to the same file, for seeding rows and reading columns the DAO does not expose.
private final class RawDB {
  private var handle: OpaquePointer?

  init(_ url: URL) throws {
    guard sqlite3_open_v2(url.path, &handle, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("raw open failed")
    }
    sqlite3_busy_timeout(handle, 5000)
  }

  deinit { sqlite3_close(handle) }

  func exec(_ sql: String) throws {
    guard sqlite3_exec(handle, sql, nil, nil, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage(String(cString: sqlite3_errmsg(handle)))
    }
  }

  func int(_ sql: String) throws -> Int64 {
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(handle, sql, -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage(String(cString: sqlite3_errmsg(handle)))
    }
    defer { sqlite3_finalize(stmt) }
    guard sqlite3_step(stmt) == SQLITE_ROW else { throw TrackingDatabaseError.storage("no row") }
    return sqlite3_column_int64(stmt, 0)
  }

  func columns(of table: String) throws -> [String] {
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(handle, "PRAGMA table_info(\(table))", -1, &stmt, nil) == SQLITE_OK else { return [] }
    defer { sqlite3_finalize(stmt) }
    var names: [String] = []
    while sqlite3_step(stmt) == SQLITE_ROW { names.append(String(cString: sqlite3_column_text(stmt, 1))) }
    return names
  }
}

private final class StatementLog: @unchecked Sendable {
  private let lock = NSLock()
  private var _items: [String] = []
  var items: [String] { lock.withLock { _items } }
  func add(_ s: String) { lock.withLock { _items.append(s) } }
}

private func definition(
  _ identifier: String, lat: Double = 10, lon: Double = 20, radius: Double = 100, extras: [String: RuntimePayload]? = nil
) -> GeofenceDefinition {
  GeofenceDefinition(
    identifier: identifier, latitude: lat, longitude: lon, radius: radius, notifyOnEntry: true, notifyOnExit: false,
    notifyOnDwell: true, loiteringDelayMs: 5000, extras: extras)
}

private func input(_ identifier: String, lat: Double = 10, radius: Double = 100) -> [String: RuntimePayload] {
  ["identifier": .string(identifier), "latitude": .double(lat), "longitude": .double(20), "radius": .double(radius)]
}

final class GeofenceStoreTests: XCTestCase {
  private var dir: URL!
  private var db: TrackingDatabase!
  private var raw: RawDB!

  override func setUpWithError() throws {
    dir = FileManager.default.temporaryDirectory.appendingPathComponent("wt-geo-\(UUID().uuidString)", isDirectory: true)
    db = try TrackingDatabase(directory: dir)
    raw = try RawDB(db.dbURL)
  }

  override func tearDownWithError() throws {
    raw = nil
    db.close()
    try? FileManager.default.removeItem(at: dir)
  }

  private func service() -> GeofenceService { GeofenceService(store: db, changed: { _ in }) }

  // MARK: single-statement reset

  func testResetStatesOverSevenThousandRowsIsOneTransactionAndKeepsStateUpdatedAtAndHits() throws {
    try raw.exec("BEGIN")
    for i in 0..<7000 {
      try raw.exec(
        """
        INSERT INTO geofence(identifier, latitude, longitude, radius, entry_state, hits, state_updated_at)
        VALUES('g\(i)', 1, 2, 50, \(i % 2 == 0 ? 1 : 2), 3, \(1_700_000_000 + i))
        """)
    }
    try raw.exec("UPDATE geofence SET pending_exit_at = 5, pending_exit_json = '{}', dwell_due_at = 9, initial_check_pending = 0")
    for i in 0..<5 {
      try raw.exec("INSERT INTO geofence_path(latitude, longitude, accuracy, recorded_at, monotonic_ms) VALUES(1, 2, 3, \(i), \(i))")
    }
    try raw.exec("COMMIT")
    let sumBefore = try raw.int("SELECT SUM(state_updated_at) FROM geofence")
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM geofence WHERE entry_state != 0"), 7000)

    let log = StatementLog()
    db.traceStatements { log.add($0) }
    try db.resetStates()
    db.traceStatements(nil)

    XCTAssertEqual(
      log.items,
      [
        "BEGIN IMMEDIATE",
        "UPDATE geofence SET entry_state = 0, pending_exit_at = NULL, pending_exit_json = NULL, dwell_due_at = NULL, initial_check_pending = 1",
        "DELETE FROM geofence_path",
        "COMMIT",
      ])
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM geofence WHERE entry_state != 0"), 0)
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM geofence"), 7000)
    XCTAssertEqual(
      try raw.int(
        "SELECT COUNT(*) FROM geofence WHERE pending_exit_at IS NOT NULL OR pending_exit_json IS NOT NULL OR dwell_due_at IS NOT NULL OR initial_check_pending != 1"),
      0)
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM geofence_path"), 0)
    XCTAssertEqual(try raw.int("SELECT SUM(state_updated_at) FROM geofence"), sumBefore)
    XCTAssertEqual(try raw.int("SELECT SUM(hits) FROM geofence"), 21000)
  }

  // MARK: batch atomicity

  func testABatchWithABadEntryThroughTheServiceStoresNothing() async throws {
    var bad = input("c")
    bad["radius"] = .double(-1)
    do {
      try await service().addAll([input("a"), input("b"), bad])
      XCTFail("expected a throw")
    } catch let e as GeofenceError {
      XCTAssertEqual(e.code, .invalidArgument)
      XCTAssertTrue(e.message.hasPrefix("geofences[2].radius"), e.message)
    }
    XCTAssertEqual(try db.count(), 0)
  }

  func testAStorageFailureMidBatchRollsBackEveryRowAndKeepsTheOldOne() throws {
    try db.replace([definition("a", lat: 1)])
    let oldId = try XCTUnwrap(try db.get("a")).id
    // Radius 0 breaks the table's CHECK, which the validator would have caught earlier.
    XCTAssertThrowsError(try db.replace([definition("a", lat: 2), definition("b"), definition("c", radius: 0)]))
    XCTAssertEqual(try db.all().map { $0.definition.identifier }, ["a"])
    let kept = try XCTUnwrap(try db.get("a"))
    XCTAssertEqual(kept.id, oldId)
    XCTAssertEqual(kept.definition.latitude, 1)
  }

  func testTheBatchRunsInsideOneTransaction() throws {
    let log = StatementLog()
    db.traceStatements { log.add($0) }
    try db.replace([definition("a"), definition("b")])
    db.traceStatements(nil)
    XCTAssertEqual(log.items.first, "BEGIN IMMEDIATE")
    XCTAssertEqual(log.items.last, "COMMIT")
    XCTAssertEqual(log.items.filter { $0.hasPrefix("BEGIN") }.count, 1)
  }

  // MARK: remove

  func testRemoveManyWithAnEmptyListThroughTheServiceDeletesNothing() async throws {
    try db.replace([definition("a"), definition("b")])
    try await service().removeMany([])
    XCTAssertEqual(try db.count(), 2)
  }

  func testRemoveCountsDeletedRowsAndRemoveAllReturnsTheCount() throws {
    try db.replace([definition("a"), definition("b"), definition("c")])
    XCTAssertEqual(try db.remove(["a", "zz", "c"]), 2)
    XCTAssertEqual(try db.all().map { $0.definition.identifier }, ["b"])
    XCTAssertEqual(try db.removeAll(), 1)
    XCTAssertEqual(try db.removeAll(), 0)
  }

  func testIdentifiersAreBoundNotInterpolated() throws {
    let nasty = "a'); DROP TABLE geofence;--"
    try db.replace([definition(nasty)])
    XCTAssertTrue(try db.exists(nasty))
    XCTAssertEqual(try db.remove([nasty]), 1)
    XCTAssertTrue(db.tableNames().contains("geofence"))
  }

  // MARK: replace, reads

  func testReplaceOfAnExistingIdentifierGivesANewIdAndResetsCountersAndState() throws {
    try db.replace([definition("a")])
    let first = try XCTUnwrap(try db.get("a"))
    try raw.exec("UPDATE geofence SET entry_state = 1, hits = 4, state_updated_at = 99")
    try db.replace([definition("a", lat: 33)])
    let second = try XCTUnwrap(try db.get("a"))
    XCTAssertGreaterThan(second.id, first.id)
    XCTAssertEqual(second.entryState, 0)
    XCTAssertEqual(second.hits, 0)
    XCTAssertNil(second.stateUpdatedAt)
    XCTAssertEqual(second.definition.latitude, 33)
    XCTAssertEqual(try db.count(), 1)
  }

  func testStoredFieldsReadBackAndAllIsOrderedById() throws {
    try db.replace([definition("b", radius: 300), definition("a", radius: 700)])
    let rows = try db.all()
    XCTAssertEqual(rows.map { $0.definition.identifier }, ["b", "a"])
    XCTAssertEqual(rows[0].definition, definition("b", radius: 300))
    XCTAssertEqual(try db.maxRadius(), 700)
    XCTAssertEqual(try db.count(), 2)
    XCTAssertFalse(try db.exists("nope"))
    XCTAssertNil(try db.get("nope"))
  }

  func testMaxRadiusIsZeroWhenEmpty() throws {
    XCTAssertEqual(try db.maxRadius(), 0)
  }

  // MARK: extras

  func testExtrasRoundTripKeepsBooleansAndNumbersApart() throws {
    let extras: [String: RuntimePayload] = [
      "yes": .bool(true), "no": .bool(false), "one": .int(1), "zero": .int(0), "half": .double(1.5),
      "text": .string("a\"b\\c\n"), "nothing": .null,
      "nested": .object(["list": .array([.bool(true), .int(1), .string("x"), .null, .object(["k": .bool(false)])])]),
    ]
    try db.replace([definition("a", extras: extras), definition("b")])
    XCTAssertEqual(try XCTUnwrap(try db.get("a")).definition.extras, extras)
    XCTAssertNil(try XCTUnwrap(try db.get("b")).definition.extras)
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM geofence WHERE vertices_json IS NULL"), 2)
  }

  // MARK: box query

  func testCandidatesAcrossTheAntimeridianReturnRowsOnBothSidesAndTheNonZeroStateRows() throws {
    try db.replace([
      definition("east", lat: 0, lon: 179.95), definition("west", lat: 0, lon: -179.95),
      definition("far", lat: 0, lon: 100), definition("inside-far", lat: 40, lon: 10),
      definition("north", lat: 5, lon: 179.95),
    ])
    try raw.exec("UPDATE geofence SET entry_state = 1 WHERE identifier = 'inside-far'")
    let boxes = GeoBox.around(lat: 0, lon: 179.9, distanceM: 20_000)
    XCTAssertEqual(boxes.count, 2)
    let ids = Set(try db.candidates(boxes).map { $0.definition.identifier })
    XCTAssertEqual(ids, ["east", "west", "inside-far"])
  }

  func testCandidatesWithNoBoxesStillReturnsNonZeroStateRows() throws {
    try db.replace([definition("a"), definition("b")])
    try raw.exec("UPDATE geofence SET entry_state = 2 WHERE identifier = 'b'")
    XCTAssertEqual(try db.candidates([]).map { $0.definition.identifier }, ["b"])
  }

  // MARK: schema

  func testAnOldMonitoredGeofenceTableGainsTheIdentifierColumnAndKeepsItsRows() throws {
    let old = FileManager.default.temporaryDirectory.appendingPathComponent("wt-old-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: old) }
    try FileManager.default.createDirectory(at: old, withIntermediateDirectories: true)
    let oldRaw = try RawDB(old.appendingPathComponent("tracking.db"))
    try oldRaw.exec(
      """
      CREATE TABLE monitored_geofence (
        geofence_id  INTEGER PRIMARY KEY,
        request_id   TEXT NOT NULL UNIQUE,
        boot_id      TEXT NOT NULL,
        state        TEXT NOT NULL CHECK (state IN ('adding', 'active', 'removing')),
        updated_at   INTEGER NOT NULL
      )
      """)
    try oldRaw.exec("INSERT INTO monitored_geofence VALUES(5, 'wisetracker.geofence.5', 'ios', 'active', 1)")
    XCTAssertFalse(try oldRaw.columns(of: "monitored_geofence").contains("identifier"))

    let migrated = try TrackingDatabase(directory: old)
    XCTAssertTrue(try oldRaw.columns(of: "monitored_geofence").contains("identifier"))
    XCTAssertEqual(
      try migrated.load(),
      [MonitoredGeofence(geofenceId: 5, requestId: "wisetracker.geofence.5", identifier: "", epoch: "ios", state: .active)])
    migrated.close()
    let again = try TrackingDatabase(directory: old)
    XCTAssertEqual(try again.load().count, 1)
    again.close()
  }

  func testAFreshDatabaseHasTheIdentifierColumn() throws {
    XCTAssertTrue(try raw.columns(of: "monitored_geofence").contains("identifier"))
  }

  // MARK: registry

  func testRegistryRoundTripsRowsAndStateChanges() throws {
    let rows = [
      MonitoredGeofence(geofenceId: 2, requestId: "wisetracker.geofence.2", identifier: "two", epoch: "ios", state: .adding),
      MonitoredGeofence(geofenceId: 1, requestId: "wisetracker.geofence.1", identifier: "one", epoch: "ios", state: .adding),
    ]
    XCTAssertEqual(try db.load(), [])
    try db.saveAdding(rows)
    XCTAssertEqual(try db.load().map { $0.geofenceId }, [1, 2])
    XCTAssertEqual(try db.load().map { $0.state }, [.adding, .adding])
    XCTAssertEqual(try db.load().map { $0.identifier }, ["one", "two"])
    XCTAssertEqual(try db.load().map { $0.epoch }, ["ios", "ios"])

    try db.markActive([1])
    XCTAssertEqual(try db.load().map { $0.state }, [.active, .adding])
    try db.markRemoving([1, 2])
    XCTAssertEqual(try db.load().map { $0.state }, [.removing, .removing])
    try db.delete([1])
    XCTAssertEqual(try db.load().map { $0.geofenceId }, [2])

    // Saving the same id again replaces the row and sets it back to adding with the new epoch.
    try db.saveAdding([
      MonitoredGeofence(geofenceId: 2, requestId: "wisetracker.geofence.2", identifier: "two", epoch: "e2", state: .adding)
    ])
    let after = try db.load()
    XCTAssertEqual(after.count, 1)
    XCTAssertEqual(after[0].state, .adding)
    XCTAssertEqual(after[0].epoch, "e2")
  }

  func testRegistryCallsWithEmptyListsDoNothing() throws {
    try db.saveAdding([])
    try db.markActive([])
    try db.markRemoving([])
    try db.delete([])
    XCTAssertEqual(try db.load(), [])
  }

  // MARK: slice 10.2b transitions

  private let nowMs: Int64 = 1_700_000_000_000
  private let pendingFix = TFix(lat: 10.5, lon: 20.25, accuracy: 30, timeMs: 1_699_999_990_000)

  private func record(_ uuid: String, at: Int64 = 1_700_000_000_000) -> LocationRecordInput {
    LocationRecordInput(
      uuid: uuid, source: .geofence, event: "geofence", occurredAtMs: at, insertedAtMs: at,
      recordJson: "{\"uuid\":\"\(uuid)\"}", payloadJson: "{\"w\":1}")
  }

  private func commit(
    _ id: Int64, state: Int = 1, updatedAt: Int64? = nil, pendingAt: Int64? = nil, pendingJson: String? = nil,
    dwellDue: Int64? = nil, hits: Int = 0, clear: Bool = false, records: [LocationRecordInput] = []
  ) -> GeofenceTransitionCommit {
    GeofenceTransitionCommit(
      id: id, entryState: state, stateUpdatedAtSec: updatedAt, pendingExitAtMs: pendingAt, pendingExitJson: pendingJson,
      dwellDueAtMs: dwellDue, hitsDelta: hits, clearInitialCheck: clear, records: records)
  }

  private func config(_ persistence: [String: RuntimePayload] = [:], persistMode: String? = nil) -> NormalizedConfig {
    var incoming: [String: RuntimePayload] = persistence.isEmpty ? [:] : ["persistence": .object(persistence)]
    if let persistMode { incoming["persistMode"] = .string(persistMode) }
    return ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios), incoming: incoming, reset: false, platform: .ios
    ).current
  }

  private func seed(_ identifier: String = "a") throws -> Int64 {
    try db.replace([definition(identifier)])
    return try XCTUnwrap(try db.get(identifier)).id
  }

  private let newGeofenceColumns = ["pending_exit_at", "pending_exit_json", "dwell_due_at", "initial_check_pending"]

  func testAFreshDatabaseHasTheTransitionColumnsAndThePathTable() throws {
    let cols = try raw.columns(of: "geofence")
    for c in newGeofenceColumns { XCTAssertTrue(cols.contains(c), c) }
    XCTAssertEqual(
      try raw.columns(of: "geofence_path"), ["id", "latitude", "longitude", "accuracy", "recorded_at", "monotonic_ms"])
  }

  func testAnOldGeofenceTableGainsTheFourColumnsAndKeepsItsRowsWithTheInitialCheckPending() throws {
    let old = FileManager.default.temporaryDirectory.appendingPathComponent("wt-old2-\(UUID().uuidString)", isDirectory: true)
    defer { try? FileManager.default.removeItem(at: old) }
    try FileManager.default.createDirectory(at: old, withIntermediateDirectories: true)
    let oldRaw = try RawDB(old.appendingPathComponent("tracking.db"))
    try oldRaw.exec(
      """
      CREATE TABLE geofence (
        id                INTEGER PRIMARY KEY AUTOINCREMENT,
        identifier        TEXT NOT NULL UNIQUE,
        latitude          REAL NOT NULL CHECK (latitude BETWEEN -90 AND 90),
        longitude         REAL NOT NULL CHECK (longitude BETWEEN -180 AND 180),
        radius            REAL NOT NULL CHECK (radius > 0),
        notify_on_entry   INTEGER NOT NULL DEFAULT 0,
        notify_on_exit    INTEGER NOT NULL DEFAULT 0,
        notify_on_dwell   INTEGER NOT NULL DEFAULT 0,
        loitering_delay   INTEGER NOT NULL DEFAULT 0,
        extras_json       TEXT,
        vertices_json     TEXT,
        entry_state       INTEGER NOT NULL DEFAULT 0,
        hits              INTEGER NOT NULL DEFAULT 0,
        state_updated_at  INTEGER
      )
      """)
    try oldRaw.exec("INSERT INTO geofence(identifier, latitude, longitude, radius, entry_state, hits) VALUES('old', 1, 2, 50, 1, 3)")
    for c in newGeofenceColumns { XCTAssertFalse(try oldRaw.columns(of: "geofence").contains(c)) }

    let migrated = try TrackingDatabase(directory: old)
    for c in newGeofenceColumns { XCTAssertTrue(try oldRaw.columns(of: "geofence").contains(c), c) }
    XCTAssertEqual(try oldRaw.int("SELECT initial_check_pending FROM geofence"), 1)
    XCTAssertEqual(try oldRaw.int("SELECT hits FROM geofence"), 3)
    let row = try XCTUnwrap(try migrated.transitionRows([1]).first)
    XCTAssertEqual(row.stored.entryState, 1)
    XCTAssertTrue(row.initialCheckPending)
    XCTAssertNil(row.pendingExitAtMs)
    migrated.close()
    let again = try TrackingDatabase(directory: old)  // the guarded ALTERs run only once
    XCTAssertEqual(try again.all().count, 1)
    again.close()
  }

  func testACommitWritesStatePendingDwellHitsAndRecordsInOneTransaction() throws {
    let id = try seed()
    let log = StatementLog()
    db.traceStatements { log.add($0) }
    let result = try db.commitTransition(
      commit(
        id, state: 2, updatedAt: 1_700_000_000, pendingAt: 5, pendingJson: GeofencePendingJson.write(pendingFix), dwellDue: 9,
        hits: 2, clear: true, records: [record("r1"), record("r2")]),
      config: config(), enabled: true, nowMs: nowMs)
    db.traceStatements(nil)

    XCTAssertEqual(result, GeofenceCommitResult(committed: true, inserted: 2))
    XCTAssertEqual(log.items.first, "BEGIN IMMEDIATE")
    XCTAssertEqual(log.items.last, "COMMIT")
    XCTAssertEqual(log.items.filter { $0.hasPrefix("BEGIN") }.count, 1)
    let row = try XCTUnwrap(try db.transitionRows([id]).first)
    XCTAssertEqual(row.stored.entryState, 2)
    XCTAssertEqual(row.stored.hits, 2)
    XCTAssertEqual(row.stored.stateUpdatedAt, 1_700_000_000)
    XCTAssertEqual(row.pendingExitAtMs, 5)
    XCTAssertEqual(row.pendingExitFix, pendingFix)
    XCTAssertEqual(row.dwellDueAtMs, 9)
    XCTAssertFalse(row.initialCheckPending)
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM location WHERE bucket = 'geofence'"), 2)
  }

  func testACommitWithoutAStateTimeKeepsTheOldOneAndLeavesTheInitialFlagAlone() throws {
    let id = try seed()
    _ = try db.commitTransition(commit(id, updatedAt: 111), config: config(), enabled: true, nowMs: nowMs)
    _ = try db.commitTransition(commit(id, state: 2, updatedAt: nil, hits: 1), config: config(), enabled: true, nowMs: nowMs)
    let row = try XCTUnwrap(try db.transitionRows([id]).first)
    XCTAssertEqual(row.stored.stateUpdatedAt, 111)
    XCTAssertEqual(row.stored.hits, 1)
    XCTAssertTrue(row.initialCheckPending)
    XCTAssertNil(row.pendingExitAtMs)
    XCTAssertNil(row.dwellDueAtMs)
  }

  func testARecordFailureRollsTheStateChangeBack() throws {
    let id = try seed()
    XCTAssertThrowsError(
      try db.commitTransition(
        commit(id, state: 1, updatedAt: 5, hits: 2, clear: true, records: [record("dup"), record("dup")]), config: config(),
        enabled: true, nowMs: nowMs))
    let row = try XCTUnwrap(try db.transitionRows([id]).first)
    XCTAssertEqual(row.stored.entryState, 0)
    XCTAssertEqual(row.stored.hits, 0)
    XCTAssertNil(row.stored.stateUpdatedAt)
    XCTAssertTrue(row.initialCheckPending)
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM location"), 0)
  }

  func testAMissingGeofenceRollsBackAndInsertsNoRecord() throws {
    let id = try seed()
    let result = try db.commitTransition(
      commit(id + 100, hits: 1, records: [record("r")]), config: config(), enabled: true, nowMs: nowMs)
    XCTAssertEqual(result, GeofenceCommitResult(committed: false, inserted: 0))
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM location"), 0)
    XCTAssertEqual(try XCTUnwrap(try db.transitionRows([id]).first).stored.hits, 0)
  }

  func testMaxRecordsToPersistStillPrunesAfterEachCommittedRecord() throws {
    let id = try seed()
    _ = try db.commitTransition(
      commit(id, hits: 2, records: [record("old"), record("new")]), config: config(["maxRecordsToPersist": .int(1)]),
      enabled: true, nowMs: nowMs)
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM location"), 1)
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM location WHERE uuid = 'new'"), 1)
  }

  func testPersistenceRulesStillSkipRecordsWhileTheStateIsCommitted() throws {
    let id = try seed()
    let r1 = try db.commitTransition(
      commit(id, hits: 1, records: [record("a")]), config: config(persistMode: "Location"), enabled: true, nowMs: nowMs)
    XCTAssertEqual(r1, GeofenceCommitResult(committed: true, inserted: 0))
    let r2 = try db.commitTransition(
      commit(id, hits: 1, records: [record("b")]), config: config(["maxDaysToPersist": .int(0)]), enabled: true, nowMs: nowMs)
    XCTAssertEqual(r2, GeofenceCommitResult(committed: true, inserted: 0))
    XCTAssertEqual(try raw.int("SELECT COUNT(*) FROM location"), 0)
    XCTAssertEqual(try XCTUnwrap(try db.transitionRows([id]).first).stored.hits, 2)
  }

  func testAppendPathKeepsTheNewestFiveHundredPoints() throws {
    for i in 0..<505 {
      try db.appendPath(
        TFix(lat: 1, lon: 2, accuracy: 3, timeMs: nowMs - Int64(505 - i) * 1000), monotonicMs: Int64(i), nowMs: nowMs)
    }
    let points = try db.pathPoints()
    XCTAssertEqual(points.count, 500)
    XCTAssertEqual(points.first?.timeMs, nowMs - 500_000)
    XCTAssertEqual(points.last?.timeMs, nowMs - 1000)
    XCTAssertEqual(try raw.int("SELECT MIN(monotonic_ms) FROM geofence_path"), 5)
  }

  func testAppendPathDropsPointsOlderThanThirtyMinutesAndPointsInTheFuture() throws {
    let edge = TFix(lat: 1, lon: 2, accuracy: 3, timeMs: nowMs - 1_800_000)
    try db.appendPath(edge, monotonicMs: 1, nowMs: nowMs)
    try db.appendPath(TFix(lat: 1, lon: 2, accuracy: 3, timeMs: nowMs + 1), monotonicMs: 2, nowMs: nowMs)
    XCTAssertEqual(try db.pathPoints(), [edge], "the 30-minute edge stays, the future point goes")
    // An older point drops on the next append, with the one that is now too old.
    try db.appendPath(TFix(lat: 4, lon: 5, accuracy: 6, timeMs: nowMs), monotonicMs: 3, nowMs: nowMs + 1)
    XCTAssertEqual(try db.pathPoints().map { $0.timeMs }, [nowMs])
  }

  func testPathPointsComeBackInTimeOrderThenInsertOrder() throws {
    try db.appendPath(TFix(lat: 1, lon: 1, accuracy: 1, timeMs: nowMs - 10), monotonicMs: 1, nowMs: nowMs)
    try db.appendPath(TFix(lat: 2, lon: 2, accuracy: 1, timeMs: nowMs - 20), monotonicMs: 2, nowMs: nowMs)
    try db.appendPath(TFix(lat: 3, lon: 3, accuracy: 1, timeMs: nowMs - 10), monotonicMs: 3, nowMs: nowMs)
    XCTAssertEqual(try db.pathPoints().map { $0.lat }, [2, 1, 3])
  }

  func testActiveTransitionRowsAreOnlyPendingOrDwellRows() throws {
    try db.replace([definition("idle"), definition("pending"), definition("dwell"), definition("inside")])
    func id(_ s: String) throws -> Int64 { try XCTUnwrap(try db.get(s)).id }
    _ = try db.commitTransition(
      commit(try id("pending"), state: 2, pendingAt: 1, pendingJson: GeofencePendingJson.write(pendingFix)), config: config(),
      enabled: true, nowMs: nowMs)
    _ = try db.commitTransition(commit(try id("dwell"), state: 1, dwellDue: 50), config: config(), enabled: true, nowMs: nowMs)
    _ = try db.commitTransition(commit(try id("inside"), state: 1), config: config(), enabled: true, nowMs: nowMs)
    XCTAssertEqual(try db.activeTransitionRows().map { $0.stored.definition.identifier }, ["pending", "dwell"])
    XCTAssertEqual(try db.transitionRows([]).count, 0)
    XCTAssertEqual(try db.transitionRows([try id("inside"), 9999]).map { $0.stored.definition.identifier }, ["inside"])
  }

  func testAPendingValueThatIsNotJsonReadsBackAsNilWithoutThrowing() throws {
    let id = try seed()
    try raw.exec("UPDATE geofence SET entry_state = 2, pending_exit_at = 5, pending_exit_json = 'garbage' WHERE id = \(id)")
    let row = try XCTUnwrap(try db.transitionRows([id]).first)
    XCTAssertEqual(row.pendingExitAtMs, 5)
    XCTAssertNil(row.pendingExitFix)
    XCTAssertEqual(row.toTGeofence().entryState, 1, "repaired: state 2 needs both pending values")
  }
}
