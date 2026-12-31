import CryptoKit
import Foundation
import SQLite3

/// The location details that are encrypted. Times are milliseconds.
public struct LocationDetails: Equatable {
  public var latitude: Double
  public var longitude: Double
  public var accuracyM: Double
  /// Recorded time on the protected clock.
  public var recordedAtMs: Int64
  /// Recorded time on the phone's wall clock.
  public var wallTimeMs: Int64

  public init(
    latitude: Double, longitude: Double, accuracyM: Double, recordedAtMs: Int64, wallTimeMs: Int64
  ) {
    self.latitude = latitude
    self.longitude = longitude
    self.accuracyM = accuracyM
    self.recordedAtMs = recordedAtMs
    self.wallTimeMs = wallTimeMs
  }
}

public struct StoredLocation: Equatable {
  public var id: String
  public var owner: String
  public var journeyId: String
  public var savedAtMs: Int64
  public var uploadStatus: String
  public var details: LocationDetails
}

public enum LocationStoreError: Error, Equatable {
  /// The journey's key is missing or unreadable. Nothing was saved. The core turns this into a gap.
  case keyTemporarilyUnavailable
  case keyLost
  case storage
  /// A saved row failed authentication or decoding.
  case unreadable
}

/// Encrypted location store: SQLite (WAL, synchronous FULL) in a folder excluded from backup.
/// Only the location details are encrypted (AES-GCM, per-journey key, bound to the row's ids).
public final class LocationStore {
  public let directory: URL
  private let keyFor: (String) throws -> SymmetricKey
  private var db: OpaquePointer?
  private let lock = NSLock()
  private var filesMarked = false
  /// True when the last pass set backup exclusion and file protection on every file without error.
  /// (The simulator does not report file protection back, so tests check this, and read the
  /// attribute only where the platform returns one.)
  public private(set) var protectionApplied = false

  private var dbURL: URL { directory.appendingPathComponent("locations.sqlite") }

  /// Library/Application Support/WiseTracker, created on first use.
  public static func defaultDirectory() throws -> URL {
    let base = try FileManager.default.url(
      for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
    return base.appendingPathComponent("WiseTracker", isDirectory: true)
  }

  public convenience init(directory: URL, keys: JourneyKeys) throws {
    try self.init(directory: directory, keyFor: { try keys.key(journeyId: $0) })
  }

  /// Key lookup is injectable for tests only.
  init(directory: URL, keyFor: @escaping (String) throws -> SymmetricKey) throws {
    self.directory = directory
    self.keyFor = keyFor
    try FileManager.default.createDirectory(
      at: directory, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
    try Self.exclude(directory)
    guard sqlite3_open_v2(dbURL.path, &db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX, nil) == SQLITE_OK
    else {
      sqlite3_close(db)
      throw LocationStoreError.storage
    }
    sqlite3_busy_timeout(db, 5000)
    do {
      try exec("PRAGMA journal_mode=WAL")
      try exec("PRAGMA synchronous=FULL")
      // On Apple platforms a plain fsync does not force the disk cache; F_FULLFSYNC does.
      try exec("PRAGMA fullfsync=ON")
      try exec(
        """
        CREATE TABLE IF NOT EXISTS locations(
          seq INTEGER PRIMARY KEY AUTOINCREMENT,
          id TEXT NOT NULL UNIQUE,
          owner TEXT NOT NULL,
          journey_id TEXT NOT NULL,
          saved_at_ms INTEGER NOT NULL,
          upload_status TEXT NOT NULL DEFAULT 'pending',
          details BLOB NOT NULL)
        """)
      try exec("CREATE INDEX IF NOT EXISTS locations_owner_journey ON locations(owner, journey_id, seq)")
    } catch {
      sqlite3_close(db)
      throw error
    }
    markFiles()
  }

  deinit { sqlite3_close(db) }

  /// The database file and SQLite's extra files that exist now.
  public var databaseFiles: [URL] {
    ["", "-wal", "-shm"].map { URL(fileURLWithPath: dbURL.path + $0) }
      .filter { FileManager.default.fileExists(atPath: $0.path) }
  }

  /// Encrypts and saves one location. It is durable (committed, synced) when this returns.
  public func save(owner: String, journeyId: String, details: LocationDetails, savedAtMs: Int64) throws -> String {
    let key = try keyFor(journeyId)
    let id = UUID().uuidString
    let sealed: Data
    do {
      let box = try AES.GCM.seal(
        Self.encode(details), using: key, authenticating: Self.aad(id: id, owner: owner, journeyId: journeyId))
      guard let combined = box.combined else { throw LocationStoreError.storage }
      sealed = combined
    } catch {
      throw LocationStoreError.storage
    }
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard
      sqlite3_prepare_v2(
        db,
        "INSERT INTO locations(id, owner, journey_id, saved_at_ms, details) VALUES(?,?,?,?,?)", -1, &stmt,
        nil) == SQLITE_OK
    else { throw LocationStoreError.storage }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, id, -1, transient)
    sqlite3_bind_text(stmt, 2, owner, -1, transient)
    sqlite3_bind_text(stmt, 3, journeyId, -1, transient)
    sqlite3_bind_int64(stmt, 4, savedAtMs)
    _ = sealed.withUnsafeBytes { sqlite3_bind_blob(stmt, 5, $0.baseAddress, Int32(sealed.count), transient) }
    guard sqlite3_step(stmt) == SQLITE_DONE else { throw LocationStoreError.storage }
    if !filesMarked { markFiles() }
    return id
  }

  /// How many locations this journey has saved. 0 if the database can't be read. Needs no key.
  public func count(owner: String, journeyId: String) -> Int {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard
      sqlite3_prepare_v2(
        db, "SELECT COUNT(*) FROM locations WHERE owner=? AND journey_id=?", -1, &stmt, nil) == SQLITE_OK
    else { return 0 }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, owner, -1, transient)
    sqlite3_bind_text(stmt, 2, journeyId, -1, transient)
    return sqlite3_step(stmt) == SQLITE_ROW ? Int(sqlite3_column_int64(stmt, 0)) : 0
  }

  /// The journey's locations in the order saved. Fails as a whole if the key is gone.
  public func read(owner: String, journeyId: String) throws -> [StoredLocation] {
    let key = try keyFor(journeyId)
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard
      sqlite3_prepare_v2(
        db,
        "SELECT id, saved_at_ms, upload_status, details FROM locations WHERE owner=? AND journey_id=? ORDER BY seq",
        -1, &stmt, nil) == SQLITE_OK
    else { throw LocationStoreError.storage }
    defer { sqlite3_finalize(stmt) }
    let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
    sqlite3_bind_text(stmt, 1, owner, -1, transient)
    sqlite3_bind_text(stmt, 2, journeyId, -1, transient)
    var out: [StoredLocation] = []
    while true {
      let rc = sqlite3_step(stmt)
      if rc == SQLITE_DONE { break }
      guard rc == SQLITE_ROW else { throw LocationStoreError.storage }
      let id = String(cString: sqlite3_column_text(stmt, 0))
      let blob = Data(
        bytes: sqlite3_column_blob(stmt, 3) ?? UnsafeRawPointer(bitPattern: 1)!,
        count: Int(sqlite3_column_bytes(stmt, 3)))
      guard let box = try? AES.GCM.SealedBox(combined: blob),
        let plain = try? AES.GCM.open(box, using: key, authenticating: Self.aad(id: id, owner: owner, journeyId: journeyId)),
        let details = Self.decode(plain)
      else { throw LocationStoreError.unreadable }
      out.append(
        StoredLocation(
          id: id, owner: owner, journeyId: journeyId, savedAtMs: sqlite3_column_int64(stmt, 1),
          uploadStatus: String(cString: sqlite3_column_text(stmt, 2)), details: details))
    }
    return out
  }

  /// Pure mapping of a Keychain status to a store error.
  /// errSecInteractionNotAllowed (-25308) means the device is locked before its first unlock: the
  /// key exists and will be readable later, so the caller records a gap and retries. Not found, or
  /// data that is not a 32-byte key, means the key is gone for good. Anything else is treated as
  /// temporary, because destroying or giving up on a key that may still be there is the worse error.
  static func classifyKeychain(status: OSStatus) -> LocationStoreError {
    switch status {
    case errSecInteractionNotAllowed: return .keyTemporarilyUnavailable
    case errSecItemNotFound, errSecDecode: return .keyLost
    default: return .keyTemporarilyUnavailable
    }
  }

  /// Reads an integer PRAGMA value from the open connection (tests).
  func pragmaInt(_ name: String) -> Int {
    lock.lock()
    defer { lock.unlock() }
    var stmt: OpaquePointer?
    guard sqlite3_prepare_v2(db, "PRAGMA \(name)", -1, &stmt, nil) == SQLITE_OK else { return -1 }
    defer { sqlite3_finalize(stmt) }
    return sqlite3_step(stmt) == SQLITE_ROW ? Int(sqlite3_column_int64(stmt, 0)) : -1
  }

  // MARK: - Internals

  private func exec(_ sql: String) throws {
    var err: UnsafeMutablePointer<CChar>?
    guard sqlite3_exec(db, sql, nil, nil, &err) == SQLITE_OK else {
      sqlite3_free(err)
      throw LocationStoreError.storage
    }
  }

  /// Binds each encrypted row to its owner, journey and ID, so a row moved or relabelled in the
  /// database fails authentication instead of reading as someone else's.
  private static func aad(id: String, owner: String, journeyId: String) -> Data {
    Data("\(owner)|\(journeyId)|\(id)".utf8)
  }

  /// 40 bytes: latitude, longitude, accuracy (IEEE bits), recorded and wall times, big endian.
  private static func encode(_ d: LocationDetails) -> Data {
    var out = Data()
    for v in [d.latitude.bitPattern, d.longitude.bitPattern, d.accuracyM.bitPattern,
      UInt64(bitPattern: d.recordedAtMs), UInt64(bitPattern: d.wallTimeMs)]
    {
      withUnsafeBytes(of: v.bigEndian) { out.append(contentsOf: $0) }
    }
    return out
  }

  private static func decode(_ data: Data) -> LocationDetails? {
    guard data.count == 40 else { return nil }
    func word(_ i: Int) -> UInt64 {
      data.subdata(in: (i * 8)..<(i * 8 + 8)).reduce(0) { ($0 << 8) | UInt64($1) }
    }
    return LocationDetails(
      latitude: Double(bitPattern: word(0)), longitude: Double(bitPattern: word(1)),
      accuracyM: Double(bitPattern: word(2)), recordedAtMs: Int64(bitPattern: word(3)),
      wallTimeMs: Int64(bitPattern: word(4)))
  }

  private static func exclude(_ url: URL) throws {
    var u = url
    var v = URLResourceValues()
    v.isExcludedFromBackup = true
    try u.setResourceValues(v)
  }

  /// Marks the folder and the database files (including -wal and -shm) as excluded from backup and
  /// protected until first unlock. Retried until all three files exist.
  private func markFiles() {
    let files = databaseFiles
    var allOk = true
    for f in files + [directory] {
      do {
        try Self.exclude(f)
        try FileManager.default.setAttributes(
          [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
          ofItemAtPath: f.path)
      } catch { allOk = false }
    }
    filesMarked = files.count >= 3
    protectionApplied = allOk && filesMarked
  }
}
