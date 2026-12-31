import CryptoKit
import Security
import SQLite3
import XCTest

final class LocationStoreTests: XCTestCase {
  var dir: URL!
  var keys: JourneyKeys!
  var service: String!

  // Distinctive values so a byte search cannot match by accident.
  let lat = 37.774929471
  let lon = -122.419418256
  let acc = 4.3125
  let rec: Int64 = 1_732_000_123_456
  let wall: Int64 = 1_732_999_888_777

  override func setUpWithError() throws {
    service = "wisetracker.test." + UUID().uuidString
    dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    keys = JourneyKeys(service: service)
  }

  override func tearDownWithError() throws {
    for id in ["j1", "j2"] { try? keys.destroyKey(journeyId: id) }
    try? FileManager.default.removeItem(at: dir)
  }

  func details() -> LocationDetails {
    LocationDetails(latitude: lat, longitude: lon, accuracyM: acc, recordedAtMs: rec, wallTimeMs: wall)
  }

  func allBytes(_ store: LocationStore) throws -> Data {
    var all = Data()
    for f in store.databaseFiles { all.append(try Data(contentsOf: f)) }
    return all
  }

  func bytes<T>(_ v: T) -> Data { withUnsafeBytes(of: v) { Data($0) } }

  func contains(_ hay: Data, _ needle: Data) -> Bool { hay.range(of: needle) != nil }

  func testSavedLocationReadsBackWithTheSameValues() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    let id = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 55)
    let got = try store.read(owner: "u1", journeyId: "j1")
    XCTAssertEqual(got.count, 1)
    XCTAssertEqual(got[0].id, id)
    XCTAssertEqual(got[0].owner, "u1")
    XCTAssertEqual(got[0].journeyId, "j1")
    XCTAssertEqual(got[0].savedAtMs, 55)
    XCTAssertEqual(got[0].uploadStatus, "pending")
    XCTAssertEqual(got[0].details, details())
  }

  func testEachSaveReturnsADifferentId() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    let a = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    let b = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 2)
    XCTAssertNotEqual(a, b)
    XCTAssertEqual(try store.read(owner: "u1", journeyId: "j1").map { $0.id }, [a, b])
  }

  func testDatabaseFilesDoNotContainTheLocationInReadableForm() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 55)
    let raw = try allBytes(store)
    XCTAssertGreaterThan(raw.count, 4096, "the files must exist and hold the row")
    XCTAssertTrue(contains(raw, Data("j1".utf8)), "unencrypted journey id is expected")
    for text in ["37.774929", "122.419418", "4.3125", "1732000123456", "1732999888777"] {
      XCTAssertFalse(contains(raw, Data(text.utf8)), text)
    }
    for d in [lat, lon, acc] {
      XCTAssertFalse(contains(raw, bytes(d)))
      XCTAssertFalse(contains(raw, bytes(d.bitPattern.bigEndian)))
    }
    for n in [rec, wall] {
      XCTAssertFalse(contains(raw, bytes(n)))
      XCTAssertFalse(contains(raw, bytes(n.bigEndian)))
    }
  }

  func testByteSearchFindsPlaintextThatIsThere() throws {
    // Guards the test above against a search that can never match.
    let hay = Data("xx37.774929471yy".utf8) + bytes(lat) + bytes(rec.bigEndian)
    XCTAssertTrue(contains(hay, Data("37.774929".utf8)))
    XCTAssertTrue(contains(hay, bytes(lat)))
    XCTAssertTrue(contains(hay, bytes(rec.bigEndian)))
  }

  func testSaveWithoutAKeyFailsAndStoresNothing() throws {
    let store = try LocationStore(directory: dir, keys: keys)
    XCTAssertThrowsError(try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)) {
      XCTAssertEqual($0 as? LocationStoreError, .keyLost)
    }
    try keys.createKey(journeyId: "j1")
    XCTAssertEqual(try store.read(owner: "u1", journeyId: "j1").count, 0)
    let raw = try allBytes(store)
    XCTAssertFalse(contains(raw, bytes(lat)))
  }

  func testReadAfterTheKeyIsDestroyedFailsAndShowsNothing() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    try keys.destroyKey(journeyId: "j1")
    XCTAssertThrowsError(try store.read(owner: "u1", journeyId: "j1")) {
      XCTAssertEqual($0 as? LocationStoreError, .keyLost)
    }
  }

  func testAnotherJourneysKeyCannotReadTheRow() throws {
    try keys.createKey(journeyId: "j1")
    try keys.createKey(journeyId: "j2")
    let store = try LocationStore(directory: dir, keys: keys)
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    _ = try store.save(owner: "u1", journeyId: "j2", details: details(), savedAtMs: 2)
    XCTAssertEqual(try store.read(owner: "u1", journeyId: "j1").count, 1)
    XCTAssertEqual(try store.read(owner: "u1", journeyId: "j2").count, 1)
  }

  func testANewInstanceOverTheSameFolderReturnsTheSameData() throws {
    try keys.createKey(journeyId: "j1")
    var first: LocationStore? = try LocationStore(directory: dir, keys: keys)
    let id = try first!.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 9)
    // Saved before returning: a second connection sees it while the first is still open.
    let second = try LocationStore(directory: dir, keys: JourneyKeys(service: service))
    XCTAssertEqual(try second.read(owner: "u1", journeyId: "j1").map { $0.id }, [id])
    first = nil
    let third = try LocationStore(directory: dir, keys: JourneyKeys(service: service))
    let got = try third.read(owner: "u1", journeyId: "j1")
    XCTAssertEqual(got.map { $0.id }, [id])
    XCTAssertEqual(got[0].details, details())
  }

  func testFolderAndDatabaseFilesAreExcludedFromBackupAndProtected() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    XCTAssertGreaterThanOrEqual(store.databaseFiles.count, 3)
    for url in [store.directory] + store.databaseFiles {
      XCTAssertTrue(FileManager.default.fileExists(atPath: url.path), url.lastPathComponent)
      let v = try url.resourceValues(forKeys: [.isExcludedFromBackupKey])
      XCTAssertEqual(v.isExcludedFromBackup, true, url.lastPathComponent)
    }
    XCTAssertTrue(store.protectionApplied)
    for url in store.databaseFiles {
      // The simulator reports no protection class; a device does.
      let a = try FileManager.default.attributesOfItem(atPath: url.path)
      if let p = a[.protectionKey] as? FileProtectionType {
        XCTAssertEqual(p, .completeUntilFirstUserAuthentication, url.lastPathComponent)
      }
    }
  }

  func testWalAndShmFilesAreExcludedFromBackupRightAfterOpen() throws {
    let store = try LocationStore(directory: dir, keys: keys)  // no save yet
    let names = store.databaseFiles.map { $0.lastPathComponent }.sorted()
    XCTAssertEqual(names, ["locations.sqlite", "locations.sqlite-shm", "locations.sqlite-wal"])
    for url in store.databaseFiles {
      XCTAssertEqual(
        try url.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true,
        url.lastPathComponent)
    }
  }

  func testKeyIsAfterFirstUnlockThisDeviceOnlyAndNotSynchronized() throws {
    try keys.createKey(journeyId: "j1")
    let a = try keys.keychainAttributes(journeyId: "j1")
    XCTAssertEqual(a.accessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    XCTAssertFalse(a.synchronizable)
  }

  func testDestroyingAKeyTwiceIsFine() throws {
    try keys.createKey(journeyId: "j1")
    try keys.destroyKey(journeyId: "j1")
    XCTAssertNoThrow(try keys.destroyKey(journeyId: "j1"))
  }
  // MARK: - Owner, binding, error classes, pragmas

  /// Opens the store's database directly to change a stored row, as an attacker or a bug could.
  func tamper(_ sql: String) throws {
    var h: OpaquePointer?
    XCTAssertEqual(sqlite3_open(dir.appendingPathComponent("locations.sqlite").path, &h), SQLITE_OK)
    defer { sqlite3_close(h) }
    XCTAssertEqual(sqlite3_exec(h, sql, nil, nil, nil), SQLITE_OK, sql)
  }

  func testAnotherOwnerReadsNothing() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    XCTAssertEqual(try store.read(owner: "u2", journeyId: "j1").count, 0)
    XCTAssertEqual(try store.read(owner: "u1", journeyId: "j1").count, 1)
  }

  func testRowMovedToAnotherJourneyWithTheSameKeyIsUnreadable() throws {
    let shared = SymmetricKey(size: .bits256)
    let store = try LocationStore(directory: dir, keyFor: { _ in shared })
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    try tamper("UPDATE locations SET journey_id='j2'")
    XCTAssertThrowsError(try store.read(owner: "u1", journeyId: "j2")) {
      XCTAssertEqual($0 as? LocationStoreError, .unreadable)
    }
  }

  func testRowMovedToAnotherJourneyIsUnreadableWithThatJourneysKey() throws {
    try keys.createKey(journeyId: "j1")
    try keys.createKey(journeyId: "j2")
    let store = try LocationStore(directory: dir, keys: keys)
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    try tamper("UPDATE locations SET journey_id='j2'")
    XCTAssertThrowsError(try store.read(owner: "u1", journeyId: "j2")) {
      XCTAssertEqual($0 as? LocationStoreError, .unreadable)
    }
  }

  func testRowWithASwappedIdIsUnreadable() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    try tamper("UPDATE locations SET id='00000000-0000-0000-0000-000000000000'")
    XCTAssertThrowsError(try store.read(owner: "u1", journeyId: "j1")) {
      XCTAssertEqual($0 as? LocationStoreError, .unreadable)
    }
  }

  func testRowWithASwappedOwnerIsUnreadable() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    try tamper("UPDATE locations SET owner='u2'")
    XCTAssertThrowsError(try store.read(owner: "u2", journeyId: "j1")) {
      XCTAssertEqual($0 as? LocationStoreError, .unreadable)
    }
  }

  func testCorruptedCiphertextFailsTheTagAndIsUnreadable() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    _ = try store.save(owner: "u1", journeyId: "j1", details: details(), savedAtMs: 1)
    try tamper("UPDATE locations SET details = zeroblob(length(details))")
    XCTAssertThrowsError(try store.read(owner: "u1", journeyId: "j1")) {
      XCTAssertEqual($0 as? LocationStoreError, .unreadable)
    }
  }

  func testKeychainStatusesAreClassified() {
    // Locked before first unlock: try again later. Not found: gone for good.
    XCTAssertEqual(LocationStore.classifyKeychain(status: -25308), .keyTemporarilyUnavailable)
    XCTAssertEqual(LocationStore.classifyKeychain(status: errSecInteractionNotAllowed), .keyTemporarilyUnavailable)
    XCTAssertEqual(LocationStore.classifyKeychain(status: errSecItemNotFound), .keyLost)
    XCTAssertEqual(LocationStore.classifyKeychain(status: errSecDecode), .keyLost)
  }

  func testMissingKeyIsLostNotTemporary() throws {
    let store = try LocationStore(directory: dir, keys: keys)
    XCTAssertThrowsError(try keys.key(journeyId: "none")) {
      XCTAssertEqual($0 as? LocationStoreError, .keyLost)
    }
    XCTAssertThrowsError(try store.read(owner: "u1", journeyId: "none")) {
      XCTAssertEqual($0 as? LocationStoreError, .keyLost)
    }
  }

  func testDatabaseSyncsFullyToDisk() throws {
    let store = try LocationStore(directory: dir, keys: keys)
    XCTAssertEqual(store.pragmaInt("synchronous"), 2)  // FULL
    XCTAssertEqual(store.pragmaInt("fullfsync"), 1)
  }
}
