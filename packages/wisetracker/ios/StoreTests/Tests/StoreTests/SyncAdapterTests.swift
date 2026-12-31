import Foundation
import Network
import XCTest

/// A tiny loopback HTTP server: one scripted reply per request, in order. Records the raw request text.
final class ScriptedServer {
  enum Reply {
    case raw(String)
    case hang
    case close
  }

  private let listener: NWListener
  private let queue = DispatchQueue(label: "scripted-server")
  private let lock = NSLock()
  private var replies: [Reply]
  private var held: [NWConnection] = []
  private var received: [String] = []
  private(set) var port: UInt16 = 0

  init(_ replies: [Reply]) throws {
    self.replies = replies
    let params = NWParameters.tcp
    params.requiredInterfaceType = .loopback
    listener = try NWListener(using: params, on: .any)
    let ready = DispatchSemaphore(value: 0)
    listener.stateUpdateHandler = { if case .ready = $0 { ready.signal() } }
    listener.newConnectionHandler = { [unowned self] in self.handle($0) }
    listener.start(queue: queue)
    XCTAssertEqual(ready.wait(timeout: .now() + 5), .success)
    port = listener.port!.rawValue
  }

  func stop() {
    listener.cancel()
    lock.lock()
    let all = held
    held = []
    lock.unlock()
    all.forEach { $0.cancel() }
  }

  var url: String { "http://127.0.0.1:\(port)/up" }
  var requests: [String] {
    lock.lock()
    defer { lock.unlock() }
    return received
  }

  private func handle(_ connection: NWConnection) {
    lock.lock()
    held.append(connection)
    lock.unlock()
    connection.start(queue: queue)
    read(connection, Data())
  }

  private func read(_ connection: NWConnection, _ soFar: Data) {
    connection.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [self] data, _, done, error in
      var buffer = soFar
      if let data { buffer.append(data) }
      let text = String(decoding: buffer, as: UTF8.self)
      if let range = text.range(of: "\r\n\r\n") {
        let head = text[..<range.lowerBound].lowercased()
        let length =
          head.components(separatedBy: "\r\n").first { $0.hasPrefix("content-length:") }
          .flatMap { Int($0.dropFirst(15).trimmingCharacters(in: .whitespaces)) } ?? 0
        if buffer.count >= text.utf8.distance(from: text.startIndex, to: range.upperBound) + length {
          respond(connection, text)
          return
        }
      }
      if done || error != nil { return }
      read(connection, buffer)
    }
  }

  private func respond(_ connection: NWConnection, _ request: String) {
    lock.lock()
    received.append(request)
    let reply = replies.isEmpty ? Reply.close : replies.removeFirst()
    lock.unlock()
    switch reply {
    case .hang: break
    case .close: connection.cancel()
    case .raw(let text):
      connection.send(content: Data(text.utf8), completion: .contentProcessed { _ in connection.cancel() })
    }
  }

  static func response(_ status: Int, headers: [String] = [], body: String = "") -> Reply {
    let head =
      (["HTTP/1.1 \(status) X", "Content-Length: \(body.utf8.count)", "Connection: close"] + headers)
      .joined(separator: "\r\n")
    return .raw(head + "\r\n\r\n" + body)
  }
}

final class URLSessionTransportTests: XCTestCase {
  func testARedirectIsNotFollowedAndItsLocationComesBack() throws {
    let server = try ScriptedServer([
      ScriptedServer.response(307, headers: ["Location: http://127.0.0.1:1/elsewhere"], body: "moved")
    ])
    defer { server.stop() }
    let r = try URLSessionTransport().send(method: "POST", url: server.url, headers: [:], body: "{}", timeoutMs: 5000)
    XCTAssertEqual(r.status, 307)
    XCTAssertEqual(r.locationHeader, "http://127.0.0.1:1/elsewhere")
    XCTAssertEqual(r.body, "moved")
    XCTAssertEqual(server.requests.count, 1)
  }

  func testMethodHeadersAndBodyReachTheServer() throws {
    let server = try ScriptedServer([ScriptedServer.response(200, body: "ok")])
    defer { server.stop() }
    let r = try URLSessionTransport().send(
      method: "PUT", url: server.url, headers: ["X-Probe": "abc"], body: "{\"a\":1}", timeoutMs: 5000)
    XCTAssertEqual(r.status, 200)
    let request = try XCTUnwrap(server.requests.first)
    XCTAssertTrue(request.hasPrefix("PUT /up "))
    XCTAssertTrue(request.lowercased().contains("x-probe: abc"))
    XCTAssertTrue(request.hasSuffix("{\"a\":1}"))
  }

  func testAnErrorStatusStillReturnsItsBody() throws {
    let server = try ScriptedServer([ScriptedServer.response(500, body: "boom")])
    defer { server.stop() }
    let r = try URLSessionTransport().send(method: "POST", url: server.url, headers: [:], body: "x", timeoutMs: 5000)
    XCTAssertEqual(r.status, 500)
    XCTAssertEqual(r.body, "boom")
  }

  func testTheBodyIsCappedAt64KiB() throws {
    let server = try ScriptedServer([ScriptedServer.response(200, body: String(repeating: "a", count: 300_000))])
    defer { server.stop() }
    let r = try URLSessionTransport().send(method: "POST", url: server.url, headers: [:], body: "x", timeoutMs: 5000)
    XCTAssertEqual(r.status, 200)
    XCTAssertEqual(r.body.utf8.count, 64 * 1024)
  }

  func testATimeoutIsStatusZeroAndHonoursTheConfiguredLength() throws {
    let server = try ScriptedServer([.hang])
    defer { server.stop() }
    let started = Date()
    let r = try URLSessionTransport().send(method: "POST", url: server.url, headers: [:], body: "x", timeoutMs: 400)
    XCTAssertEqual(r.status, 0)
    XCTAssertLessThan(Date().timeIntervalSince(started), 4)
  }

  func testAClosedConnectionAndARefusedConnectionAreStatusZero() throws {
    let server = try ScriptedServer([.close])
    defer { server.stop() }
    XCTAssertEqual(
      try URLSessionTransport().send(method: "POST", url: server.url, headers: [:], body: "x", timeoutMs: 5000).status, 0)
    XCTAssertEqual(
      try URLSessionTransport().send(
        method: "POST", url: "http://127.0.0.1:1/x", headers: [:], body: "x", timeoutMs: 5000
      ).status, 0)
    XCTAssertEqual(
      try URLSessionTransport().send(method: "POST", url: "not a url", headers: [:], body: "x", timeoutMs: 5000).status, 0)
  }

  func testCancellingTheRequestInFlightThrowsAndLaterRequestsThrowUntilCleared() throws {
    let server = try ScriptedServer([.hang, ScriptedServer.response(200)])
    defer { server.stop() }
    let transport = URLSessionTransport()
    DispatchQueue.global().asyncAfter(deadline: .now() + 0.3) { transport.cancelInFlight() }
    XCTAssertThrowsError(
      try transport.send(method: "POST", url: server.url, headers: [:], body: "x", timeoutMs: 20_000)
    ) { XCTAssertTrue($0 is CancellationError) }
    XCTAssertThrowsError(
      try transport.send(method: "POST", url: server.url, headers: [:], body: "x", timeoutMs: 20_000))
    transport.clearCancel()
    XCTAssertEqual(
      try transport.send(method: "POST", url: server.url, headers: [:], body: "x", timeoutMs: 5000).status, 200)
  }
}

final class SyncSupportTests: XCTestCase {
  private var dir: URL!

  override func setUpWithError() throws {
    dir = FileManager.default.temporaryDirectory.appendingPathComponent("wt-sync-\(UUID().uuidString)", isDirectory: true)
  }

  override func tearDownWithError() throws { try? FileManager.default.removeItem(at: dir) }

  func testLogHostKeepsOnlyTheHost() {
    XCTAssertEqual(SyncLog.host(of: "https://user:pw@Example.COM:8443/path/x?token=secret#f"), "example.com")
    XCTAssertEqual(SyncLog.host(of: "::::"), "invalid")
    XCTAssertEqual(SyncLog.host(of: ""), "invalid")
  }

  func testNetworkMappingAndRestoreDetection() {
    XCTAssertEqual(NetworkMapping.map(satisfied: true, wifi: true), NetworkState(connected: true, onWifi: true))
    XCTAssertEqual(NetworkMapping.map(satisfied: true, wifi: false), NetworkState(connected: true, onWifi: false))
    XCTAssertEqual(NetworkMapping.map(satisfied: false, wifi: true), NetworkState(connected: false, onWifi: false))
    var d = RestoreDetector()
    let up = NetworkState(connected: true, onWifi: true)
    let down = NetworkState(connected: false, onWifi: false)
    XCTAssertTrue(d.update(up), "the first connected state counts")
    XCTAssertFalse(d.update(up))
    XCTAssertFalse(d.update(down))
    XCTAssertTrue(d.update(up))
    var e = RestoreDetector()
    XCTAssertFalse(e.update(down))
  }

  func testRestoreDetectorFiresWhenWifiBecomesAvailable() {
    var d = RestoreDetector()
    let cell = NetworkState(connected: true, onWifi: false)
    let wifi = NetworkState(connected: true, onWifi: true)
    XCTAssertTrue(d.update(cell), "first connected")
    XCTAssertTrue(d.update(wifi), "cellular to Wi-Fi")
    XCTAssertFalse(d.update(wifi))
    XCTAssertFalse(d.update(cell), "Wi-Fi to cellular")
    XCTAssertTrue(d.update(wifi), "cellular to Wi-Fi again")
  }

  func testConfigReaderUsesDefaultsAndGivenValues() {
    let defaults = HttpConfigReader.read(ConfigNormalizer.defaults(platform: .ios))
    XCTAssertEqual(defaults.url, "")
    XCTAssertEqual(defaults.method, "POST")
    XCTAssertTrue(defaults.autoSync)
    XCTAssertEqual(defaults.timeoutMs, 60000)
    XCTAssertEqual(defaults.order, .asc)
    let cfg = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: [
        "http": .object([
          "url": .string("https://h.test/x"), "autoSyncThreshold": .int(5), "batchSync": .bool(true),
          "maxBatchSize": .int(10), "timeout": .int(1500), "disableAutoSyncOnCellular": .bool(true),
          "headers": .object(["A": .string("b")]),
        ]),
        "persistence": .object(["locationsOrderDirection": .string("DESC")]),
      ], reset: false, platform: .ios
    ).current
    let read = HttpConfigReader.read(cfg)
    XCTAssertEqual(read.url, "https://h.test/x")
    XCTAssertEqual(read.autoSyncThreshold, 5)
    XCTAssertTrue(read.batchSync)
    XCTAssertEqual(read.maxBatchSize, 10)
    XCTAssertEqual(read.timeoutMs, 1500)
    XCTAssertTrue(read.disableAutoSyncOnCellular)
    XCTAssertEqual(read.headers, ["A": .string("b")])
    XCTAssertEqual(read.order, .desc)
  }

  func testHttpEventPayloadHasTheThreeFields() {
    XCTAssertEqual(
      HttpEventPayload.make(HttpEvent(success: false, status: 500, responseText: "x")),
      .object(["success": .bool(false), "status": .int(500), "responseText": .string("x")]))
  }

  func testBridgeParsesRecordsInOrderAndNullsBadOnes() {
    let parsed = SyncBridge.parse(records: ["{\"uuid\":\"a\"}", "{\"uuid\":\"b\"}", "nope"])
    XCTAssertEqual((parsed[0] as? [String: Any])?["uuid"] as? String, "a")
    XCTAssertEqual((parsed[1] as? [String: Any])?["uuid"] as? String, "b")
    XCTAssertTrue(parsed[2] is NSNull)
  }

  func testBackgroundScopeEndsOnceAfterWorkAndExpiryCancelsTheRequest() {
    let lock = NSLock()
    var ended: [Int] = []
    var cancels = 0
    var handler: (() -> Void)?
    let scope = BackgroundDrainScope(
      begin: { _, onExpire in
        handler = onExpire
        return 7
      },
      end: { id in
        lock.lock()
        ended.append(id)
        lock.unlock()
      },
      cancelRequests: {
        lock.lock()
        cancels += 1
        lock.unlock()
      }, clearCancel: {}, expiryGraceSeconds: 2)
    var ran = false
    scope.run { ran = true }
    XCTAssertTrue(ran)
    XCTAssertEqual(ended, [7])

    ended = []
    let expired = expectation(description: "expiry handled")
    scope.run {
      DispatchQueue.global().async {
        handler?()
        expired.fulfill()
      }
      // The work is still running when the OS expires the task: the request is cancelled, the task is not yet ended.
      let until = Date().addingTimeInterval(1)
      while cancels == 0 && Date() < until { Thread.sleep(forTimeInterval: 0.01) }
      lock.lock()
      XCTAssertEqual(cancels, 1)
      XCTAssertEqual(ended, [])
      lock.unlock()
    }
    wait(for: [expired], timeout: 5)
    XCTAssertEqual(ended, [7], "ended once, after the work finished")
  }

  private func input(_ uuid: String, event: String? = nil, payload: String? = "{\"p\":1}", at: Int64) -> LocationRecordInput {
    LocationRecordInput(
      uuid: uuid, source: .tracking, event: event, occurredAtMs: at, insertedAtMs: at, recordJson: "{\"uuid\":\"\(uuid)\"}",
      payloadJson: payload, renderError: payload == nil ? "bad" : nil)
  }

  func testUploadStoreRecoversStaleClaimsAtOpenCountsAndPrunes() throws {
    let db = try TrackingDatabase(directory: dir)
    let cfg = ConfigNormalizer.defaults(platform: .ios)
    let now = Int64(Date().timeIntervalSince1970 * 1000)
    for (i, id) in ["a", "b", "c"].enumerated() {
      _ = try db.insertLocation(input(id, at: now + Int64(i)), enabled: true, config: cfg, nowMs: now)
    }
    _ = try db.insertLocation(input("nopayload", payload: nil, at: now), enabled: true, config: cfg, nowMs: now)
    XCTAssertEqual(try db.getUploadableCount(), 3, "rows without a payload do not count")
    let stale = try db.claim(limit: 2, order: .asc, sessionId: "dead-session", nowMs: now)
    XCTAssertEqual(stale.records.count, 2)
    XCTAssertEqual(try db.getUploadableCount(), 1, "claimed rows do not count")

    let store = TrackingUploadStore(db: db, sessionId: "live", config: { cfg })
    XCTAssertEqual(try store.uploadableCount(), 3, "the dead session's claim was recovered at open")
    let live = try store.claim(limit: 1, order: .asc, sessionId: "live", nowMs: now)
    XCTAssertEqual(live.records.map(\.uuid), ["a"])
    XCTAssertEqual(try store.destroyClaim(claimId: live.claimId), 1)
    XCTAssertEqual(try store.uploadableCount(), 2)

    var capped = cfg
    capped = ConfigNormalizer.commit(
      current: cfg, incoming: ["persistence": .object(["maxRecordsToPersist": .int(1)])], reset: false, platform: .ios
    ).current
    let pruning = TrackingUploadStore(db: db, sessionId: "live", config: { capped })
    try pruning.prune()
    XCTAssertEqual(try db.getCount(), 1)
  }

  func testReloadClaimReturnsOnlyTheRowsStillHeldByThatClaimInTheClaimsOrder() throws {
    let db = try TrackingDatabase(directory: dir)
    let cfg = ConfigNormalizer.defaults(platform: .ios)
    let now = Int64(Date().timeIntervalSince1970 * 1000)
    for (i, id) in ["a", "b", "c", "d"].enumerated() {
      _ = try db.insertLocation(input(id, at: now + Int64(i)), enabled: true, config: cfg, nowMs: now)
    }
    let store = TrackingUploadStore(db: db, sessionId: "s", config: { cfg })
    let first = try store.claim(limit: 2, order: .asc, sessionId: "s", nowMs: now)
    let second = try store.claim(limit: 2, order: .desc, sessionId: "s", nowMs: now)
    XCTAssertEqual(first.records.map(\.uuid), ["a", "b"])
    XCTAssertEqual(second.records.map(\.uuid), ["d", "c"])
    _ = try db.destroyLocation(uuid: "a")
    let firstAgain = try store.reloadClaim(claimId: first.claimId)
    XCTAssertEqual(firstAgain.claimId, first.claimId)
    XCTAssertEqual(firstAgain.records.map(\.uuid), ["b"])
    XCTAssertEqual(try store.reloadClaim(claimId: second.claimId).records.map(\.uuid), ["d", "c"])
    XCTAssertEqual(firstAgain.records.first?.payloadJson, first.records[1].payloadJson)
  }

  func testAnEmptyOrClosedClaimLeavesNoRememberedOrder() throws {
    let db = try TrackingDatabase(directory: dir)
    let cfg = ConfigNormalizer.defaults(platform: .ios)
    let now = Int64(Date().timeIntervalSince1970 * 1000)
    for (i, id) in ["a", "b"].enumerated() {
      _ = try db.insertLocation(input(id, at: now + Int64(i)), enabled: true, config: cfg, nowMs: now)
    }
    let store = TrackingUploadStore(db: db, sessionId: "s", config: { cfg })
    let first = try store.claim(limit: 1, order: .asc, sessionId: "s", nowMs: now)
    let second = try store.claim(limit: 1, order: .desc, sessionId: "s", nowMs: now)
    XCTAssertEqual(store.rememberedClaimCount, 2)
    _ = try store.destroyClaim(claimId: first.claimId)
    _ = try store.unlockClaim(claimId: second.claimId)
    XCTAssertEqual(store.rememberedClaimCount, 0)
    _ = try store.claim(limit: 5, order: .asc, sessionId: "s", nowMs: now)
    let empty = try store.claim(limit: 5, order: .asc, sessionId: "s", nowMs: now)
    XCTAssertEqual(empty.records.count, 0)
    XCTAssertEqual(store.rememberedClaimCount, 1)
  }

  func testReloadClaimOfAnUnlockedOrDestroyedClaimIsEmpty() throws {
    let db = try TrackingDatabase(directory: dir)
    let cfg = ConfigNormalizer.defaults(platform: .ios)
    let now = Int64(Date().timeIntervalSince1970 * 1000)
    for (i, id) in ["a", "b"].enumerated() {
      _ = try db.insertLocation(input(id, at: now + Int64(i)), enabled: true, config: cfg, nowMs: now)
    }
    let store = TrackingUploadStore(db: db, sessionId: "s", config: { cfg })
    let first = try store.claim(limit: 1, order: .asc, sessionId: "s", nowMs: now)
    let second = try store.claim(limit: 1, order: .asc, sessionId: "s", nowMs: now)
    _ = try store.unlockClaim(claimId: first.claimId)
    _ = try store.destroyClaim(claimId: second.claimId)
    XCTAssertEqual(try store.reloadClaim(claimId: first.claimId).records.count, 0)
    XCTAssertEqual(try store.reloadClaim(claimId: second.claimId).records.count, 0)
    XCTAssertEqual(try store.reloadClaim(claimId: "never-issued").records.count, 0)
  }

  func testStoreWrapperTriggersNewRecordAndMotionChangeOnlyForStoredRows() throws {
    let db = try TrackingDatabase(directory: dir)
    var triggers: [SyncTrigger] = []
    let store = NotifyingLocationStore(inner: db) { triggers.append($0) }
    let cfg = ConfigNormalizer.defaults(platform: .ios)
    let now = Int64(Date().timeIntervalSince1970 * 1000)
    _ = try store.insertLocation(input("a", at: now), enabled: true, config: cfg, nowMs: now)
    _ = try store.insertLocationWithOdometerState(
      input("b", event: "motionchange", at: now + 1), odometerStateJson: nil, enabled: true, config: cfg, nowMs: now)
    XCTAssertEqual(triggers, [.newRecord, .motionChange])
    let off = ConfigNormalizer.commit(
      current: cfg, incoming: ["persistence": .object(["maxRecordsToPersist": .int(0)])], reset: false, platform: .ios
    ).current
    _ = try store.insertLocation(input("c", at: now + 2), enabled: true, config: off, nowMs: now)
    XCTAssertEqual(triggers.count, 2, "a skipped insert is not a trigger")
  }

  private final class Collect: HttpEventSink {
    var events: [HttpEvent] = []
    func http(_ event: HttpEvent) { events.append(event) }
  }

  private final class InlineExecutor: SyncExecutor {
    func execute(_ task: @escaping () -> Void) { task() }
  }

  /// The coordinator on a real database and the real transport, against the loopback server.
  func testDrainOverRealStoreAndTransportDestroysOnSuccessAndKeepsRowsOnFailure() throws {
    let db = try TrackingDatabase(directory: dir)
    let now = Int64(Date().timeIntervalSince1970 * 1000)
    var cfg = ConfigNormalizer.defaults(platform: .ios)
    for id in ["a", "b"] { _ = try db.insertLocation(input(id, at: now), enabled: true, config: cfg, nowMs: now) }
    let server = try ScriptedServer([
      ScriptedServer.response(500, body: "no"), ScriptedServer.response(200), ScriptedServer.response(204),
    ])
    defer { server.stop() }
    cfg = ConfigNormalizer.commit(
      current: cfg, incoming: ["http": .object(["url": .string(server.url)])], reset: false, platform: .ios
    ).current
    let events = Collect()
    let coordinator = SyncCoordinator(
      store: TrackingUploadStore(db: db, sessionId: "s", config: { cfg }), transport: URLSessionTransport(),
      network: FixedNetwork(), events: events, rpc: NoopRpcSink(), clock: { now }, executor: InlineExecutor(),
      config: { HttpConfigReader.read(cfg) }, sessionId: "s")

    var first: SyncResult?
    coordinator.sync { first = $0 }
    XCTAssertEqual(first?.error, SyncError(code: "SYNC_FAILED", status: 500))
    XCTAssertEqual(try db.getUploadableCount(), 2, "a 500 leaves every row unlocked")

    var second: SyncResult?
    coordinator.sync { second = $0 }
    XCTAssertNil(second?.error)
    XCTAssertEqual(second?.uploadedRecordJson.count, 2)
    XCTAssertEqual(try db.getCount(), 0)
    XCTAssertEqual(events.events.map(\.status), [500, 200, 204])
    XCTAssertEqual(events.events.map(\.success), [false, true, true])
  }

  private final class FixedNetwork: NetworkStatePort {
    func state() -> NetworkState { NetworkState(connected: true, onWifi: true) }
  }
}
