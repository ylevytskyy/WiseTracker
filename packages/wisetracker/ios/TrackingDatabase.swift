import Foundation
import SQLite3

public enum TrackingDatabaseError: Error, Equatable {
  case invalidRecord
  case storage(String)
}

/// Crash-safe SQLite database (`tracking.db`) for Milestone 2:
/// - Tables: `location`, `geofence`, `monitored_geofence`, `odometer_state`
/// - WAL mode, 5 s busy timeout, synchronous FULL + fullfsync, backup exclusion,
///   and `completeUntilFirstUserAuthentication` file protection.
/// - Dual JSON storage (`record_json` + `payload_json` + `render_error`), `persistMode` /
///   `maxDaysToPersist` / `maxRecordsToPersist` pruning, and `BEGIN IMMEDIATE` claim locking.
public final class TrackingDatabase: TrackingLocationStorePort, @unchecked Sendable {
  public static let msPerDay: Int64 = 86_400_000

  public let directory: URL
  private var db: OpaquePointer?
  private let lock = NSLock()
  private var filesMarked = false
  private var traceSink: ((String) -> Void)?
  public private(set) var protectionApplied = false

  public var dbURL: URL { directory.appendingPathComponent("tracking.db") }

  public var databaseFiles: [URL] {
    ["", "-wal", "-shm"].map { URL(fileURLWithPath: dbURL.path + $0) }
      .filter { FileManager.default.fileExists(atPath: $0.path) }
  }

  public init(directory: URL) throws {
    self.directory = directory
    try FileManager.default.createDirectory(
      at: directory, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
    try Self.mark(directory)

    guard
      sqlite3_open_v2(
        dbURL.path, &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nil)
        == SQLITE_OK
    else {
      sqlite3_close(db)
      throw TrackingDatabaseError.storage("open failed")
    }
    sqlite3_busy_timeout(db, 5000)

    do {
      try exec("PRAGMA journal_mode=WAL")
      try exec("PRAGMA synchronous=FULL")
      try exec("PRAGMA fullfsync=ON")
      try exec(
        """
        CREATE TABLE IF NOT EXISTS location (
          id             INTEGER PRIMARY KEY AUTOINCREMENT,
          uuid           TEXT NOT NULL UNIQUE,
          bucket         TEXT NOT NULL CHECK (bucket IN ('location', 'geofence')),
          event          TEXT,
          occurred_at    INTEGER NOT NULL,
          inserted_at    INTEGER NOT NULL,
          record_json    TEXT NOT NULL,
          payload_json   TEXT,
          render_error   TEXT,
          claim_id       TEXT,
          claim_session  TEXT,
          claimed_at     INTEGER,
          CHECK ((claim_id IS NULL) = (claim_session IS NULL)),
          CHECK (payload_json IS NOT NULL OR render_error IS NOT NULL)
        )
        """)
      try exec("CREATE INDEX IF NOT EXISTS location_queue ON location (claim_id, id)")
      try exec("CREATE INDEX IF NOT EXISTS location_expiry ON location (inserted_at)")

      try exec(
        """
        CREATE TABLE IF NOT EXISTS geofence (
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
          state_updated_at  INTEGER,
          pending_exit_at   INTEGER,
          pending_exit_json TEXT,
          dwell_due_at      INTEGER,
          initial_check_pending INTEGER NOT NULL DEFAULT 1
        )
        """)
      try exec("CREATE INDEX IF NOT EXISTS geofence_position ON geofence (latitude, longitude)")
      // Dev installs made before slice 10.2b lack the transition columns (no schema version): add each missing one.
      let geofenceNames = try columnNames(of: "geofence")
      for (name, type) in [
        ("pending_exit_at", "INTEGER"), ("pending_exit_json", "TEXT"), ("dwell_due_at", "INTEGER"),
        ("initial_check_pending", "INTEGER NOT NULL DEFAULT 1"),
      ] where !geofenceNames.contains(name) {
        try exec("ALTER TABLE geofence ADD COLUMN \(name) \(type)")
      }
      try exec(
        """
        CREATE TABLE IF NOT EXISTS geofence_path (
          id            INTEGER PRIMARY KEY AUTOINCREMENT,
          latitude      REAL NOT NULL,
          longitude     REAL NOT NULL,
          accuracy      REAL NOT NULL,
          recorded_at   INTEGER NOT NULL,
          monotonic_ms  INTEGER NOT NULL
        )
        """)
      try exec("CREATE INDEX IF NOT EXISTS geofence_path_time ON geofence_path (recorded_at)")

      try exec(
        """
        CREATE TABLE IF NOT EXISTS monitored_geofence (
          geofence_id  INTEGER PRIMARY KEY,
          request_id   TEXT NOT NULL UNIQUE,
          boot_id      TEXT NOT NULL,
          state        TEXT NOT NULL CHECK (state IN ('adding', 'active', 'removing')),
          updated_at   INTEGER NOT NULL,
          identifier   TEXT NOT NULL DEFAULT ''
        )
        """)
      // Dev installs made before slice 10.1b have no `identifier` column (the library is unreleased: no schema version).
      if try !columnNames(of: "monitored_geofence").contains("identifier") {
        try exec("ALTER TABLE monitored_geofence ADD COLUMN identifier TEXT NOT NULL DEFAULT ''")
      }

      try exec(
        """
        CREATE TABLE IF NOT EXISTS odometer_state (
          singleton   INTEGER PRIMARY KEY CHECK (singleton = 1),
          state_json  TEXT NOT NULL,
          updated_at  INTEGER NOT NULL
        )
        """)
    } catch {
      sqlite3_close(db)
      db = nil
      throw error
    }
    markFiles()
  }

  deinit {
    if let handle = db {
      sqlite3_close(handle)
    }
  }

  public func close() {
    lock.lock()
    defer { lock.unlock() }
    if let handle = db {
      sqlite3_close(handle)
      db = nil
    }
  }

  // MARK: - Locations & Pruning (Slice 2.2)

  public func insertLocation(
    _ input: LocationRecordInput,
    enabled: Bool,
    config: NormalizedConfig,
    nowMs: Int64
  ) throws -> InsertLocationResult {
    try insertLocationWithOdometerState(
      input,
      odometerStateJson: nil,
      enabled: enabled,
      config: config,
      nowMs: nowMs
    )
  }

  public func insertLocationWithOdometerState(
    _ input: LocationRecordInput,
    odometerStateJson: String?,
    enabled: Bool,
    config: NormalizedConfig,
    nowMs: Int64
  ) throws -> InsertLocationResult {
    let shouldPersistLoc = PersistencePolicy.shouldPersist(
      source: input.source,
      sample: input.sample,
      requestedPersist: input.requestedPersist,
      enabled: enabled,
      config: config
    )
    if !shouldPersistLoc {
      if let odoJson = odometerStateJson {
        try saveOdometerState(stateJson: odoJson, updatedAtMs: nowMs)
      }
      return .skipped
    }
    if config.maxDaysToPersist == 0 {
      lock.lock()
      defer { lock.unlock() }
      return try immediateTransactionLocked {
        if let odoJson = odometerStateJson {
          try saveOdometerStateLocked(stateJson: odoJson, updatedAtMs: nowMs)
        }
        try pruneLocked(
          nowMs: nowMs,
          maxDaysToPersist: 0,
          maxRecordsToPersist: config.maxRecordsToPersist)
        return .skipped
      }
    }
    guard input.payloadJson != nil || input.renderError != nil else {
      throw TrackingDatabaseError.invalidRecord
    }

    lock.lock()
    defer { lock.unlock() }

    return try immediateTransactionLocked {
      if let odoJson = odometerStateJson {
        try saveOdometerStateLocked(stateJson: odoJson, updatedAtMs: nowMs)
      }
      return try insertRecordLocked(input, config: config, nowMs: nowMs)
    }
  }

  /// Insert one record and prune; the caller holds `lock`, runs inside a transaction and has already applied the
  /// persistence policy.
  private func insertRecordLocked(_ input: LocationRecordInput, config: NormalizedConfig, nowMs: Int64) throws
    -> InsertLocationResult
  {
    var stmt: OpaquePointer?
    let sql = """
      INSERT INTO location(
        uuid, bucket, event, occurred_at, inserted_at, record_json, payload_json, render_error
      ) VALUES(?,?,?,?,?,?,?,?)
      """
    guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("prepare insert failed")
    }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, input.uuid, -1, transient)
    sqlite3_bind_text(stmt, 2, input.source.bucket, -1, transient)
    bindOptionalText(stmt, 3, input.event)
    sqlite3_bind_int64(stmt, 4, input.occurredAtMs)
    sqlite3_bind_int64(stmt, 5, input.insertedAtMs)
    sqlite3_bind_text(stmt, 6, input.recordJson, -1, transient)
    bindOptionalText(stmt, 7, input.payloadJson)
    bindOptionalText(stmt, 8, input.renderError)

    guard sqlite3_step(stmt) == SQLITE_DONE else {
      throw TrackingDatabaseError.storage("insert failed")
    }
    let rowId = sqlite3_last_insert_rowid(db)
    try pruneLocked(
      nowMs: nowMs,
      maxDaysToPersist: config.maxDaysToPersist,
      maxRecordsToPersist: config.maxRecordsToPersist)
    if !filesMarked { markFiles() }
    return .inserted(id: rowId, uuid: input.uuid)
  }

  public func prune(nowMs: Int64, maxDaysToPersist: Int, maxRecordsToPersist: Int) throws {
    lock.lock()
    defer { lock.unlock() }
    try immediateTransactionLocked {
      try pruneLocked(
        nowMs: nowMs,
        maxDaysToPersist: maxDaysToPersist,
        maxRecordsToPersist: maxRecordsToPersist)
    }
  }

  public func getCount() throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "SELECT COUNT(*) FROM location", -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("count failed")
    }
    defer { sqlite3_finalize(stmt) }
    guard sqlite3_step(stmt) == SQLITE_ROW else {
      throw TrackingDatabaseError.storage("count step failed")
    }
    return Int(sqlite3_column_int64(stmt, 0))
  }

  /// Rows an upload may claim: unlocked and with a rendered payload (the threshold counts these).
  public func getUploadableCount() throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard
      sqlite3_prepare_v2(
        db, "SELECT COUNT(*) FROM location WHERE claim_id IS NULL AND payload_json IS NOT NULL", -1, &stmt, nil)
        == SQLITE_OK
    else { throw TrackingDatabaseError.storage("uploadable count failed") }
    defer { sqlite3_finalize(stmt) }
    guard sqlite3_step(stmt) == SQLITE_ROW else { throw TrackingDatabaseError.storage("uploadable count step failed") }
    return Int(sqlite3_column_int64(stmt, 0))
  }

  public func getLocations(order: SortOrder = .asc) throws -> [StoredTrackingLocation] {
    lock.lock()
    defer { lock.unlock() }
    let sql =
      order == .asc
      ? "SELECT id, uuid, bucket, event, occurred_at, inserted_at, record_json, payload_json, render_error, claim_id, claim_session, claimed_at FROM location ORDER BY id ASC"
      : "SELECT id, uuid, bucket, event, occurred_at, inserted_at, record_json, payload_json, render_error, claim_id, claim_session, claimed_at FROM location ORDER BY id DESC"
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("select locations failed")
    }
    defer { sqlite3_finalize(stmt) }
    var out: [StoredTrackingLocation] = []
    while true {
      let rc = sqlite3_step(stmt)
      if rc == SQLITE_DONE { break }
      guard rc == SQLITE_ROW else { throw TrackingDatabaseError.storage("select step failed") }
      out.append(
        StoredTrackingLocation(
          id: sqlite3_column_int64(stmt, 0),
          uuid: columnText(stmt, 1) ?? "",
          bucket: columnText(stmt, 2) ?? "location",
          event: columnText(stmt, 3),
          occurredAtMs: sqlite3_column_int64(stmt, 4),
          insertedAtMs: sqlite3_column_int64(stmt, 5),
          recordJson: columnText(stmt, 6) ?? "{}",
          payloadJson: columnText(stmt, 7),
          renderError: columnText(stmt, 8),
          claimId: columnText(stmt, 9),
          claimSession: columnText(stmt, 10),
          claimedAtMs: sqlite3_column_type(stmt, 11) == SQLITE_NULL ? nil : sqlite3_column_int64(stmt, 11)
        ))
    }
    return out
  }

  public func destroyLocation(uuid: String) throws -> Bool {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "DELETE FROM location WHERE uuid = ?", -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("destroyLocation prepare failed")
    }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, uuid, -1, transient)
    guard sqlite3_step(stmt) == SQLITE_DONE else {
      throw TrackingDatabaseError.storage("destroyLocation step failed")
    }
    return sqlite3_changes(db) > 0
  }

  /// Deletes every location row, claimed by an upload or not, and returns how many were deleted.
  @discardableResult
  public func destroyLocations() throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    try exec("DELETE FROM location")
    return Int(sqlite3_changes(db))
  }

  // MARK: - Odometer State

  public func saveOdometerState(stateJson: String, updatedAtMs: Int64) throws {
    lock.lock()
    defer { lock.unlock() }
    try saveOdometerStateLocked(stateJson: stateJson, updatedAtMs: updatedAtMs)
  }

  private func saveOdometerStateLocked(stateJson: String, updatedAtMs: Int64) throws {
    var stmt: OpaquePointer?
    guard
      sqlite3_prepare_v2(
        db, "INSERT OR REPLACE INTO odometer_state(singleton, state_json, updated_at) VALUES(1, ?, ?)",
        -1, &stmt, nil) == SQLITE_OK
    else { throw TrackingDatabaseError.storage("saveOdometer prepare failed") }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, stateJson, -1, transient)
    sqlite3_bind_int64(stmt, 2, updatedAtMs)
    guard sqlite3_step(stmt) == SQLITE_DONE else {
      throw TrackingDatabaseError.storage("saveOdometer step failed")
    }
  }

  public func loadOdometerState() throws -> OdometerSnapshot? {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard
      sqlite3_prepare_v2(db, "SELECT state_json, updated_at FROM odometer_state WHERE singleton = 1", -1, &stmt, nil)
        == SQLITE_OK
    else { throw TrackingDatabaseError.storage("loadOdometer prepare failed") }
    defer { sqlite3_finalize(stmt) }
    let rc = sqlite3_step(stmt)
    if rc == SQLITE_DONE { return nil }
    guard rc == SQLITE_ROW else { throw TrackingDatabaseError.storage("loadOdometer step failed") }
    return OdometerSnapshot(
      stateJson: columnText(stmt, 0) ?? "{}",
      updatedAtMs: sqlite3_column_int64(stmt, 1))
  }

  // MARK: - Claim-Based Upload Locking (Slice 2.3)

  /// Stamps `claim_id`, `claim_session`, and `claimed_at` on unlocked, render-valid rows in a
  /// `BEGIN IMMEDIATE` transaction and commits before returning so no transaction is held over network I/O.
  public func claim(
    limit: Int?,
    order: SortOrder,
    sessionId: String,
    nowMs: Int64
  ) throws -> UploadClaim {
    lock.lock()
    defer { lock.unlock() }
    let claimId = UUID().uuidString
    let sqlLimit = Int64(limit ?? -1)

    let records: [ClaimedLocation] = try immediateTransactionLocked {
      let updateSql =
        order == .asc
        ? """
          UPDATE location
          SET claim_id = ?, claim_session = ?, claimed_at = ?
          WHERE id IN (
            SELECT id FROM location
            WHERE claim_id IS NULL AND payload_json IS NOT NULL
            ORDER BY id ASC
            LIMIT ?
          )
          """
        : """
          UPDATE location
          SET claim_id = ?, claim_session = ?, claimed_at = ?
          WHERE id IN (
            SELECT id FROM location
            WHERE claim_id IS NULL AND payload_json IS NOT NULL
            ORDER BY id DESC
            LIMIT ?
          )
          """
      var upd: OpaquePointer?
      guard sqlite3_prepare_v2(db, updateSql, -1, &upd, nil) == SQLITE_OK else {
        throw TrackingDatabaseError.storage("claim update prepare failed")
      }
      defer { sqlite3_finalize(upd) }
      let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
      sqlite3_bind_text(upd, 1, claimId, -1, transient)
      sqlite3_bind_text(upd, 2, sessionId, -1, transient)
      sqlite3_bind_int64(upd, 3, nowMs)
      sqlite3_bind_int64(upd, 4, sqlLimit)
      guard sqlite3_step(upd) == SQLITE_DONE else {
        throw TrackingDatabaseError.storage("claim update step failed")
      }

      let selectSql =
        order == .asc
        ? "SELECT id, uuid, record_json, payload_json FROM location WHERE claim_id = ? ORDER BY id ASC"
        : "SELECT id, uuid, record_json, payload_json FROM location WHERE claim_id = ? ORDER BY id DESC"
      var sel: OpaquePointer?
      guard sqlite3_prepare_v2(db, selectSql, -1, &sel, nil) == SQLITE_OK else {
        throw TrackingDatabaseError.storage("claim select prepare failed")
      }
      defer { sqlite3_finalize(sel) }
      sqlite3_bind_text(sel, 1, claimId, -1, transient)

      var out: [ClaimedLocation] = []
      while true {
        let rc = sqlite3_step(sel)
        if rc == SQLITE_DONE { break }
        guard rc == SQLITE_ROW else { throw TrackingDatabaseError.storage("claim select step failed") }
        out.append(
          ClaimedLocation(
            id: sqlite3_column_int64(sel, 0),
            uuid: columnText(sel, 1) ?? "",
            recordJson: columnText(sel, 2) ?? "{}",
            payloadJson: columnText(sel, 3) ?? "{}"
          ))
      }
      return out
    }

    return UploadClaim(claimId: claimId, sessionId: sessionId, records: records)
  }

  /// The rows `claimId` still holds, in `order` (the order the claim was taken in): rows deleted since the claim was
  /// taken are gone, rows of other claims or of no claim are never returned. Empty when the claim holds nothing.
  public func reloadClaim(claimId: String, order: SortOrder, sessionId: String) throws -> UploadClaim {
    lock.lock()
    defer { lock.unlock() }
    let sql =
      order == .asc
      ? "SELECT id, uuid, record_json, payload_json FROM location WHERE claim_id = ? ORDER BY id ASC"
      : "SELECT id, uuid, record_json, payload_json FROM location WHERE claim_id = ? ORDER BY id DESC"
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("reloadClaim prepare failed")
    }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, claimId, -1, transient)
    var held: [ClaimedLocation] = []
    while true {
      let rc = sqlite3_step(stmt)
      if rc == SQLITE_DONE { break }
      guard rc == SQLITE_ROW else { throw TrackingDatabaseError.storage("reloadClaim step failed") }
      held.append(
        ClaimedLocation(
          id: sqlite3_column_int64(stmt, 0),
          uuid: columnText(stmt, 1) ?? "",
          recordJson: columnText(stmt, 2) ?? "{}",
          payloadJson: columnText(stmt, 3) ?? "{}"
        ))
    }
    return UploadClaim(claimId: claimId, sessionId: sessionId, records: held)
  }

  /// Deletes all rows belonging to a confirmed upload claim.
  @discardableResult
  public func destroyClaim(claimId: String) throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "DELETE FROM location WHERE claim_id = ?", -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("destroyClaim prepare failed")
    }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, claimId, -1, transient)
    guard sqlite3_step(stmt) == SQLITE_DONE else {
      throw TrackingDatabaseError.storage("destroyClaim step failed")
    }
    return Int(sqlite3_changes(db))
  }

  /// Unlocks rows belonging to a failed or cancelled upload claim so they can be retried later.
  @discardableResult
  public func unlockClaim(claimId: String) throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    let sql = "UPDATE location SET claim_id = NULL, claim_session = NULL, claimed_at = NULL WHERE claim_id = ?"
    guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("unlockClaim prepare failed")
    }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, claimId, -1, transient)
    guard sqlite3_step(stmt) == SQLITE_DONE else {
      throw TrackingDatabaseError.storage("unlockClaim step failed")
    }
    return Int(sqlite3_changes(db))
  }

  /// Clears stale upload locks left behind by earlier process sessions before startup uploads begin.
  @discardableResult
  public func recoverStaleClaims(currentSessionId: String) throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    let sql = """
      UPDATE location
      SET claim_id = NULL, claim_session = NULL, claimed_at = NULL
      WHERE claim_id IS NOT NULL AND claim_session <> ?
      """
    guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("recoverStaleClaims prepare failed")
    }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, currentSessionId, -1, transient)
    guard sqlite3_step(stmt) == SQLITE_DONE else {
      throw TrackingDatabaseError.storage("recoverStaleClaims step failed")
    }
    return Int(sqlite3_changes(db))
  }

  // MARK: - Diagnostics / Tests

  func pragmaString(_ name: String) -> String {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "PRAGMA \(name)", -1, &stmt, nil) == SQLITE_OK else { return "" }
    defer { sqlite3_finalize(stmt) }
    return sqlite3_step(stmt) == SQLITE_ROW ? (columnText(stmt, 0) ?? "") : ""
  }

  func pragmaInt(_ name: String) -> Int {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "PRAGMA \(name)", -1, &stmt, nil) == SQLITE_OK else { return -1 }
    defer { sqlite3_finalize(stmt) }
    return sqlite3_step(stmt) == SQLITE_ROW ? Int(sqlite3_column_int64(stmt, 0)) : -1
  }

  func tableNames() -> Set<String> {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "SELECT name FROM sqlite_master WHERE type='table'", -1, &stmt, nil) == SQLITE_OK
    else { return [] }
    defer { sqlite3_finalize(stmt) }
    var names: Set<String> = []
    while sqlite3_step(stmt) == SQLITE_ROW {
      if let n = columnText(stmt, 0) { names.insert(n) }
    }
    return names
  }

  /// Reports the SQL text of every statement this connection runs (nil stops). Tests use it to prove statement counts
  /// and transaction boundaries. The text is the prepared SQL with `?` placeholders, never the bound values.
  func traceStatements(_ sink: ((String) -> Void)?) {
    lock.lock()
    defer { lock.unlock() }
    traceSink = sink
    if sink == nil {
      sqlite3_trace_v2(db, 0, nil, nil)
      return
    }
    let callback: @convention(c) (UInt32, UnsafeMutableRawPointer?, UnsafeMutableRawPointer?, UnsafeMutableRawPointer?)
      -> Int32 = { _, context, _, sql in
        guard let context, let sql else { return 0 }
        let owner = Unmanaged<TrackingDatabase>.fromOpaque(context).takeUnretainedValue()
        owner.traceSink?(String(cString: sql.assumingMemoryBound(to: CChar.self)))
        return 0
      }
    sqlite3_trace_v2(db, UInt32(SQLITE_TRACE_STMT), callback, Unmanaged.passUnretained(self).toOpaque())
  }

  // MARK: - Internals

  private func columnNames(of table: String) throws -> [String] {
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "PRAGMA table_info(\(table))", -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("table_info failed")
    }
    defer { sqlite3_finalize(stmt) }
    var names: [String] = []
    while sqlite3_step(stmt) == SQLITE_ROW {
      if let name = columnText(stmt, 1) { names.append(name) }
    }
    return names
  }

  private func pruneLocked(nowMs: Int64, maxDaysToPersist: Int, maxRecordsToPersist: Int) throws {
    if maxDaysToPersist >= 0 {
      let cutoff = Self.cutoffMs(nowMs: nowMs, maxDays: maxDaysToPersist)
      var stmt: OpaquePointer?
      guard sqlite3_prepare_v2(db, "DELETE FROM location WHERE inserted_at <= ?", -1, &stmt, nil) == SQLITE_OK else {
        throw TrackingDatabaseError.storage("prune age prepare failed")
      }
      defer { sqlite3_finalize(stmt) }
      sqlite3_bind_int64(stmt, 1, cutoff)
      guard sqlite3_step(stmt) == SQLITE_DONE else {
        throw TrackingDatabaseError.storage("prune age step failed")
      }
    }

    if maxRecordsToPersist >= 0 {
      var stmt: OpaquePointer?
      let sql = """
        DELETE FROM location
        WHERE id IN (
          SELECT id FROM location
          ORDER BY id ASC
          LIMIT max(0, (SELECT COUNT(*) FROM location) - ?)
        )
        """
      guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
        throw TrackingDatabaseError.storage("prune cap prepare failed")
      }
      defer { sqlite3_finalize(stmt) }
      sqlite3_bind_int64(stmt, 1, Int64(maxRecordsToPersist))
      guard sqlite3_step(stmt) == SQLITE_DONE else {
        throw TrackingDatabaseError.storage("prune cap step failed")
      }
    }
  }

  static func cutoffMs(nowMs: Int64, maxDays: Int) -> Int64 {
    let (delta, mulOverflow) = Int64(maxDays).multipliedReportingOverflow(by: msPerDay)
    if mulOverflow { return Int64.min }
    let (cutoff, subOverflow) = nowMs.subtractingReportingOverflow(delta)
    return subOverflow ? Int64.min : cutoff
  }

  private func immediateTransactionLocked<T>(_ body: () throws -> T) throws -> T {
    try exec("BEGIN IMMEDIATE")
    do {
      let value = try body()
      try exec("COMMIT")
      return value
    } catch {
      try? exec("ROLLBACK")
      throw error
    }
  }

  private func exec(_ sql: String) throws {
    var err: UnsafeMutablePointer<CChar>?
    guard sqlite3_exec(db, sql, nil, nil, &err) == SQLITE_OK else {
      let msg = err.map { String(cString: $0) } ?? "sqlite error"
      sqlite3_free(err)
      throw TrackingDatabaseError.storage(msg)
    }
  }

  private func bindOptionalText(_ stmt: OpaquePointer?, _ index: Int32, _ value: String?) {
    if let value {
      let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
      sqlite3_bind_text(stmt, index, value, -1, transient)
    } else {
      sqlite3_bind_null(stmt, index)
    }
  }

  private func columnText(_ stmt: OpaquePointer?, _ index: Int32) -> String? {
    guard sqlite3_column_type(stmt, index) != SQLITE_NULL,
      let ptr = sqlite3_column_text(stmt, index)
    else { return nil }
    return String(cString: ptr)
  }

  private static func mark(_ url: URL) throws {
    var u = url
    var v = URLResourceValues()
    v.isExcludedFromBackup = true
    try u.setResourceValues(v)
    try FileManager.default.setAttributes(
      [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
      ofItemAtPath: url.path)
  }

  private func markFiles() {
    let files = databaseFiles
    var allOk = true
    for f in files + [directory] {
      do {
        try Self.mark(f)
      } catch {
        allOk = false
      }
    }
    filesMarked = files.count >= 3
    protectionApplied = allOk && filesMarked
  }
}

// MARK: - Geofences (slice 10.1b)

/// Geofence rows and the `monitored_geofence` registry. Every statement binds its values; batches run in one
/// transaction; nothing here logs an identifier, a coordinate or an extra.
extension TrackingDatabase: GeofenceWriteStore, GeofenceRegistry {
  private static let geofenceColumns =
    "id, identifier, latitude, longitude, radius, notify_on_entry, notify_on_exit, notify_on_dwell, "
    + "loitering_delay, extras_json, entry_state, hits, state_updated_at"

  public func count() throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    return Int(try scalarInt("SELECT COUNT(*) FROM geofence"))
  }

  public func maxRadius() throws -> Double {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "SELECT COALESCE(MAX(radius), 0) FROM geofence", -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("maxRadius prepare failed")
    }
    defer { sqlite3_finalize(stmt) }
    guard sqlite3_step(stmt) == SQLITE_ROW else { throw TrackingDatabaseError.storage("maxRadius step failed") }
    return sqlite3_column_double(stmt, 0)
  }

  public func all() throws -> [StoredGeofence] {
    lock.lock()
    defer { lock.unlock() }
    return try geofenceRowsLocked(where: nil, binds: [])
  }

  public func candidates(_ boxes: [LatLonRange]) throws -> [StoredGeofence] {
    lock.lock()
    defer { lock.unlock() }
    var terms = Array(
      repeating: "(latitude BETWEEN ? AND ? AND longitude BETWEEN ? AND ?)", count: boxes.count)
    terms.append("entry_state != 0")
    let binds: [Bind] = boxes.flatMap { [.double($0.minLat), .double($0.maxLat), .double($0.minLon), .double($0.maxLon)] }
    return try geofenceRowsLocked(where: terms.joined(separator: " OR "), binds: binds)
  }

  public func get(_ identifier: String) throws -> StoredGeofence? {
    lock.lock()
    defer { lock.unlock() }
    return try geofenceRowsLocked(where: "identifier = ?", binds: [.text(identifier)]).first
  }

  public func exists(_ identifier: String) throws -> Bool {
    lock.lock()
    defer { lock.unlock() }
    return try scalarInt("SELECT EXISTS(SELECT 1 FROM geofence WHERE identifier = ?)", [.text(identifier)]) != 0
  }

  public func replace(_ defs: [GeofenceDefinition]) throws {
    if defs.isEmpty { return }
    let extrasJson: [String?] = try defs.map { def in
      guard let extras = def.extras else { return nil }
      do { return try JsonText.write(.object(extras)) } catch { throw TrackingDatabaseError.invalidRecord }
    }
    lock.lock()
    defer { lock.unlock() }
    try immediateTransactionLocked {
      for (index, def) in defs.enumerated() {
        try runLocked("DELETE FROM geofence WHERE identifier = ?", [.text(def.identifier)])
        try runLocked(
          """
          INSERT INTO geofence(
            identifier, latitude, longitude, radius, notify_on_entry, notify_on_exit, notify_on_dwell,
            loitering_delay, extras_json
          ) VALUES(?,?,?,?,?,?,?,?,?)
          """,
          [
            .text(def.identifier), .double(def.latitude), .double(def.longitude), .double(def.radius),
            .int(def.notifyOnEntry ? 1 : 0), .int(def.notifyOnExit ? 1 : 0), .int(def.notifyOnDwell ? 1 : 0),
            .int(def.loiteringDelayMs), extrasJson[index].map { .text($0) } ?? .null,
          ])
      }
    }
  }

  public func remove(_ identifiers: [String]) throws -> Int {
    if identifiers.isEmpty { return 0 }
    lock.lock()
    defer { lock.unlock() }
    return try immediateTransactionLocked {
      var removed = 0
      for identifier in identifiers {
        try runLocked("DELETE FROM geofence WHERE identifier = ?", [.text(identifier)])
        removed += Int(sqlite3_changes(db))
      }
      return removed
    }
  }

  public func removeAll() throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    try runLocked("DELETE FROM geofence", [])
    return Int(sqlite3_changes(db))
  }

  /// One transaction, so states and journal never disagree after a crash; `state_updated_at` and `hits` stay as they are.
  public func resetStates() throws {
    lock.lock()
    defer { lock.unlock() }
    try immediateTransactionLocked {
      try exec(
        "UPDATE geofence SET entry_state = 0, pending_exit_at = NULL, pending_exit_json = NULL, dwell_due_at = NULL, initial_check_pending = 1"
      )
      try exec("DELETE FROM geofence_path")
    }
  }

  // MARK: registry

  public func load() throws -> [MonitoredGeofence] {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    let sql = "SELECT geofence_id, request_id, identifier, boot_id, state FROM monitored_geofence ORDER BY geofence_id"
    guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("registry load prepare failed")
    }
    defer { sqlite3_finalize(stmt) }
    var out: [MonitoredGeofence] = []
    while true {
      let rc = sqlite3_step(stmt)
      if rc == SQLITE_DONE { break }
      guard rc == SQLITE_ROW else { throw TrackingDatabaseError.storage("registry load step failed") }
      let state: MonitoredState
      switch columnText(stmt, 4) {
      case "active": state = .active
      case "removing": state = .removing
      default: state = .adding
      }
      out.append(
        MonitoredGeofence(
          geofenceId: sqlite3_column_int64(stmt, 0), requestId: columnText(stmt, 1) ?? "",
          identifier: columnText(stmt, 2) ?? "", epoch: columnText(stmt, 3) ?? "", state: state))
    }
    return out
  }

  public func saveAdding(_ rows: [MonitoredGeofence]) throws {
    if rows.isEmpty { return }
    let now = Self.nowMs()
    lock.lock()
    defer { lock.unlock() }
    try immediateTransactionLocked {
      for row in rows {
        try runLocked(
          """
          INSERT OR REPLACE INTO monitored_geofence(geofence_id, request_id, identifier, boot_id, state, updated_at)
          VALUES(?,?,?,?,'adding',?)
          """,
          [.int(row.geofenceId), .text(row.requestId), .text(row.identifier), .text(row.epoch), .int(now)])
      }
    }
  }

  public func markRemoving(_ geofenceIds: [Int64]) throws { try setState("removing", geofenceIds) }

  public func markActive(_ geofenceIds: [Int64]) throws { try setState("active", geofenceIds) }

  public func delete(_ geofenceIds: [Int64]) throws {
    if geofenceIds.isEmpty { return }
    lock.lock()
    defer { lock.unlock() }
    try immediateTransactionLocked {
      for id in geofenceIds { try runLocked("DELETE FROM monitored_geofence WHERE geofence_id = ?", [.int(id)]) }
    }
  }

  private func setState(_ state: String, _ geofenceIds: [Int64]) throws {
    if geofenceIds.isEmpty { return }
    let now = Self.nowMs()
    lock.lock()
    defer { lock.unlock() }
    try immediateTransactionLocked {
      for id in geofenceIds {
        try runLocked(
          "UPDATE monitored_geofence SET state = ?, updated_at = ? WHERE geofence_id = ?",
          [.text(state), .int(now), .int(id)])
      }
    }
  }

  private static func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000.0) }

  // MARK: helpers (the caller holds `lock`)

  fileprivate enum Bind {
    case int(Int64)
    case double(Double)
    case text(String)
    case null
  }

  private func prepareLocked(_ sql: String, _ binds: [Bind]) throws -> OpaquePointer? {
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, sql, -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("geofence prepare failed")
    }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    for (offset, bind) in binds.enumerated() {
      let index = Int32(offset + 1)
      switch bind {
      case .int(let v): sqlite3_bind_int64(stmt, index, v)
      case .double(let v): sqlite3_bind_double(stmt, index, v)
      case .text(let v): sqlite3_bind_text(stmt, index, v, -1, transient)
      case .null: sqlite3_bind_null(stmt, index)
      }
    }
    return stmt
  }

  private func runLocked(_ sql: String, _ binds: [Bind]) throws {
    let stmt = try prepareLocked(sql, binds)
    defer { sqlite3_finalize(stmt) }
    guard sqlite3_step(stmt) == SQLITE_DONE else { throw TrackingDatabaseError.storage("geofence step failed") }
  }

  private func scalarInt(_ sql: String, _ binds: [Bind] = []) throws -> Int64 {
    let stmt = try prepareLocked(sql, binds)
    defer { sqlite3_finalize(stmt) }
    guard sqlite3_step(stmt) == SQLITE_ROW else { throw TrackingDatabaseError.storage("geofence scalar failed") }
    return sqlite3_column_int64(stmt, 0)
  }

  private func geofenceRowsLocked(where clause: String?, binds: [Bind]) throws -> [StoredGeofence] {
    let sql = "SELECT \(Self.geofenceColumns) FROM geofence" + (clause.map { " WHERE \($0)" } ?? "") + " ORDER BY id"
    let stmt = try prepareLocked(sql, binds)
    defer { sqlite3_finalize(stmt) }
    var out: [StoredGeofence] = []
    while true {
      let rc = sqlite3_step(stmt)
      if rc == SQLITE_DONE { break }
      guard rc == SQLITE_ROW else { throw TrackingDatabaseError.storage("geofence select step failed") }
      out.append(storedGeofence(stmt))
    }
    return out
  }

  /// Reads the first 13 columns of `geofenceColumns`.
  private func storedGeofence(_ stmt: OpaquePointer?) -> StoredGeofence {
    var extras: [String: RuntimePayload]?
    if let text = columnText(stmt, 9), case .object(let map)? = try? StrictJson.parse(Array(text.utf16)) {
      extras = map
    }
    return StoredGeofence(
      id: sqlite3_column_int64(stmt, 0),
      definition: GeofenceDefinition(
        identifier: columnText(stmt, 1) ?? "", latitude: sqlite3_column_double(stmt, 2),
        longitude: sqlite3_column_double(stmt, 3), radius: sqlite3_column_double(stmt, 4),
        notifyOnEntry: sqlite3_column_int64(stmt, 5) != 0, notifyOnExit: sqlite3_column_int64(stmt, 6) != 0,
        notifyOnDwell: sqlite3_column_int64(stmt, 7) != 0, loiteringDelayMs: sqlite3_column_int64(stmt, 8),
        extras: extras),
      entryState: Int(sqlite3_column_int64(stmt, 10)), hits: Int(sqlite3_column_int64(stmt, 11)),
      stateUpdatedAt: sqlite3_column_type(stmt, 12) == SQLITE_NULL ? nil : sqlite3_column_int64(stmt, 12))
  }

  fileprivate func transitionRowsLocked(where clause: String?, binds: [Bind]) throws -> [GeofenceTransitionRow] {
    let sql =
      "SELECT \(Self.geofenceColumns), pending_exit_at, pending_exit_json, dwell_due_at, initial_check_pending FROM geofence"
      + (clause.map { " WHERE \($0)" } ?? "") + " ORDER BY id"
    let stmt = try prepareLocked(sql, binds)
    defer { sqlite3_finalize(stmt) }
    var out: [GeofenceTransitionRow] = []
    while true {
      let rc = sqlite3_step(stmt)
      if rc == SQLITE_DONE { break }
      guard rc == SQLITE_ROW else { throw TrackingDatabaseError.storage("transition select step failed") }
      out.append(
        GeofenceTransitionRow(
          stored: storedGeofence(stmt),
          pendingExitAtMs: sqlite3_column_type(stmt, 13) == SQLITE_NULL ? nil : sqlite3_column_int64(stmt, 13),
          pendingExitFix: GeofencePendingJson.read(columnText(stmt, 14)),
          dwellDueAtMs: sqlite3_column_type(stmt, 15) == SQLITE_NULL ? nil : sqlite3_column_int64(stmt, 15),
          initialCheckPending: sqlite3_column_int64(stmt, 16) != 0))
    }
    return out
  }
}

// MARK: - Geofence transitions (slice 10.2b)

private struct RowGone: Error {}

/// Transition columns, the commit transaction and the path journal. Identifiers, coordinates and extras are only
/// bound, never logged.
extension TrackingDatabase: GeofenceTransitionStore {
  public func transitionRows(_ ids: [Int64]) throws -> [GeofenceTransitionRow] {
    if ids.isEmpty { return [] }
    lock.lock()
    defer { lock.unlock() }
    let marks = Array(repeating: "?", count: ids.count).joined(separator: ",")
    return try transitionRowsLocked(where: "id IN (\(marks))", binds: ids.map { .int($0) })
  }

  public func activeTransitionRows() throws -> [GeofenceTransitionRow] {
    lock.lock()
    defer { lock.unlock() }
    return try transitionRowsLocked(where: "entry_state = 2 OR dwell_due_at IS NOT NULL", binds: [])
  }

  /// State, pending, dwell, hits and the records in one transaction. A missing row rolls everything back
  /// (`committed == false`); a failing record rolls the state back too (the call throws). The odometer is never touched.
  public func commitTransition(_ c: GeofenceTransitionCommit, config: NormalizedConfig, enabled: Bool, nowMs: Int64) throws
    -> GeofenceCommitResult
  {
    lock.lock()
    defer { lock.unlock() }
    do {
      return try immediateTransactionLocked {
        try runLocked(
          """
          UPDATE geofence SET entry_state = ?, state_updated_at = COALESCE(?, state_updated_at), pending_exit_at = ?,
            pending_exit_json = ?, dwell_due_at = ?, hits = hits + ?,
            initial_check_pending = CASE WHEN ? THEN 0 ELSE initial_check_pending END
          WHERE id = ?
          """,
          [
            .int(Int64(c.entryState)), c.stateUpdatedAtSec.map { .int($0) } ?? .null,
            c.pendingExitAtMs.map { .int($0) } ?? .null, c.pendingExitJson.map { .text($0) } ?? .null,
            c.dwellDueAtMs.map { .int($0) } ?? .null, .int(Int64(c.hitsDelta)), .int(c.clearInitialCheck ? 1 : 0), .int(c.id),
          ])
        if sqlite3_changes(db) == 0 { throw RowGone() }
        var inserted = 0
        for input in c.records {
          let persist = PersistencePolicy.shouldPersist(
            source: input.source, sample: input.sample, requestedPersist: input.requestedPersist, enabled: enabled,
            config: config)
          if !persist || config.maxDaysToPersist == 0 { continue }
          guard input.payloadJson != nil || input.renderError != nil else { throw TrackingDatabaseError.invalidRecord }
          if case .inserted = try insertRecordLocked(input, config: config, nowMs: nowMs) { inserted += 1 }
        }
        return GeofenceCommitResult(committed: true, inserted: inserted)
      }
    } catch is RowGone {
      return GeofenceCommitResult(committed: false, inserted: 0)
    }
  }

  /// Insert, drop points outside the 30-minute window or in the future, keep the newest 500; one transaction.
  public func appendPath(_ fix: TFix, monotonicMs: Int64, nowMs: Int64) throws {
    lock.lock()
    defer { lock.unlock() }
    try immediateTransactionLocked {
      try runLocked(
        "INSERT INTO geofence_path(latitude, longitude, accuracy, recorded_at, monotonic_ms) VALUES(?,?,?,?,?)",
        [.double(fix.lat), .double(fix.lon), .double(fix.accuracy), .int(fix.timeMs), .int(monotonicMs)])
      try runLocked(
        "DELETE FROM geofence_path WHERE recorded_at < ? OR recorded_at > ?",
        [.int(nowMs - PathEvidence.windowMs), .int(nowMs)])
      try runLocked(
        """
        DELETE FROM geofence_path WHERE id NOT IN (
          SELECT id FROM geofence_path ORDER BY recorded_at DESC, id DESC LIMIT ?
        )
        """,
        [.int(Int64(PathEvidence.maxPoints))])
    }
  }

  public func pathPoints() throws -> [TFix] {
    lock.lock()
    defer { lock.unlock() }
    let stmt = try prepareLocked(
      "SELECT latitude, longitude, accuracy, recorded_at FROM geofence_path ORDER BY recorded_at, id", [])
    defer { sqlite3_finalize(stmt) }
    var out: [TFix] = []
    while true {
      let rc = sqlite3_step(stmt)
      if rc == SQLITE_DONE { break }
      guard rc == SQLITE_ROW else { throw TrackingDatabaseError.storage("path select step failed") }
      out.append(
        TFix(
          lat: sqlite3_column_double(stmt, 0), lon: sqlite3_column_double(stmt, 1),
          accuracy: sqlite3_column_double(stmt, 2), timeMs: sqlite3_column_int64(stmt, 3)))
    }
    return out
  }
}
