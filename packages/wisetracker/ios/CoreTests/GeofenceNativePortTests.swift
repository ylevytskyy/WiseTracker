import XCTest

@testable import WiseTrackerCore

private final class FakeRegionClient: RegionMonitorClient, @unchecked Sendable {
  private let lock = NSLock()
  private var _started: [String] = []
  private var _stopCalls: [[String]] = []
  private var _isMonitoredCalls: [String] = []
  private var _results: [String: RegionStartResult] = [:]
  private var _monitored: Set<String> = []
  private var _waiters: [CheckedContinuation<Void, Never>] = []
  private var _barrier: Int?

  var started: [String] { lock.withLock { _started } }
  var stopCalls: [[String]] { lock.withLock { _stopCalls } }
  var isMonitoredCalls: [String] { lock.withLock { _isMonitoredCalls } }
  func result(_ id: Int64, _ r: RegionStartResult) { lock.withLock { _results[GeofenceRequestId.of(id)] = r } }
  func monitored(_ id: Int64) { lock.withLock { _monitored.insert(GeofenceRequestId.of(id)) } }
  /// Every `start` suspends until `n` starts are in flight at once; proves the starts run concurrently.
  func requireConcurrentStarts(_ n: Int) { lock.withLock { _barrier = n } }

  func start(requestId: String, latitude: Double, longitude: Double, radius: Double) async -> RegionStartResult {
    let release: [CheckedContinuation<Void, Never>] = lock.withLock {
      _started.append(requestId)
      guard let n = _barrier, _started.count >= n else { return [] }
      let ws = _waiters
      _waiters = []
      return ws
    }
    release.forEach { $0.resume() }
    await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in
      let resumeNow = lock.withLock { () -> Bool in
        guard let n = _barrier, _started.count < n else { return true }
        _waiters.append(k)
        return false
      }
      if resumeNow { k.resume() }
    }
    return lock.withLock { _results[requestId] ?? .started }
  }

  func isMonitored(_ requestId: String) async -> Bool {
    lock.withLock {
      _isMonitoredCalls.append(requestId)
      return _monitored.contains(requestId)
    }
  }

  func stop(_ requestIds: [String]) async { lock.withLock { _stopCalls.append(requestIds) } }
}

final class GeofenceNativePortTests: XCTestCase {
  private let client = FakeRegionClient()
  private let log = FakeGeofenceLog()
  private var port: ClientBackedGeofencePort!

  override func setUp() { port = ClientBackedGeofencePort(client: client, log: log) }

  func testEveryStartedRegionIsAdded() async throws {
    let added = try await port.add([sg(1), sg(2), sg(3)])
    XCTAssertEqual(added, [1, 2, 3])
    XCTAssertEqual(Set(client.started), Set([1, 2, 3].map { GeofenceRequestId.of($0) }))
  }

  func testAFailedStartIsNotAddedAndTheOthersAre() async throws {
    client.result(2, .failed)
    let added = try await port.add([sg(1), sg(2), sg(3)])
    XCTAssertEqual(added, [1, 3])
    XCTAssertTrue(log.lines.contains { $0.contains("id=2") })
  }

  func testStartsRunConcurrentlyNotOneAfterAnother() async throws {
    client.requireConcurrentStarts(3)
    let added = try await withThrowingTaskGroup(of: Set<Int64>?.self) { group in
      group.addTask { try await self.port.add([sg(1), sg(2), sg(3)]) }
      group.addTask {
        try await Task.sleep(nanoseconds: 3_000_000_000)  // a serial implementation would hang until here
        return nil
      }
      let first = try await group.next()!
      group.cancelAll()
      return first
    }
    XCTAssertEqual(added, [1, 2, 3])
  }

  func testATimedOutStartThatIsMonitoredCountsAsAdded() async throws {
    client.result(1, .timedOut)
    client.monitored(1)
    let added = try await port.add([sg(1)])
    XCTAssertEqual(added, [1])
    XCTAssertEqual(client.isMonitoredCalls, [GeofenceRequestId.of(1)])
  }

  func testATimedOutStartThatIsNotMonitoredCountsAsFailed() async throws {
    client.result(1, .timedOut)
    let added = try await port.add([sg(1), sg(2)])
    XCTAssertEqual(added, [2])
  }

  func testIsMonitoredIsOnlyAskedAfterATimeout() async throws {
    client.result(2, .failed)
    _ = try await port.add([sg(1), sg(2)])
    XCTAssertTrue(client.isMonitoredCalls.isEmpty)
  }

  func testAddingAnEmptyListDoesNotTouchTheClient() async throws {
    let added = try await port.add([])
    XCTAssertTrue(added.isEmpty)
    XCTAssertTrue(client.started.isEmpty)
  }

  func testRemoveStopsEveryRequestedIdAndConfirmsAllOfThem() async throws {
    let ids = [GeofenceRequestId.of(1), GeofenceRequestId.of(2)]
    let confirmed = try await port.remove(ids)
    XCTAssertEqual(confirmed, Set(ids))
    XCTAssertEqual(client.stopCalls, [ids])
  }

  func testRemovingAnEmptyListDoesNotTouchTheClient() async throws {
    let confirmed = try await port.remove([])
    XCTAssertTrue(confirmed.isEmpty)
    XCTAssertTrue(client.stopCalls.isEmpty)
  }
}
