import Foundation
import XCTest

@testable import WiseTrackerCore
@testable import enum WiseTrackerCore.SortOrder

private let url0 = "https://api.example.com/v1/locations"

private final class SyncCallLog: @unchecked Sendable {
  private let lock = NSLock()
  private var storage: [String] = []

  func add(_ s: String) {
    lock.lock()
    storage.append(s)
    lock.unlock()
  }

  var items: [String] {
    lock.lock()
    defer { lock.unlock() }
    return storage
  }
}

private struct SyncBoom: Error {}

private struct SyncLeaky: Error, CustomStringConvertible {
  let message: String
  var description: String { message }
}

/// In-memory upload queue with the claim, destroy and unlock rules of TrackingDatabase.
private final class SyncFakeStore: UploadStorePort, @unchecked Sendable {
  struct Row {
    var id: Int64
    var claimId: String?
  }

  private let lock = NSLock()
  private let log: SyncCallLog
  private var rows: [Row] = []
  private var nextClaim = 0
  private(set) var claimLimits: [Int?] = []
  private(set) var claimSessions: [String] = []
  private(set) var claimTimes: [Int64] = []
  private(set) var pruneCalls = 0
  var claimFailure: Error?
  var payload: (Int64) -> String = { "{\"id\":\($0)}" }

  init(log: SyncCallLog) { self.log = log }

  func seed(_ count: Int) {
    lock.lock()
    defer { lock.unlock() }
    let start = (rows.map { $0.id }.max() ?? 0) + 1
    for i in 0..<count { rows.append(Row(id: start + Int64(i), claimId: nil)) }
  }

  var ids: [Int64] {
    lock.lock()
    defer { lock.unlock() }
    return rows.map { $0.id }
  }

  var openClaimRows: Int {
    lock.lock()
    defer { lock.unlock() }
    return rows.filter { $0.claimId != nil }.count
  }

  var pruneCount: Int {
    lock.lock()
    defer { lock.unlock() }
    return pruneCalls
  }

  func claim(limit: Int?, order: SortOrder, sessionId: String, nowMs: Int64) throws -> UploadClaim {
    lock.lock()
    defer { lock.unlock() }
    log.add("claim")
    if let failure = claimFailure {
      claimFailure = nil
      throw failure
    }
    claimLimits.append(limit)
    claimSessions.append(sessionId)
    claimTimes.append(nowMs)
    var free = rows.indices.filter { rows[$0].claimId == nil }.sorted { rows[$0].id < rows[$1].id }
    if order == .desc { free.reverse() }
    let picked = limit.map { Array(free.prefix($0)) } ?? free
    nextClaim += 1
    let claimId = "claim-\(nextClaim)"
    for i in picked { rows[i].claimId = claimId }
    let records = picked.map {
      ClaimedLocation(
        id: rows[$0].id, uuid: "u\(rows[$0].id)", recordJson: "{\"rec\":\(rows[$0].id)}",
        payloadJson: payload(rows[$0].id))
    }
    return UploadClaim(claimId: claimId, sessionId: sessionId, records: records)
  }

  func reloadClaim(claimId: String) throws -> UploadClaim {
    lock.lock()
    defer { lock.unlock() }
    let held = rows.filter { $0.claimId == claimId }.sorted { $0.id < $1.id }
    let records = held.map {
      ClaimedLocation(id: $0.id, uuid: "u\($0.id)", recordJson: "{\"rec\":\($0.id)}", payloadJson: payload($0.id))
    }
    return UploadClaim(claimId: claimId, sessionId: "session", records: records)
  }

  func destroyClaim(claimId: String) throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    log.add("destroy")
    let before = rows.count
    rows.removeAll { $0.claimId == claimId }
    return before - rows.count
  }

  func unlockClaim(claimId: String) throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    log.add("unlock")
    var n = 0
    for i in rows.indices where rows[i].claimId == claimId {
      rows[i].claimId = nil
      n += 1
    }
    return n
  }

  func uploadableCount() throws -> Int {
    lock.lock()
    defer { lock.unlock() }
    return rows.filter { $0.claimId == nil }.count
  }

  func prune() throws {
    lock.lock()
    defer { lock.unlock() }
    log.add("prune")
    pruneCalls += 1
  }
}

private struct SyncSent {
  let method: String
  let url: String
  let headers: [String: String]
  let body: String
  let timeoutMs: Int
}

private enum SyncStep {
  case response(HttpResponse)
  case failure(Error)
}

private func syncReply(_ status: Int, location: String? = nil, body: String = "") -> SyncStep {
  .response(HttpResponse(status: status, locationHeader: location, body: body))
}

private final class SyncFakeTransport: HttpTransportPort, @unchecked Sendable {
  private let lock = NSLock()
  private let log: SyncCallLog
  private var sent: [SyncSent] = []
  private var steps: [SyncStep] = []
  private var inFlight = 0
  private var maxInFlightValue = 0
  var handler: ((SyncSent) throws -> HttpResponse)?

  init(log: SyncCallLog) { self.log = log }

  var requests: [SyncSent] {
    lock.lock()
    defer { lock.unlock() }
    return sent
  }

  var maxInFlight: Int {
    lock.lock()
    defer { lock.unlock() }
    return maxInFlightValue
  }

  /// The next responses, in order: a response is returned, a failure is thrown. After them: 200.
  func script(_ items: SyncStep...) {
    lock.lock()
    steps.append(contentsOf: items)
    lock.unlock()
  }

  func send(method: String, url: String, headers: [String: String], body: String, timeoutMs: Int) throws
    -> HttpResponse
  {
    let request = SyncSent(method: method, url: url, headers: headers, body: body, timeoutMs: timeoutMs)
    lock.lock()
    sent.append(request)
    inFlight += 1
    maxInFlightValue = max(maxInFlightValue, inFlight)
    let step = steps.isEmpty ? nil : steps.removeFirst()
    lock.unlock()
    log.add("send")
    defer {
      lock.lock()
      inFlight -= 1
      lock.unlock()
    }
    if let handler { return try handler(request) }
    switch step {
    case .response(let r): return r
    case .failure(let e): throw e
    case nil: return HttpResponse(status: 200)
    }
  }
}

private final class SyncFakeNetwork: NetworkStatePort, @unchecked Sendable {
  private let lock = NSLock()
  private var value = NetworkState(connected: true, onWifi: true)

  var current: NetworkState {
    get {
      lock.lock()
      defer { lock.unlock() }
      return value
    }
    set {
      lock.lock()
      value = newValue
      lock.unlock()
    }
  }

  func state() -> NetworkState { current }
}

private final class SyncFakeEvents: HttpEventSink, @unchecked Sendable {
  private let lock = NSLock()
  private let log: SyncCallLog
  private var storage: [HttpEvent] = []

  init(log: SyncCallLog) { self.log = log }

  var list: [HttpEvent] {
    lock.lock()
    defer { lock.unlock() }
    return storage
  }

  func http(_ event: HttpEvent) {
    lock.lock()
    storage.append(event)
    lock.unlock()
    log.add("event:\(event.status):\(event.success)")
  }
}

private final class SyncFakeRpc: RpcSink, @unchecked Sendable {
  struct Call: Equatable {
    let status: Int
    let body: String
    let lockedRowsAtCall: Int
  }

  private let log: SyncCallLog
  private let store: SyncFakeStore
  private(set) var calls: [Call] = []
  var onCall: (() -> Void)?

  init(log: SyncCallLog, store: SyncFakeStore) {
    self.log = log
    self.store = store
  }

  func responseBody(status: Int, body: String) {
    calls.append(Call(status: status, body: body, lockedRowsAtCall: store.openClaimRows))
    log.add("rpc:\(status)")
    onCall?()
  }
}

private final class SyncInlineExecutor: SyncExecutor {
  func execute(_ task: @escaping () -> Void) { task() }
}

private final class SyncQueueExecutor: SyncExecutor {
  let queue = DispatchQueue(label: "sync-test-serial")
  func execute(_ task: @escaping () -> Void) { queue.async(execute: task) }
}

private final class SyncCounter: @unchecked Sendable {
  private let lock = NSLock()
  private var storage = 0

  func increment() -> Int {
    lock.lock()
    defer { lock.unlock() }
    storage += 1
    return storage
  }

  var value: Int {
    lock.lock()
    defer { lock.unlock() }
    return storage
  }
}

private final class SyncHarness: @unchecked Sendable {
  let log = SyncCallLog()
  let store: SyncFakeStore
  let transport: SyncFakeTransport
  let network = SyncFakeNetwork()
  let events: SyncFakeEvents
  let rpc: SyncFakeRpc
  private let lock = NSLock()
  private var configValue = HttpSyncConfig(url: url0)
  private var nowValue: Int64 = 5_000
  private(set) var coordinator: SyncCoordinator!

  init(executor: SyncExecutor = SyncInlineExecutor(), diag: DiagSink? = nil) {
    store = SyncFakeStore(log: log)
    transport = SyncFakeTransport(log: log)
    events = SyncFakeEvents(log: log)
    rpc = SyncFakeRpc(log: log, store: store)
    coordinator = SyncCoordinator(
      store: store, transport: transport, network: network, events: events, rpc: rpc,
      clock: { [unowned self] in self.now }, executor: executor, config: { [unowned self] in self.config },
      sessionId: "session-1", diag: diag)
  }

  var config: HttpSyncConfig {
    get {
      lock.lock()
      defer { lock.unlock() }
      return configValue
    }
    set {
      lock.lock()
      configValue = newValue
      lock.unlock()
    }
  }

  var now: Int64 {
    get {
      lock.lock()
      defer { lock.unlock() }
      return nowValue
    }
    set {
      lock.lock()
      nowValue = newValue
      lock.unlock()
    }
  }

  func auto(_ trigger: SyncTrigger = .newRecord) { coordinator.requestAutoSync(trigger) }

  func manual(file: StaticString = #filePath, line: UInt = #line) -> SyncResult {
    var result: SyncResult?
    coordinator.sync { result = $0 }
    guard let result else {
      XCTFail("sync() did not complete", file: file, line: line)
      return SyncResult(uploadedRecordJson: [], error: SyncError(code: "NONE", status: -1))
    }
    return result
  }
}

private func harness(_ rows: Int, _ config: HttpSyncConfig? = nil) -> SyncHarness {
  let h = SyncHarness()
  h.store.seed(rows)
  if let config { h.config = config }
  return h
}

private func parseObject(_ text: String) throws -> NSDictionary {
  try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(text.utf8)) as? NSDictionary)
}

final class SyncCoordinatorTests: XCTestCase {
  func testA200ResponseDestroysTheClaimAndEmitsOneSuccessEventWithTheResponseText() {
    let h = harness(1)
    h.transport.script(syncReply(200, body: "ok"))
    h.auto()
    XCTAssertEqual(h.store.ids, [])
    XCTAssertEqual(h.events.list, [HttpEvent(success: true, status: 200, responseText: "ok")])
  }

  func testASyncAttemptAndItsResultAreLoggedWithStatusAndCountButNoUrlOrHeader() {
    let store = MemoryLogStore()
    let logger = EngineLogger(queue: BoundedLogQueue(store: store, capacity: 100, clock: { 1 }))
    logger.level = .info
    EngineLog.install(logger)
    defer { EngineLog.install(.disabled) }
    let h = harness(1, HttpSyncConfig(url: url0, headers: ["X-Key": .string("secret-header-value")]))
    h.transport.script(syncReply(500, body: "boom"))
    h.auto()
    logger.flush()
    XCTAssertEqual(store.lines, ["sync attempt count=1", "sync result status=500 count=1 ok=false"])

    let h2 = harness(1)
    h2.transport.script(syncReply(200))
    h2.auto()
    logger.flush()
    XCTAssertEqual(store.lines.suffix(2), ["sync attempt count=1", "sync result status=200 count=1 ok=true"])
  }

  func testATransportErrorIsLoggedAsAWarningWithoutTheErrorText() {
    let store = MemoryLogStore()
    let logger = EngineLogger(queue: BoundedLogQueue(store: store, capacity: 100, clock: { 1 }))
    logger.level = .info
    EngineLog.install(logger)
    defer { EngineLog.install(.disabled) }
    let h = harness(1, HttpSyncConfig(url: url0))
    h.transport.script(.failure(URLError(.notConnectedToInternet)))
    h.auto()
    logger.flush()
    XCTAssertEqual(
      store.rows.filter { $0.tag == "sync" }.map { "\($0.level) \($0.message)" },
      ["3 attempt count=1", "2 result status=0 count=1 ok=false error=transport"])
  }

  func testA201And204ResponsesAlsoDestroyTheClaim() {
    for status in [201, 204] {
      let h = harness(1)
      h.transport.script(syncReply(status))
      h.auto()
      XCTAssertEqual(h.store.ids, [], "status \(status)")
      XCTAssertEqual(h.events.list, [HttpEvent(success: true, status: status, responseText: "")], "status \(status)")
    }
  }

  func testAnotherTwoXxResponseUnlocksTheRowsEmitsAFailureAndHalts() {
    let h = harness(2)
    h.transport.script(syncReply(202, body: "accepted"))
    h.auto()
    XCTAssertEqual(h.store.ids, [1, 2])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.transport.requests.count, 1)
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 202, responseText: "accepted")])
  }

  func testA301A302AndA303ResponseAreNeverFollowedAndUnlockTheRows() {
    for status in [301, 302, 303] {
      let h = harness(1)
      h.transport.script(syncReply(status, location: url0))
      h.auto()
      XCTAssertEqual(h.transport.requests.count, 1, "status \(status)")
      XCTAssertEqual(h.store.ids, [1], "status \(status)")
      XCTAssertEqual(h.store.openClaimRows, 0, "status \(status)")
      XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: status, responseText: "")], "status \(status)")
    }
  }

  func testA302ToAPageThatReturns200DeletesNothing() {
    let h = harness(2)
    h.transport.handler = { s in
      s.url == url0
        ? HttpResponse(status: 302, locationHeader: "https://api.example.com/thanks") : HttpResponse(status: 200)
    }
    h.auto()
    XCTAssertEqual(h.transport.requests.count, 1)
    XCTAssertEqual(h.store.ids, [1, 2])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 302, responseText: "")])
  }

  func testA307ToTheSameHostIsResentWithTheSameMethodBodyAndHeaders() {
    let h = harness(1, HttpSyncConfig(url: url0, method: "PUT", headers: ["X-Key": .string("v")]))
    h.transport.script(syncReply(307, location: "/v2/locations"), syncReply(200))
    h.auto()
    let requests = h.transport.requests
    guard requests.count == 2 else { return XCTFail("expected 2 requests, got \(requests.count)") }
    XCTAssertEqual(requests[1].url, "https://api.example.com/v2/locations")
    XCTAssertEqual(requests[1].method, "PUT")
    XCTAssertEqual(requests[1].method, requests[0].method)
    XCTAssertEqual(requests[1].body, requests[0].body)
    XCTAssertEqual(requests[1].headers, requests[0].headers)
    XCTAssertEqual(h.store.ids, [])
    XCTAssertEqual(h.events.list, [HttpEvent(success: true, status: 200, responseText: "")])
  }

  func testA308ToTheSameHostIsResentWithTheSameMethodAndBody() {
    let h = harness(1)
    h.transport.script(syncReply(308, location: "https://api.example.com:8443/v2"), syncReply(204))
    h.auto()
    let requests = h.transport.requests
    guard requests.count == 2 else { return XCTFail("expected 2 requests, got \(requests.count)") }
    XCTAssertEqual(requests[1].url, "https://api.example.com:8443/v2")
    XCTAssertEqual(requests[1].method, requests[0].method)
    XCTAssertEqual(requests[1].body, requests[0].body)
    XCTAssertEqual(h.store.ids, [])
    XCTAssertEqual(h.events.list, [HttpEvent(success: true, status: 204, responseText: "")])
  }

  func testA307ToAnotherHostFailsWithThe307StatusAndUnlocksTheRows() {
    let h = harness(1)
    h.transport.script(syncReply(307, location: "https://evil.example.net/v1/locations"))
    h.auto()
    XCTAssertEqual(h.transport.requests.count, 1)
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 307, responseText: "")])
  }

  func testA308FromHttpsToHttpFails() {
    let h = harness(1)
    h.transport.script(syncReply(308, location: "http://api.example.com/v1/locations"))
    h.auto()
    XCTAssertEqual(h.transport.requests.count, 1)
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 308, responseText: "")])
  }

  func testThe21stRedirectFailsAfter21Requests() {
    let h = harness(1)
    h.transport.handler = { _ in HttpResponse(status: 307, locationHeader: "/hop") }
    h.auto()
    XCTAssertEqual(h.transport.requests.count, 21)
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 307, responseText: "")])
  }

  func testTwentyRedirectsFollowedThen200Succeeds() {
    let h = harness(1)
    h.transport.handler = { [unowned h] _ in
      h.transport.requests.count <= 20 ? HttpResponse(status: 307, locationHeader: "/hop") : HttpResponse(status: 200)
    }
    h.auto()
    XCTAssertEqual(h.transport.requests.count, 21)
    XCTAssertEqual(h.store.ids, [])
    XCTAssertEqual(h.events.list, [HttpEvent(success: true, status: 200, responseText: "")])
  }

  func testA401ResponseFailsUnlocksAndStillHandsItsBodyToTheRpcSink() {
    let h = harness(1)
    h.transport.script(syncReply(401, body: "commands"))
    h.auto()
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 401, responseText: "commands")])
    XCTAssertEqual(h.rpc.calls.map { $0.status }, [401])
    XCTAssertEqual(h.rpc.calls.map { $0.body }, ["commands"])
  }

  func testA500ResponseUnlocksTheRowsEmitsAFailureAndSendsNothingMore() {
    let h = harness(3)
    h.transport.script(syncReply(500, body: "oops"))
    h.auto()
    XCTAssertEqual(h.transport.requests.count, 1)
    XCTAssertEqual(h.store.ids, [1, 2, 3])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 500, responseText: "oops")])
  }

  func testAStatus0NetworkFailureIsAFailureWithNoRpcCall() {
    let h = harness(1)
    h.transport.script(syncReply(0))
    h.auto()
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 0, responseText: "")])
    XCTAssertTrue(h.rpc.calls.isEmpty)
  }

  func testATransportErrorUnlocksEmitsAStatus0FailureAndTheNextTriggerStillWorks() {
    let h = harness(1)
    h.transport.script(.failure(SyncBoom()))
    h.auto()
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 0, responseText: "")])
    h.auto()
    XCTAssertEqual(h.store.ids, [])
    XCTAssertEqual(h.events.list.count, 2)
  }

  func testCancellationDuringARequestUnlocksTheRowsEmitsNoEventAndTheNextTriggerStillWorks() {
    let h = harness(1)
    h.transport.script(.failure(CancellationError()))
    h.auto()
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertTrue(h.events.list.isEmpty)
    XCTAssertTrue(h.rpc.calls.isEmpty)
    h.auto()
    XCTAssertEqual(h.store.ids, [])
    XCTAssertEqual(h.events.list, [HttpEvent(success: true, status: 200, responseText: "")])
  }

  func testAFailureInTheStoreWhileClaimingHaltsWithoutAnEventAndTheNextTriggerStillWorks() {
    let h = harness(1)
    h.store.claimFailure = SyncBoom()
    h.auto()
    XCTAssertTrue(h.transport.requests.isEmpty)
    XCTAssertTrue(h.events.list.isEmpty)
    h.auto()
    XCTAssertEqual(h.store.ids, [])
  }

  func testABatchFailureLeavesTheLaterRecordsAndTheNextRunStartsWithRecord51() {
    let h = harness(120, HttpSyncConfig(url: url0, batchSync: true, maxBatchSize: 50))
    h.transport.script(syncReply(200), syncReply(500))
    h.auto()
    XCTAssertEqual(h.store.claimLimits, [50, 50])
    guard h.transport.requests.count == 2 else { return XCTFail("expected 2 requests, got \(h.transport.requests.count)") }
    XCTAssertTrue(h.transport.requests[0].body.hasPrefix("{\"location\":[{\"id\":1},{\"id\":2},"))
    XCTAssertTrue(h.transport.requests[1].body.hasPrefix("{\"location\":[{\"id\":51},{\"id\":52},"))
    XCTAssertEqual(h.store.ids, Array(51...120).map { Int64($0) })
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(
      h.events.list,
      [
        HttpEvent(success: true, status: 200, responseText: ""),
        HttpEvent(success: false, status: 500, responseText: ""),
      ])
    h.auto()
    guard h.transport.requests.count == 4 else { return XCTFail("expected 4 requests, got \(h.transport.requests.count)") }
    XCTAssertTrue(h.transport.requests[2].body.hasPrefix("{\"location\":[{\"id\":51},{\"id\":52},"))
    XCTAssertEqual(h.store.ids, [])
  }

  func testWithoutBatchSyncEveryRequestCarriesOneRecord() {
    let h = harness(3)
    h.auto()
    XCTAssertEqual(h.store.claimLimits, [1, 1, 1, 1])
    XCTAssertEqual(
      h.transport.requests.map { $0.body },
      ["{\"location\":{\"id\":1}}", "{\"location\":{\"id\":2}}", "{\"location\":{\"id\":3}}"])
  }

  func testBatchSyncWithNoMaximumSendsTheWholeQueueInOneRequest() {
    let h = harness(3, HttpSyncConfig(url: url0, batchSync: true, maxBatchSize: -1))
    h.auto()
    XCTAssertEqual(h.store.claimLimits, [nil, nil])
    XCTAssertEqual(h.transport.requests.map { $0.body }, ["{\"location\":[{\"id\":1},{\"id\":2},{\"id\":3}]}"])
    XCTAssertEqual(h.store.ids, [])
  }

  func testRowsAreClaimedInTheConfiguredDirection() {
    let h = harness(3, HttpSyncConfig(url: url0, order: .desc))
    h.auto()
    XCTAssertEqual(
      h.transport.requests.map { $0.body },
      ["{\"location\":{\"id\":3}}", "{\"location\":{\"id\":2}}", "{\"location\":{\"id\":1}}"])
  }

  func testTheRequestCarriesTheBuiltBodyTheMergedHeadersTheMethodTheUrlAndTheTimeout() throws {
    let h = harness(
      2,
      HttpSyncConfig(
        url: url0, method: "PUT", batchSync: true, timeoutMs: 1234,
        headers: ["X-Key": .string("v"), "content-type": .string("text/plain"), "Bad": .int(5)],
        params: ["p": .string("q")], rootProperty: "data"))
    h.auto()
    guard let sent = h.transport.requests.first, h.transport.requests.count == 1 else {
      return XCTFail("expected 1 request, got \(h.transport.requests.count)")
    }
    XCTAssertEqual(sent.method, "PUT")
    XCTAssertEqual(sent.url, url0)
    XCTAssertEqual(sent.timeoutMs, 1234)
    XCTAssertEqual(sent.headers, ["X-Key": "v", "Content-Type": "application/json"])
    let expected: NSDictionary = ["data": [["id": 1], ["id": 2]], "p": "q"]
    XCTAssertEqual(try parseObject(sent.body), expected)
  }

  func testATimeoutOfZeroOrLessUsesThe60SecondDefault() {
    for timeout in [0, -5] {
      let h = harness(1, HttpSyncConfig(url: url0, timeoutMs: timeout))
      h.auto()
      XCTAssertEqual(h.transport.requests.first?.timeoutMs, 60_000, "timeout \(timeout)")
    }
  }

  func testABodyBuildErrorUnlocksEmitsAStatus0FailureAndSendsNothing() {
    let h = harness(
      2, HttpSyncConfig(url: url0, batchSync: true, params: ["p": .string("q")], rootProperty: "."))
    h.auto()
    XCTAssertTrue(h.transport.requests.isEmpty)
    XCTAssertEqual(h.store.ids, [1, 2])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.events.list, [HttpEvent(success: false, status: 0, responseText: "")])
    XCTAssertTrue(h.rpc.calls.isEmpty)
  }

  func testTheHttpConfigIsSnapshotAgainBeforeEachRequest() {
    let h = harness(2)
    h.transport.handler = { [unowned h] _ in
      if h.transport.requests.count == 1 {
        h.config.url = "https://other.example.org/in"
        h.config.timeoutMs = 7000
      }
      return HttpResponse(status: 200)
    }
    h.auto()
    XCTAssertEqual(h.transport.requests.map { $0.url }, [url0, "https://other.example.org/in"])
    XCTAssertEqual(h.transport.requests.map { $0.timeoutMs }, [60_000, 7000])
  }

  func testAClaimCarriesTheSessionIdAndTheClockTime() {
    let h = harness(1)
    h.now = 987_654
    h.auto()
    XCTAssertEqual(h.store.claimSessions.first, "session-1")
    XCTAssertEqual(h.store.claimTimes.first, 987_654)
  }

  func testEveryDrainPrunesBeforeItsFirstClaim() {
    let h = harness(1)
    h.auto()
    XCTAssertEqual(Array(h.log.items.prefix(3)), ["prune", "claim", "send"])
  }

  func testResponseTextIsCappedAt64KiBForTheEventButTheRpcSinkGetsTheWholeBody() {
    let h = harness(1)
    h.transport.script(syncReply(500, body: String(repeating: "a", count: 70_000)))
    h.auto()
    XCTAssertEqual(h.events.list.first?.responseText.utf8.count, 65_536)
    XCTAssertEqual(h.rpc.calls.first?.body.utf8.count, 70_000)
  }

  func testResponseTextNeverCutsAMultiByteCharacterInHalf() {
    let h = harness(1)
    h.transport.script(syncReply(500, body: String(repeating: "€", count: 30_000)))
    h.auto()
    XCTAssertEqual(h.events.list.first?.responseText.count, 21_845)
    let h2 = harness(1)
    h2.transport.script(syncReply(500, body: String(repeating: "é", count: 40_000)))
    h2.auto()
    XCTAssertEqual(h2.events.list.first?.responseText.count, 32_768)
  }

  func testASuccessDestroysTheClaimBeforeTheHttpEventAndTheRpcHandOff() {
    let h = harness(1)
    h.transport.script(syncReply(200, body: "cmds"))
    h.auto()
    XCTAssertEqual(
      Array(h.log.items.prefix(7)), ["prune", "claim", "send", "destroy", "unlock", "event:200:true", "rpc:200"])
  }

  func testAFailureUnlocksTheRowsBeforeTheHttpEventAndTheRpcHandOff() {
    let h = harness(1)
    h.transport.script(syncReply(500, body: "cmds"))
    h.auto()
    XCTAssertEqual(h.log.items, ["prune", "claim", "send", "unlock", "event:500:false", "rpc:500"])
  }

  func testTheRpcSinkRunsOnlyWhenNoRowIsClaimedAndMayRequestAnotherSync() {
    let h = harness(2)
    h.transport.script(syncReply(200, body: "one"), syncReply(500, body: "two"))
    var requested = false
    h.rpc.onCall = { [unowned h] in
      if !requested {
        requested = true
        h.auto(.heartbeat)
      }
    }
    h.auto()
    XCTAssertEqual(h.rpc.calls.prefix(2).map { $0.status }, [200, 500])
    XCTAssertEqual(h.rpc.calls.prefix(2).map { $0.body }, ["one", "two"])
    XCTAssertTrue(h.rpc.calls.allSatisfy { $0.lockedRowsAtCall == 0 })
    XCTAssertEqual(h.store.pruneCount, 2)
  }

  func testAfterAFailureNothingMoreHappensUntilTheNextTrigger() {
    let h = harness(3)
    h.transport.script(syncReply(500))
    h.auto()
    XCTAssertEqual(h.transport.requests.count, 1)
    h.auto(.heartbeat)
    XCTAssertEqual(h.transport.requests.count, 4)
    XCTAssertEqual(h.store.ids, [])
  }

  func testAnAutomaticTriggerTheGateRefusesTouchesNothing() {
    let refused: [(SyncHarness) -> Void] = [
      { $0.config.autoSync = false },
      { $0.config.url = " " },
      { $0.network.current = NetworkState(connected: false, onWifi: false) },
      {
        $0.config.disableAutoSyncOnCellular = true
        $0.network.current = NetworkState(connected: true, onWifi: false)
      },
      { $0.config.autoSyncThreshold = 3 },
    ]
    for (i, arrange) in refused.enumerated() {
      let h = harness(2)
      arrange(h)
      h.auto()
      XCTAssertTrue(h.log.items.isEmpty, "case \(i): \(h.log.items)")
      XCTAssertTrue(h.events.list.isEmpty, "case \(i)")
    }
  }

  func testTheThresholdCountsUploadableRowsAndMotionchangeBypassesIt() {
    let h = harness(2, HttpSyncConfig(url: url0, autoSyncThreshold: 3))
    h.auto()
    XCTAssertTrue(h.log.items.isEmpty)
    h.auto(.motionChange)
    XCTAssertEqual(h.store.ids, [])
    let h2 = harness(3, HttpSyncConfig(url: url0, autoSyncThreshold: 3))
    h2.auto()
    XCTAssertEqual(h2.store.ids, [])
  }

  func testTheNetworkRuleIsCheckedAgainBeforeEachRequestOfAnAutomaticDrain() {
    let h = harness(3, HttpSyncConfig(url: url0, disableAutoSyncOnCellular: true))
    h.transport.handler = { [unowned h] _ in
      h.network.current = NetworkState(connected: true, onWifi: false)
      return HttpResponse(status: 200)
    }
    h.auto()
    XCTAssertEqual(h.transport.requests.count, 1)
    XCTAssertEqual(h.store.ids, [2, 3])
  }

  func testATriggerDuringADrainCausesExactlyOneFollowUpCheck() {
    let h = harness(1)
    h.transport.handler = { [unowned h] _ in
      for _ in 0..<5 { h.auto(.heartbeat) }
      return HttpResponse(status: 200)
    }
    h.auto()
    XCTAssertEqual(h.store.pruneCount, 2)
  }

  func testAMotionchangeMergedWithOtherTriggersKeepsBypassingTheThresholdInTheFollowUpCheck() {
    let h = harness(1, HttpSyncConfig(url: url0, autoSyncThreshold: 100))
    h.transport.handler = { [unowned h] _ in
      h.auto(.newRecord)
      h.auto(.motionChange)
      h.auto(.newRecord)
      return HttpResponse(status: 200)
    }
    h.auto(.motionChange)
    XCTAssertEqual(h.store.pruneCount, 2)
  }

  func testTriggersWithoutMotionchangeDuringADrainStillWaitForTheThreshold() {
    let h = harness(1, HttpSyncConfig(url: url0, autoSyncThreshold: 100))
    h.transport.handler = { [unowned h] _ in
      h.auto(.newRecord)
      h.auto(.heartbeat)
      return HttpResponse(status: 200)
    }
    h.auto(.motionChange)
    XCTAssertEqual(h.store.pruneCount, 1)
  }

  func testManualSyncIgnoresAutoSyncTheThresholdAndTheCellularRuleAndListsTheUploadedRecords() {
    let h = harness(
      2,
      HttpSyncConfig(url: url0, autoSync: false, autoSyncThreshold: 5, disableAutoSyncOnCellular: true))
    h.network.current = NetworkState(connected: true, onWifi: false)
    let result = h.manual()
    XCTAssertEqual(result, SyncResult(uploadedRecordJson: ["{\"rec\":1}", "{\"rec\":2}"], error: nil))
    XCTAssertEqual(h.store.ids, [])
  }

  func testAManualSyncFailingMidDrainReportsSyncFailedWithTheStatusAfterTheEarlierRowsWereDestroyed() {
    let h = harness(3)
    h.transport.script(syncReply(200), syncReply(503))
    let result = h.manual()
    XCTAssertEqual(
      result,
      SyncResult(uploadedRecordJson: ["{\"rec\":1}"], error: SyncError(code: "SYNC_FAILED", status: 503)))
    XCTAssertEqual(h.store.ids, [2, 3])
    XCTAssertEqual(h.store.openClaimRows, 0)
  }

  func testACancelledManualSyncReportsSyncFailedWithStatus0AndUnlocks() {
    let h = harness(1)
    h.transport.script(.failure(CancellationError()))
    let result = h.manual()
    XCTAssertEqual(result, SyncResult(uploadedRecordJson: [], error: SyncError(code: "SYNC_FAILED", status: 0)))
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.store.ids, [1])
  }

  func testAManualSyncWithABlankUrlReportsNoUrlAndDeletesAndTouchesNothing() {
    let h = harness(2, HttpSyncConfig(url: "  "))
    let result = h.manual()
    XCTAssertEqual(result, SyncResult(uploadedRecordJson: [], error: SyncError(code: "NO_URL", status: 0)))
    XCTAssertEqual(h.store.ids, [1, 2])
    XCTAssertTrue(h.log.items.isEmpty, "\(h.log.items)")
  }

  func testAManualSyncRequestedDuringADrainWaitsForItsTurnAndNeverRunsConcurrently() {
    let executor = SyncQueueExecutor()
    let h = SyncHarness(executor: executor)
    h.store.seed(1)
    let started = DispatchSemaphore(value: 0)
    let release = DispatchSemaphore(value: 0)
    h.transport.handler = { _ in
      started.signal()
      _ = release.wait(timeout: .now() + 5)
      return HttpResponse(status: 200)
    }
    h.auto()
    XCTAssertEqual(started.wait(timeout: .now() + 5), .success)
    let done = DispatchSemaphore(value: 0)
    var result: SyncResult?
    h.coordinator.sync {
      result = $0
      done.signal()
    }
    XCTAssertEqual(done.wait(timeout: .now() + 0.3), .timedOut, "manual sync ran during the drain")
    XCTAssertEqual(h.store.pruneCount, 1)
    release.signal()
    XCTAssertEqual(done.wait(timeout: .now() + 5), .success)
    XCTAssertEqual(result, SyncResult(uploadedRecordJson: [], error: nil))
    XCTAssertEqual(h.transport.maxInFlight, 1)
    let items = h.log.items
    guard let event = items.firstIndex(of: "event:200:true"), let lastPrune = items.lastIndex(of: "prune") else {
      return XCTFail("missing log entries: \(items)")
    }
    XCTAssertLessThan(event, lastPrune, "\(items)")
  }

  func testTriggersFromManyThreadsDuringADrainNeverRunTwoDrainsAtOnce() {
    let executor = SyncQueueExecutor()
    let h = SyncHarness(executor: executor)
    h.store.seed(1)
    let started = DispatchSemaphore(value: 0)
    let release = DispatchSemaphore(value: 0)
    h.transport.handler = { _ in
      started.signal()
      _ = release.wait(timeout: .now() + 5)
      return HttpResponse(status: 200)
    }
    h.auto()
    XCTAssertEqual(started.wait(timeout: .now() + 5), .success)
    DispatchQueue.concurrentPerform(iterations: 8) { _ in
      for _ in 0..<10 { h.auto(.heartbeat) }
    }
    release.signal()
    let idle = DispatchSemaphore(value: 0)
    executor.execute { idle.signal() }
    XCTAssertEqual(idle.wait(timeout: .now() + 5), .success)
    XCTAssertEqual(h.transport.maxInFlight, 1)
    XCTAssertEqual(h.store.pruneCount, 2)
  }

  func testAManualSyncQueuedDuringADrainRunsRightAfterThatDrainEvenWhileTriggersKeepArriving() {
    let executor = SyncQueueExecutor()
    let h = SyncHarness(executor: executor)
    h.store.seed(1)
    let started = DispatchSemaphore(value: 0)
    let release = DispatchSemaphore(value: 0)
    let sends = SyncCounter()
    h.transport.handler = { [unowned h] _ in
      let n = sends.increment()
      if n == 1 {
        started.signal()
        _ = release.wait(timeout: .now() + 5)
      }
      if n <= 60 { h.auto(.heartbeat) }
      return HttpResponse(status: 500)
    }
    h.auto()
    XCTAssertEqual(started.wait(timeout: .now() + 5), .success)
    let done = DispatchSemaphore(value: 0)
    let requestsWhenDone = SyncCounter()
    h.coordinator.sync { [unowned h] _ in
      for _ in 0..<h.transport.requests.count { _ = requestsWhenDone.increment() }
      done.signal()
    }
    release.signal()
    XCTAssertEqual(done.wait(timeout: .now() + 5), .success, "manual sync starved")
    // The drain it queued behind sent one request, its own drain sent the second.
    XCTAssertEqual(requestsWhenDone.value, 2)
    let deadline = Date().addingTimeInterval(5)
    while sends.value < 61 && Date() < deadline { Thread.sleep(forTimeInterval: 0.005) }
    let idle = DispatchSemaphore(value: 0)
    executor.execute { idle.signal() }
    XCTAssertEqual(idle.wait(timeout: .now() + 5), .success)
    XCTAssertEqual(h.transport.maxInFlight, 1)
  }

  func testACancellationDuringADrainStillRunsTheTriggerMergedDuringIt() {
    let h = harness(2)
    h.transport.handler = { [unowned h] _ in
      if h.transport.requests.count == 1 {
        h.auto(.heartbeat)
        throw CancellationError()
      }
      return HttpResponse(status: 200)
    }
    h.auto()
    XCTAssertEqual(h.store.pruneCount, 2)
    XCTAssertEqual(h.store.ids, [])
  }

  func testAutoSyncSwitchedOffDuringADrainStopsBeforeTheNextRequest() {
    let h = harness(3)
    h.transport.handler = { [unowned h] _ in
      var c = h.config
      c.autoSync = false
      h.config = c
      return HttpResponse(status: 200)
    }
    h.auto()
    XCTAssertEqual(h.transport.requests.count, 1)
    XCTAssertEqual(h.store.ids, [2, 3])
  }

  func testDiagLinesAndHttpEventsNeverCarryCoordinatesBodiesHeaderValuesParamsOrTheUrlQueryAndUserinfo() {
    let secrets = ["48.858370", "2.294481", "HEADERSECRET", "PARAMSECRET", "TOKENSECRET", "userinfosecret", "pwsecret"]
    let diag = RecordingDiag()
    let h = SyncHarness(diag: diag)
    h.store.payload = { "{\"lat\":48.858370,\"lng\":2.294481,\"id\":\($0)}" }
    h.store.seed(12)
    let url = "https://userinfosecret:pwsecret@api.example.com/v1/locations?token=TOKENSECRET"
    let base = HttpSyncConfig(
      url: url, headers: ["Authorization": .string("Bearer HEADERSECRET"), "X-Count": .int(5)],
      params: ["p": .string("PARAMSECRET")])
    h.config = base
    h.transport.script(
      syncReply(200),
      .failure(SyncLeaky(message: "failed at \(url) with HEADERSECRET and 48.858370")),
      syncReply(307, location: "https://evil.example.org/x?token=TOKENSECRET"),
      syncReply(500, body: "server says no"),
      .failure(CancellationError()))
    for _ in 0..<4 { h.auto() }
    h.store.claimFailure = SyncLeaky(message: "PARAMSECRET")
    h.auto()
    var batched = base
    batched.batchSync = true
    batched.rootProperty = "."
    h.config = batched
    h.auto()
    h.config = base
    _ = h.manual()
    XCTAssertTrue(diag.lines.contains { $0.hasPrefix("event=syncTransportError") }, "\(diag.lines)")
    XCTAssertTrue(diag.lines.contains { $0.hasPrefix("event=syncBodyError") }, "\(diag.lines)")
    let seen = diag.lines + h.events.list.map { "\($0.success) \($0.status) \($0.responseText)" }
    XCTAssertFalse(h.events.list.isEmpty)
    for secret in secrets { XCTAssertTrue(seen.allSatisfy { !$0.contains(secret) }, "\(secret) leaked: \(seen)") }
  }
}
