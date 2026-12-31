import Foundation
import SQLite3

/// Separate SQLite database (`logs.db`) for diagnostic logging so heavy logging never blocks
/// `tracking.db` location writes. WAL mode, 5 s busy timeout, backup exclusion, and
/// `completeUntilFirstUserAuthentication` file protection.
public final class LogsDatabase {
  public static let msPerDay: Int64 = 86_400_000

  public let directory: URL
  private var db: OpaquePointer?
  private let lock = NSLock()
  private var filesMarked = false
  public private(set) var protectionApplied = false

  public var dbURL: URL { directory.appendingPathComponent("logs.db") }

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
      throw TrackingDatabaseError.storage("open logs.db failed")
    }
    sqlite3_busy_timeout(db, 5000)

    do {
      try exec("PRAGMA journal_mode=WAL")
      try exec("PRAGMA synchronous=NORMAL")
      try exec(
        """
        CREATE TABLE IF NOT EXISTS log (
          id          INTEGER PRIMARY KEY AUTOINCREMENT,
          created_at  INTEGER NOT NULL,
          level       INTEGER NOT NULL,
          tag         TEXT,
          message     TEXT NOT NULL
        )
        """)
      try exec("CREATE INDEX IF NOT EXISTS log_time ON log (created_at, id)")
      try exec("CREATE INDEX IF NOT EXISTS log_level ON log (level, created_at)")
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

  @discardableResult
  public func append(createdAtMs: Int64, level: Int, tag: String?, message: String) throws -> Int64 {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard
      sqlite3_prepare_v2(
        db, "INSERT INTO log(created_at, level, tag, message) VALUES(?,?,?,?)", -1, &stmt, nil)
        == SQLITE_OK
    else { throw TrackingDatabaseError.storage("append log prepare failed") }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_int64(stmt, 1, createdAtMs)
    sqlite3_bind_int64(stmt, 2, Int64(level))
    if let tag {
      sqlite3_bind_text(stmt, 3, tag, -1, transient)
    } else {
      sqlite3_bind_null(stmt, 3)
    }
    sqlite3_bind_text(stmt, 4, message, -1, transient)
    guard sqlite3_step(stmt) == SQLITE_DONE else {
      throw TrackingDatabaseError.storage("append log step failed")
    }
    if !filesMarked { markFiles() }
    return sqlite3_last_insert_rowid(db)
  }

  public func query(limit: Int = 500) throws -> [StoredLogEntry] {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard
      sqlite3_prepare_v2(
        db, "SELECT id, created_at, level, tag, message FROM log ORDER BY created_at ASC, id ASC LIMIT ?",
        -1, &stmt, nil) == SQLITE_OK
    else { throw TrackingDatabaseError.storage("query logs prepare failed") }
    defer { sqlite3_finalize(stmt) }
    sqlite3_bind_int64(stmt, 1, Int64(limit))
    var out: [StoredLogEntry] = []
    while true {
      let rc = sqlite3_step(stmt)
      if rc == SQLITE_DONE { break }
      guard rc == SQLITE_ROW else { throw TrackingDatabaseError.storage("query logs step failed") }
      let tag =
        sqlite3_column_type(stmt, 3) == SQLITE_NULL
        ? nil
        : sqlite3_column_text(stmt, 3).map { String(cString: $0) }
      let msg = sqlite3_column_text(stmt, 4).map { String(cString: $0) } ?? ""
      out.append(
        StoredLogEntry(
          id: sqlite3_column_int64(stmt, 0),
          createdAtMs: sqlite3_column_int64(stmt, 1),
          level: Int(sqlite3_column_int64(stmt, 2)),
          tag: tag,
          message: msg
        ))
    }
    return out
  }

  public func prune(nowMs: Int64, maxDays: Int) throws {
    guard maxDays >= 0 else { return }
    lock.lock()
    defer { lock.unlock() }
    let cutoff = TrackingDatabase.cutoffMs(nowMs: nowMs, maxDays: maxDays)
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "DELETE FROM log WHERE created_at <= ?", -1, &stmt, nil) == SQLITE_OK else {
      throw TrackingDatabaseError.storage("prune logs prepare failed")
    }
    defer { sqlite3_finalize(stmt) }
    sqlite3_bind_int64(stmt, 1, cutoff)
    guard sqlite3_step(stmt) == SQLITE_DONE else {
      throw TrackingDatabaseError.storage("prune logs step failed")
    }
  }

  public func destroyAll() throws {
    lock.lock()
    defer { lock.unlock() }
    try exec("DELETE FROM log")
  }

  func pragmaString(_ name: String) -> String {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "PRAGMA \(name)", -1, &stmt, nil) == SQLITE_OK else { return "" }
    defer { sqlite3_finalize(stmt) }
    guard sqlite3_step(stmt) == SQLITE_ROW, let ptr = sqlite3_column_text(stmt, 0) else { return "" }
    return String(cString: ptr)
  }

  private func exec(_ sql: String) throws {
    var err: UnsafeMutablePointer<CChar>?
    guard sqlite3_exec(db, sql, nil, nil, &err) == SQLITE_OK else {
      let msg = err.map { String(cString: $0) } ?? "sqlite error"
      sqlite3_free(err)
      throw TrackingDatabaseError.storage(msg)
    }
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

/// The engine logger's writer appends and prunes through the same file protection and backup exclusion.
extension LogsDatabase: LogStore {}
