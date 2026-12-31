import Foundation
import SQLite3

/// The journey record, in its own SQLite file next to the location database (same folder, so the
/// same backup exclusion and protection class). One row: the journey that exists on this phone.
/// Unencrypted by design: ids, times and status only, never a location. Also reserves the space
/// the end needs: a 64 KiB file that saving an ending or ended record gives back first.
/// Opens lazily and never overwrites a file it can't read.
public final class JourneyStateStore: JourneyStore, SpaceCheck {
  static let reserveBytes = 65_536
  public let directory: URL
  private var db: OpaquePointer?
  private let lock = NSLock()
  private var filesMarked = false

  private var dbURL: URL { directory.appendingPathComponent("journey.sqlite") }
  private var reserveURL: URL { directory.appendingPathComponent("end-reserve.bin") }

  public init(directory: URL) { self.directory = directory }

  deinit { sqlite3_close(db) }

  // MARK: JourneyStore

  public func save(_ record: JourneyRecord) throws {
    lock.lock()
    defer { lock.unlock() }
    try openLocked()
    // The end must never fail for lack of space: use the reserve first.
    if record.status == .ending || record.status == .ended {
      try? FileManager.default.removeItem(at: reserveURL)
    }
    let data: Data
    do {
      data = try JSONSerialization.data(withJSONObject: Self.encode(record), options: [.sortedKeys])
    } catch { throw PortFailure() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "INSERT OR REPLACE INTO journey(slot, json) VALUES(0, ?)", -1, &stmt, nil) == SQLITE_OK
    else { throw PortFailure() }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    _ = data.withUnsafeBytes { sqlite3_bind_blob(stmt, 1, $0.baseAddress, Int32(data.count), transient) }
    guard sqlite3_step(stmt) == SQLITE_DONE else { throw PortFailure() }
    if !filesMarked { markFiles() }
  }

  public func load() throws -> JourneyRecord? {
    lock.lock()
    defer { lock.unlock() }
    try openLocked()
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "SELECT json FROM journey WHERE slot=0", -1, &stmt, nil) == SQLITE_OK
    else { throw PortFailure() }
    defer { sqlite3_finalize(stmt) }
    let rc = sqlite3_step(stmt)
    if rc == SQLITE_DONE { return nil }
    guard rc == SQLITE_ROW else { throw PortFailure() }
    let data = Data(
      bytes: sqlite3_column_blob(stmt, 0) ?? UnsafeRawPointer(bitPattern: 1)!,
      count: Int(sqlite3_column_bytes(stmt, 0)))
    guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let record = Self.decode(obj)
    else { throw PortFailure() }
    return record
  }

  public func clear() throws {
    lock.lock()
    defer { lock.unlock() }
    try openLocked()
    guard sqlite3_exec(db, "DELETE FROM journey", nil, nil, nil) == SQLITE_OK else { throw PortFailure() }
  }

  // MARK: SpaceCheck

  public func endSpaceReserved() -> Bool {
    lock.lock()
    defer { lock.unlock() }
    do {
      try ensureDirectory()
      if let size = try? FileManager.default.attributesOfItem(atPath: reserveURL.path)[.size] as? Int,
        size >= Self.reserveBytes
      { return true }
      var bytes = [UInt8](repeating: 0, count: Self.reserveBytes)
      guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else { return false }
      guard FileManager.default.createFile(atPath: reserveURL.path, contents: nil) else { return false }
      let handle = try FileHandle(forWritingTo: reserveURL)
      defer { try? handle.close() }
      try handle.write(contentsOf: Data(bytes))
      try handle.synchronize()
      try Self.mark(reserveURL)
      return true
    } catch {
      return false
    }
  }

  // MARK: Internals

  private func ensureDirectory() throws {
    try FileManager.default.createDirectory(
      at: directory, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
    try Self.mark(directory)
  }

  private func openLocked() throws {
    if db != nil { return }
    try ensureDirectory()
    var handle: OpaquePointer?
    guard
      sqlite3_open_v2(dbURL.path, &handle, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nil)
        == SQLITE_OK
    else {
      sqlite3_close(handle)
      throw PortFailure()
    }
    sqlite3_busy_timeout(handle, 5000)
    for sql in [
      "PRAGMA journal_mode=WAL", "PRAGMA synchronous=FULL", "PRAGMA fullfsync=ON",
      "CREATE TABLE IF NOT EXISTS journey(slot INTEGER PRIMARY KEY CHECK(slot = 0), json BLOB NOT NULL)",
    ] {
      var err: UnsafeMutablePointer<CChar>?
      guard sqlite3_exec(handle, sql, nil, nil, &err) == SQLITE_OK else {
        sqlite3_free(err)
        sqlite3_close(handle)
        throw PortFailure()
      }
    }
    db = handle
    markFiles()
  }

  /// Backup exclusion and protection until first unlock, on the folder and each database file.
  private func markFiles() {
    let files = ["", "-wal", "-shm"].map { URL(fileURLWithPath: dbURL.path + $0) }
      .filter { FileManager.default.fileExists(atPath: $0.path) }
    for f in files + [directory] { try? Self.mark(f) }
    filesMarked = files.count >= 3
  }

  private static func mark(_ url: URL) throws {
    var u = url
    var v = URLResourceValues()
    v.isExcludedFromBackup = true
    try u.setResourceValues(v)
    try FileManager.default.setAttributes(
      [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication], ofItemAtPath: url.path)
  }

  private static func encode(_ r: JourneyRecord) -> [String: Any] {
    var o: [String: Any] = [
      "id": r.id, "owner": r.owner, "timeLimitMs": r.timeLimitMs, "maxLimitMs": r.maxLimitMs,
      "timeSource": r.timeSource, "access": r.access.rawValue, "status": r.status.rawValue,
      "needsResume": r.needsResume, "startedAtMs": r.startedAtMs, "deadlineMs": r.deadlineMs,
      "stopPending": r.stopPending, "continuePending": r.continuePending,
      "gaps": r.gaps.map { g -> [String: Any] in
        var m: [String: Any] = ["fromMs": g.fromMs, "reason": g.reason.rawValue]
        if let t = g.toMs { m["toMs"] = t }
        return m
      },
    ]
    if let v = r.mode { o["mode"] = v.rawValue }
    if let v = r.pauseReason { o["pauseReason"] = v.rawValue }
    if let v = r.lastLocationAtMs { o["lastLocationAtMs"] = v }
    if let v = r.endReason { o["endReason"] = v.rawValue }
    return o
  }

  private static func decode(_ o: [String: Any]) -> JourneyRecord? {
    func i64(_ k: String) -> Int64? { (o[k] as? NSNumber)?.int64Value }
    guard let id = o["id"] as? String, let owner = o["owner"] as? String,
      let limit = i64("timeLimitMs"), let maxLimit = i64("maxLimitMs"),
      let source = o["timeSource"] as? String,
      let access = (o["access"] as? String).flatMap(AccessLevel.init(rawValue:)),
      let status = (o["status"] as? String).flatMap(Status.init(rawValue:)),
      let needs = o["needsResume"] as? Bool, let started = i64("startedAtMs"),
      let deadline = i64("deadlineMs"), let rawGaps = o["gaps"] as? [[String: Any]]
    else { return nil }
    var gaps: [Gap] = []
    for g in rawGaps {
      guard let from = (g["fromMs"] as? NSNumber)?.int64Value,
        let reason = (g["reason"] as? String).flatMap(Reason.init(rawValue:))
      else { return nil }
      gaps.append(Gap(fromMs: from, toMs: (g["toMs"] as? NSNumber)?.int64Value, reason: reason))
    }
    var r = JourneyRecord(
      id: id, owner: owner, timeLimitMs: limit, maxLimitMs: maxLimit, timeSource: source,
      access: access, status: status, mode: (o["mode"] as? String).flatMap(Mode.init(rawValue:)),
      pauseReason: (o["pauseReason"] as? String).flatMap(Reason.init(rawValue:)), needsResume: needs,
      startedAtMs: started, deadlineMs: deadline, lastLocationAtMs: i64("lastLocationAtMs"), gaps: gaps,
      endReason: (o["endReason"] as? String).flatMap(EndReason.init(rawValue:)))
    r.stopPending = (o["stopPending"] as? Bool) ?? false
    r.continuePending = (o["continuePending"] as? Bool) ?? false
    return r
  }
}
