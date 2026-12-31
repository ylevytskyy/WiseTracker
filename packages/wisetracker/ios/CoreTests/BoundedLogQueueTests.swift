import XCTest

@testable import WiseTrackerCore

struct TestStoreError: Error { static let failed = TestStoreError() }

/// Keeps every appended row and every prune call in memory.
final class MemoryLogStore: LogStore, @unchecked Sendable {
  struct Row: Equatable {
    let createdAtMs: Int64
    let level: Int
    let tag: String?
    let message: String
  }

  private let lock = NSLock()
  private var storedRows: [Row] = []
  private var storedPrunes: [(nowMs: Int64, maxDays: Int)] = []
  /// Throws on the first N appends.
  var failFirstAppends = 0

  var rows: [Row] { lock.withLock { storedRows } }
  /// "tag message", the way a line reads in the log.
  var lines: [String] { rows.map { "\($0.tag ?? "") \($0.message)" } }
  var prunes: [(nowMs: Int64, maxDays: Int)] { lock.withLock { storedPrunes } }

  func append(createdAtMs: Int64, level: Int, tag: String?, message: String) throws -> Int64 {
    try lock.withLock {
      if failFirstAppends > 0 {
        failFirstAppends -= 1
        throw TestStoreError.failed
      }
      storedRows.append(Row(createdAtMs: createdAtMs, level: level, tag: tag, message: message))
      return Int64(storedRows.count)
    }
  }

  func prune(nowMs: Int64, maxDays: Int) throws {
    lock.withLock { storedPrunes.append((nowMs, maxDays)) }
  }
}

/// Blocks inside the first append until `release()`, so a test can fill the queue while the writer is stuck.
final class GateLogStore: LogStore, @unchecked Sendable {
  let inner = MemoryLogStore()
  let entered = DispatchSemaphore(value: 0)
  private let gate = DispatchSemaphore(value: 0)
  private let lock = NSLock()
  private var blocked = false

  func append(createdAtMs: Int64, level: Int, tag: String?, message: String) throws -> Int64 {
    let first = lock.withLock { () -> Bool in
      if blocked { return false }
      blocked = true
      return true
    }
    if first {
      entered.signal()
      gate.wait()
    }
    return try inner.append(createdAtMs: createdAtMs, level: level, tag: tag, message: message)
  }

  func prune(nowMs: Int64, maxDays: Int) throws { try inner.prune(nowMs: nowMs, maxDays: maxDays) }

  func release() { gate.signal() }
}

/// Takes its time over every append, so a test can tell whether a caller waited for the writer.
final class SlowLogStore: LogStore, @unchecked Sendable {
  let inner = MemoryLogStore()
  func append(createdAtMs: Int64, level: Int, tag: String?, message: String) throws -> Int64 {
    Thread.sleep(forTimeInterval: 0.2)
    return try inner.append(createdAtMs: createdAtMs, level: level, tag: tag, message: message)
  }
  func prune(nowMs: Int64, maxDays: Int) throws { try inner.prune(nowMs: nowMs, maxDays: maxDays) }
}

final class TestWallClock: @unchecked Sendable {
  private let lock = NSLock()
  private var value: Int64
  init(_ start: Int64) { value = start }
  var now: Int64 {
    get { lock.withLock { value } }
    set { lock.withLock { value = newValue } }
  }
}

final class BoundedLogQueueTests: XCTestCase {
  private func makeQueue(
    _ store: LogStore, capacity: Int = 100, clock: TestWallClock = TestWallClock(1_000),
    pruneIntervalMs: Int64 = 3_600_000
  ) -> BoundedLogQueue {
    BoundedLogQueue(store: store, capacity: capacity, pruneIntervalMs: pruneIntervalMs, clock: { clock.now })
  }

  func testAnEnqueuedLineIsWrittenToTheStoreWithTimeLevelTagAndMessage() {
    let store = MemoryLogStore()
    let clock = TestWallClock(1_700_000_000_123)
    let queue = makeQueue(store, clock: clock)
    queue.enqueue(.info, tag: "motion", message: "motion stationary->tracking reason=regionExit")
    queue.flush()
    XCTAssertEqual(
      store.rows,
      [
        MemoryLogStore.Row(
          createdAtMs: 1_700_000_000_123, level: 3, tag: "motion",
          message: "motion stationary->tracking reason=regionExit")
      ])
  }

  func testLevelsAreStoredAsErrorOneToVerboseFive() {
    let store = MemoryLogStore()
    let queue = makeQueue(store)
    for level in [LogLevel.error, .warning, .info, .debug, .verbose] { queue.enqueue(level, tag: "t", message: "m") }
    queue.flush()
    XCTAssertEqual(store.rows.map(\.level), [1, 2, 3, 4, 5])
  }

  func testEnqueueFromManyThreadsLosesNothingWhileThereIsRoom() {
    let store = MemoryLogStore()
    let queue = makeQueue(store, capacity: 1_000)
    DispatchQueue.concurrentPerform(iterations: 8) { worker in
      for i in 0..<50 { queue.enqueue(.info, tag: "t", message: "w\(worker)-\(i)") }
    }
    queue.flush()
    XCTAssertEqual(store.rows.count, 400)
    XCTAssertEqual(Set(store.rows.map(\.message)).count, 400)
  }

  func testEnqueueNeverBlocksWhileTheWriterIsStuck() {
    let store = GateLogStore()
    let queue = makeQueue(store, capacity: 10)
    queue.enqueue(.info, tag: "t", message: "first")
    XCTAssertEqual(store.entered.wait(timeout: .now() + 2), .success)
    let finished = expectation(description: "200 enqueues return while the writer is blocked")
    DispatchQueue.global().async {
      for i in 0..<200 { queue.enqueue(.info, tag: "t", message: "m\(i)") }
      finished.fulfill()
    }
    wait(for: [finished], timeout: 2)
    store.release()
    queue.flush()
  }

  func testAFullQueueDropsVerboseThenDebugBeforeAnythingElseThenTheOldest() {
    let store = GateLogStore()
    let queue = makeQueue(store, capacity: 4)
    queue.enqueue(.info, tag: "t", message: "first")  // in flight inside the stuck writer: not counted as pending
    XCTAssertEqual(store.entered.wait(timeout: .now() + 2), .success)
    queue.enqueue(.verbose, tag: "t", message: "V1")
    queue.enqueue(.debug, tag: "t", message: "D1")
    queue.enqueue(.info, tag: "t", message: "I1")
    queue.enqueue(.error, tag: "t", message: "E1")
    queue.enqueue(.info, tag: "t", message: "I2")  // full: V1 goes
    queue.enqueue(.info, tag: "t", message: "I3")  // full: D1 goes
    queue.enqueue(.info, tag: "t", message: "I4")  // full of Info and above: the oldest (I1) goes
    store.release()
    queue.flush()
    let kept = store.inner.rows.filter { $0.tag == "t" }.map(\.message)
    XCTAssertEqual(kept, ["first", "E1", "I2", "I3", "I4"])
    XCTAssertEqual(queue.droppedTotal, 3)
  }

  func testOlderInfoAndErrorLinesOutliveNewerDebugAndVerboseLines() {
    let store = GateLogStore()
    let queue = makeQueue(store, capacity: 4)
    queue.enqueue(.info, tag: "t", message: "first")
    XCTAssertEqual(store.entered.wait(timeout: .now() + 2), .success)
    queue.enqueue(.info, tag: "t", message: "I1")
    queue.enqueue(.error, tag: "t", message: "E1")
    queue.enqueue(.debug, tag: "t", message: "D1")
    queue.enqueue(.verbose, tag: "t", message: "V1")
    queue.enqueue(.info, tag: "t", message: "I2")  // full: the newest Verbose goes, not the older Info
    queue.enqueue(.info, tag: "t", message: "I3")  // full: the Debug goes
    queue.enqueue(.info, tag: "t", message: "I4")  // only Info and above left: now the oldest goes
    store.release()
    queue.flush()
    XCTAssertEqual(store.inner.rows.filter { $0.tag == "t" }.map(\.message), ["first", "E1", "I2", "I3", "I4"])
    XCTAssertEqual(queue.droppedTotal, 3)
  }

  func testAnIncomingDebugLineIsTheOneDroppedWhenTheQueueHoldsOnlyInfoAndAbove() {
    let store = GateLogStore()
    let queue = makeQueue(store, capacity: 2)
    queue.enqueue(.info, tag: "t", message: "first")
    XCTAssertEqual(store.entered.wait(timeout: .now() + 2), .success)
    queue.enqueue(.info, tag: "t", message: "I1")
    queue.enqueue(.warning, tag: "t", message: "W1")
    queue.enqueue(.debug, tag: "t", message: "D1")
    queue.enqueue(.verbose, tag: "t", message: "V1")
    store.release()
    queue.flush()
    XCTAssertEqual(store.inner.rows.filter { $0.tag == "t" }.map(\.message), ["first", "I1", "W1"])
  }

  func testDroppedLinesAreReportedOnceInTheLogItself() {
    let store = GateLogStore()
    let queue = makeQueue(store, capacity: 1)
    queue.enqueue(.info, tag: "t", message: "first")
    XCTAssertEqual(store.entered.wait(timeout: .now() + 2), .success)
    queue.enqueue(.info, tag: "t", message: "I1")
    queue.enqueue(.info, tag: "t", message: "I2")
    queue.enqueue(.info, tag: "t", message: "I3")
    store.release()
    queue.flush()
    let report = store.inner.rows.filter { $0.tag == "log" }
    XCTAssertEqual(report.map(\.message), ["dropped=2"])
    XCTAssertEqual(report.first?.level, 2)
  }

  func testSettingTheRetentionPrunesAtOnceAndThenOnlyAfterTheInterval() {
    let store = MemoryLogStore()
    let clock = TestWallClock(10_000)
    let queue = makeQueue(store, clock: clock, pruneIntervalMs: 60_000)
    queue.setRetention(maxDays: 3)
    queue.flush()
    XCTAssertEqual(store.prunes.map(\.maxDays), [3])
    XCTAssertEqual(store.prunes.first?.nowMs, 10_000)

    clock.now = 50_000
    queue.enqueue(.info, tag: "t", message: "inside the interval")
    queue.flush()
    XCTAssertEqual(store.prunes.count, 1)

    clock.now = 70_001
    queue.enqueue(.info, tag: "t", message: "after the interval")
    queue.flush()
    XCTAssertEqual(store.prunes.count, 2)
    XCTAssertEqual(store.prunes.last?.nowMs, 70_001)
  }

  func testChangingTheRetentionPrunesAgainBeforeTheInterval() {
    let store = MemoryLogStore()
    let queue = makeQueue(store, pruneIntervalMs: 3_600_000)
    queue.setRetention(maxDays: 3)
    queue.setRetention(maxDays: 3)
    queue.setRetention(maxDays: 1)
    queue.flush()
    XCTAssertEqual(store.prunes.map(\.maxDays), [3, 1])
  }

  func testAFailingStoreNeverThrowsAndLaterLinesStillArrive() {
    let store = MemoryLogStore()
    store.failFirstAppends = 1
    let queue = makeQueue(store)
    queue.enqueue(.info, tag: "t", message: "lost")
    queue.enqueue(.info, tag: "t", message: "kept")
    queue.flush()
    XCTAssertEqual(store.rows.map(\.message), ["kept"])
  }

  func testASecretIsRedactedBeforeTheStoreSeesIt() {
    let store = MemoryLogStore()
    let queue = makeQueue(store)
    queue.enqueue(.info, tag: "sync", message: "send Authorization: Bearer abcdef123456")
    queue.flush()
    XCTAssertEqual(store.rows.map(\.message), ["send Authorization: [redacted]"])
  }
}
