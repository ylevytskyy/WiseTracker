import Foundation
import XCTest

/// The engine logger on the real logs.db: rows arrive redacted, the file keeps its protection and backup exclusion,
/// and the retention prunes old rows.
final class EngineLogStoreTests: XCTestCase {
  private var dir: URL!

  override func setUpWithError() throws {
    dir = FileManager.default.temporaryDirectory.appendingPathComponent("wt-log-\(UUID().uuidString)", isDirectory: true)
  }

  override func tearDownWithError() throws {
    try? FileManager.default.removeItem(at: dir)
  }

  func testLinesReachLogsDbRedactedWithProtectionAndBackupExclusionKept() throws {
    let db = try LogsDatabase(directory: dir)
    let queue = BoundedLogQueue(store: db, capacity: 100)
    let logger = EngineLogger(queue: queue)
    logger.level = .info
    logger.log(.info, "motion", "stationary->tracking reason=regionExit")
    logger.log(.info, "sync", "send Authorization: Bearer abc123def456ghi")
    logger.log(.debug, "fix", "hidden")
    logger.flush()

    let rows = try db.query()
    XCTAssertEqual(rows.map(\.tag), ["motion", "sync"])
    XCTAssertEqual(rows.map(\.message), ["stationary->tracking reason=regionExit", "send Authorization: [redacted]"])
    XCTAssertEqual(rows.map(\.level), [3, 3])
    XCTAssertTrue(db.protectionApplied)
    let excluded = try db.dbURL.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup
    XCTAssertEqual(excluded, true)
  }

  func testThePersistedLevelFileIsExcludedFromBackupAndProtectedLikeLogsDb() throws {
    let levelStore = LogLevelStore(directory: { self.dir })
    levelStore.save(LogLevelStore.Saved(level: .debug, maxDays: 4))
    XCTAssertEqual(levelStore.load(), LogLevelStore.Saved(level: .debug, maxDays: 4))
    let url = dir.appendingPathComponent(LogLevelStore.fileName)
    XCTAssertEqual(try url.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup, true)
    // The simulator does not report the protection class back; the store reports that it set it, as LogsDatabase does.
    XCTAssertTrue(levelStore.protectionApplied)
    levelStore.save(nil)
    XCTAssertNil(levelStore.load())
  }

  func testALogsDbThatOpensLaterIsUsedByALazyStoreOnALaterWrite() throws {
    var directory: URL?
    let lazy = LazyLogStore(retryIntervalMs: 0) { directory.flatMap { try? LogsDatabase(directory: $0) } }
    let queue = BoundedLogQueue(store: lazy, capacity: 10)
    queue.enqueue(.info, tag: "t", message: "lost")
    queue.flush()
    directory = dir
    queue.enqueue(.info, tag: "t", message: "kept")
    queue.flush()
    XCTAssertEqual(try LogsDatabase(directory: dir).query().map(\.message), ["kept"])
  }

  func testTheRetentionPrunesRowsOlderThanLogMaxDays() throws {
    let db = try LogsDatabase(directory: dir)
    let now: Int64 = 1_700_000_000_000
    try db.append(createdAtMs: now - 5 * LogsDatabase.msPerDay, level: 3, tag: "old", message: "old row")
    try db.append(createdAtMs: now - 1 * LogsDatabase.msPerDay, level: 3, tag: "new", message: "new row")
    let queue = BoundedLogQueue(store: db, capacity: 10, clock: { now })
    queue.setRetention(maxDays: 3)
    queue.flush()
    XCTAssertEqual(try db.query().map(\.tag), ["new"])
  }
}
