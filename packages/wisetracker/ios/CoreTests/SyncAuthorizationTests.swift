import Foundation
import XCTest

@testable import WiseTrackerCore
@testable import enum WiseTrackerCore.SortOrder

private let uploadUrl = "https://api.example.com/v1/locations"
private let nowMs: Int64 = 1_700_000_000_000
private let nowS: Int64 = 1_700_000_000

/// An upload queue with claim, destroy, unlock and a reload that can be told which rows survive.
private final class AuthSyncStore: UploadStorePort, @unchecked Sendable {
  struct Row {
    var id: Int64
    var claimId: String?
  }

  private let lock = NSLock()
  private let log: AuthLog
  private var rows: [Row] = []
  private var nextClaim = 0
  private(set) var claims = 0
  var reloadKeeps: ((Int64) -> Bool)?
  var reloadFailure: Error?
  private(set) var reloadedClaimIds: [String] = []

  init(log: AuthLog) { self.log = log }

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

  private func records(_ claimId: String, _ picked: [Row]) -> UploadClaim {
    UploadClaim(
      claimId: claimId, sessionId: "session-1",
      records: picked.map {
        ClaimedLocation(id: $0.id, uuid: "u\($0.id)", recordJson: "{\"rec\":\($0.id)}", payloadJson: "{\"id\":\($0.id)}")
      })
  }

  func claim(limit: Int?, order: SortOrder, sessionId: String, nowMs: Int64) throws -> UploadClaim {
    lock.lock()
    defer { lock.unlock() }
    log.add("claim")
    claims += 1
    let free = rows.filter { $0.claimId == nil }.sorted { $0.id < $1.id }
    let picked = limit.map { Array(free.prefix($0)) } ?? free
    nextClaim += 1
    let claimId = "claim-\(nextClaim)"
    for p in picked { if let i = rows.firstIndex(where: { $0.id == p.id }) { rows[i].claimId = claimId } }
    return records(claimId, picked.map { Row(id: $0.id, claimId: claimId) })
  }

  func reloadClaim(claimId: String) throws -> UploadClaim {
    lock.lock()
    defer { lock.unlock() }
    reloadedClaimIds.append(claimId)
    if let failure = reloadFailure { throw failure }
    if let keep = reloadKeeps { rows.removeAll { $0.claimId == claimId && !keep($0.id) } }
    return records(claimId, rows.filter { $0.claimId == claimId }.sorted { $0.id < $1.id })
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

  func prune() throws {}
}

private final class AuthSyncRpc: RpcSink, @unchecked Sendable {
  private let lock = NSLock()
  private let log: AuthLog
  private let store: AuthSyncStore
  private var storage: [(status: Int, locked: Int, body: String)] = []

  init(log: AuthLog, store: AuthSyncStore) {
    self.log = log
    self.store = store
  }

  var calls: [(status: Int, locked: Int, body: String)] {
    lock.lock()
    defer { lock.unlock() }
    return storage
  }

  func responseBody(status: Int, body: String) {
    let locked = store.openClaimRows
    lock.lock()
    storage.append((status, locked, body))
    lock.unlock()
    log.add("rpc:\(status)")
  }
}

private final class AuthSyncHttpEvents: HttpEventSink, @unchecked Sendable {
  private let lock = NSLock()
  private let log: AuthLog
  private var storage: [HttpEvent] = []

  init(log: AuthLog) { self.log = log }

  var list: [HttpEvent] {
    lock.lock()
    defer { lock.unlock() }
    return storage
  }

  func http(_ event: HttpEvent) {
    lock.lock()
    storage.append(event)
    lock.unlock()
    log.add("http:\(event.status):\(event.success)")
  }
}

private final class FixedNetwork: NetworkStatePort {
  func state() -> NetworkState { NetworkState(connected: true, onWifi: true) }
}

private final class InlineExecutor: SyncExecutor {
  func execute(_ task: @escaping () -> Void) { task() }
}

private final class AuthSyncHarness: @unchecked Sendable {
  let log = AuthLog()
  let store: AuthSyncStore
  let transport = ScriptedTransport()
  let authConfig: FakeAuthConfig
  let authEvents = AuthEvents()
  let httpEvents: AuthSyncHttpEvents
  let rpc: AuthSyncRpc
  var syncConfig: HttpSyncConfig
  var wallMs: Int64 = nowMs
  private let queueLock = NSLock()
  private var uploadQueue: [ScriptStep] = []
  private var refreshQueue: [ScriptStep] = []
  var onUpload: ((SentRequest) -> Void)?
  var onRefresh: ((SentRequest) -> Void)?
  var service: AuthorizationService!
  var coordinator: SyncCoordinator!

  var uploads: [SentRequest] { transport.requests.filter { $0.url != refreshUrl0 } }
  var refreshes: [SentRequest] { transport.requests.filter { $0.url == refreshUrl0 } }

  init(
    _ state: AuthState = authState(), rows: Int = 1, syncConfig: HttpSyncConfig = HttpSyncConfig(url: uploadUrl),
    diag: DiagSink? = nil
  ) {
    self.syncConfig = syncConfig
    store = AuthSyncStore(log: log)
    store.seed(rows)
    authConfig = FakeAuthConfig(state)
    httpEvents = AuthSyncHttpEvents(log: log)
    rpc = AuthSyncRpc(log: log, store: store)
    transport.log = log
    authConfig.log = log
    authEvents.log = log
    transport.handler = { [unowned self] req in
      let refresh = req.url == refreshUrl0
      (refresh ? self.onRefresh : self.onUpload)?(req)
      self.queueLock.lock()
      let item: ScriptStep?
      if refresh {
        item = self.refreshQueue.isEmpty ? nil : self.refreshQueue.removeFirst()
      } else {
        item = self.uploadQueue.isEmpty ? nil : self.uploadQueue.removeFirst()
      }
      self.queueLock.unlock()
      switch item {
      case .failure(let error): throw error
      case .response(let response): return response
      case .none:
        return refresh
          ? HttpResponse(
            status: 200, body: #"{"access_token":"AT-new","refresh_token":"RT-new","expires_in":3600}"#)
          : HttpResponse(status: 204)
      }
    }
    service = AuthorizationService(
      config: authConfig, transport: transport, clockMs: { [unowned self] in self.wallMs }, events: authEvents,
      diag: diag)
    coordinator = SyncCoordinator(
      store: store, transport: transport, network: FixedNetwork(), events: httpEvents, rpc: rpc,
      clock: { 5_000 }, executor: InlineExecutor(), config: { [unowned self] in self.syncConfig },
      sessionId: "session-1", diag: diag, auth: service)
  }

  func upload(_ items: ScriptStep...) {
    queueLock.lock()
    uploadQueue.append(contentsOf: items)
    queueLock.unlock()
  }

  func refresh(_ items: ScriptStep...) {
    queueLock.lock()
    refreshQueue.append(contentsOf: items)
    queueLock.unlock()
  }

  func manual() -> SyncResult {
    var result: SyncResult?
    coordinator.sync { result = $0 }
    return result ?? SyncResult(uploadedRecordJson: [], error: SyncError(code: "NOT_COMPLETED", status: -1))
  }
}

extension SentRequest {
  fileprivate var auth: String? { headers["Authorization"] }
}

final class SyncAuthorizationTests: XCTestCase {
  // MARK: upload header (decision 2)

  func testAJwtTokenIsSentAsABearerAndReplacesAConfiguredAuthorizationHeader() throws {
    let h = AuthSyncHarness(
      authState(access: "AT-old"),
      syncConfig: HttpSyncConfig(
        url: uploadUrl, headers: ["authorization": .string("Basic abc"), "X-Id": .string("7")]))
    _ = h.manual()
    XCTAssertEqual(h.uploads.count, 1)
    let sent = try XCTUnwrap(h.uploads.first)
    same("authorization", "Bearer AT-old", sent.auth)
    XCTAssertEqual(sent.headers.keys.filter { $0.lowercased() == "authorization" }.count, 1)
    same("other header", "7", sent.headers["X-Id"])
  }

  func testASasTokenIsSentWithoutBearer() throws {
    let h = AuthSyncHarness(authState(access: "SAS-old", strategy: "SAS"))
    _ = h.manual()
    same("authorization", "SAS-old", try XCTUnwrap(h.uploads.first).auth)
  }

  func testWithoutAnAccessTokenTheConfiguredAuthorizationHeaderIsKept() throws {
    let h = AuthSyncHarness(
      authState(access: ""),
      syncConfig: HttpSyncConfig(url: uploadUrl, headers: ["Authorization": .string("Basic abc")]))
    _ = h.manual()
    same("authorization", "Basic abc", try XCTUnwrap(h.uploads.first).auth)
  }

  func testTheTokenHeaderIsAlsoSentOnASameHostRedirect() throws {
    let h = AuthSyncHarness(authState(access: "AT-old"))
    h.upload(scriptReply(307, location: "https://api.example.com/v2/locations"), scriptReply(204))
    _ = h.manual()
    XCTAssertEqual(h.uploads.count, 2)
    same("redirected authorization", "Bearer AT-old", h.uploads[1].auth)
  }

  // MARK: proactive refresh (decision 3)

  func testATokenCloseToExpiryIsRefreshedBeforeTheFirstRequestAndTheUploadUsesTheNewToken() throws {
    let h = AuthSyncHarness(authState(expires: nowS + 30))
    _ = h.manual()
    XCTAssertEqual(
      Array(h.log.items.prefix(5)),
      ["claim", "send:\(refreshUrl0)", "save", "auth:true", "send:\(uploadUrl)"])
    same("authorization", "Bearer AT-new", try XCTUnwrap(h.uploads.first).auth)
    XCTAssertEqual(h.store.ids, [])
  }

  func testTheRowsStayClaimedWhileTheProactiveRefreshRuns() {
    let h = AuthSyncHarness(authState(expires: nowS + 30))
    var locked = -1
    h.onRefresh = { _ in locked = h.store.openClaimRows }
    _ = h.manual()
    XCTAssertEqual(locked, 1)
  }

  func testAFailedProactiveRefreshStillUploadsWithTheOldToken() throws {
    let h = AuthSyncHarness(authState(expires: nowS + 30))
    h.refresh(scriptReply(500))
    let result = h.manual()
    XCTAssertNil(result.error)
    same("authorization", "Bearer AT-old", try XCTUnwrap(h.uploads.first).auth)
    XCTAssertEqual(h.authEvents.list.first?.error, "HTTP_500")
  }

  func testATokenThatIsNotDueIsNotRefreshed() {
    let h = AuthSyncHarness(authState(expires: nowS + 3600))
    _ = h.manual()
    XCTAssertTrue(h.refreshes.isEmpty)
  }

  func testAProactiveRefreshIsMadeOncePerClaimOnlyWhenDue() {
    let h = AuthSyncHarness(authState(expires: nowS + 30), rows: 2)
    _ = h.manual()
    XCTAssertEqual(h.refreshes.count, 1)
    XCTAssertEqual(h.uploads.count, 2)
    same("second upload token", "Bearer AT-new", h.uploads[1].auth)
  }

  func testTheRefreshUsesTheUploadTimeout() {
    let h = AuthSyncHarness(
      authState(expires: nowS + 30), syncConfig: HttpSyncConfig(url: uploadUrl, timeoutMs: 7000))
    _ = h.manual()
    XCTAssertEqual(h.refreshes.first?.timeoutMs, 7000)
    XCTAssertEqual(h.uploads.first?.timeoutMs, 7000)
    let d = AuthSyncHarness(
      authState(expires: nowS + 30), syncConfig: HttpSyncConfig(url: uploadUrl, timeoutMs: 0))
    _ = d.manual()
    XCTAssertEqual(d.refreshes.first?.timeoutMs, 60_000)
  }

  // MARK: 401 flow (decision 4, phase-4 4.10)

  func testA401RefreshesAndRetriesOnceUnderTheSameClaimAndThen204DestroysTheRows() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401, body: "expired"), scriptReply(204))
    let result = h.manual()
    XCTAssertNil(result.error)
    XCTAssertEqual(
      Array(h.log.items.prefix(12)),
      [
        "claim", "send:\(uploadUrl)", "http:401:false", "send:\(refreshUrl0)", "save", "auth:true",
        "send:\(uploadUrl)", "destroy", "unlock", "http:204:true", "rpc:401", "rpc:204",
      ])
    XCTAssertEqual(h.store.claims, 2, "one claim for the rows, one empty claim that ends the drain")
    same("first token", "Bearer AT-old", h.uploads[0].auth)
    same("retry token", "Bearer AT-new", h.uploads[1].auth)
    XCTAssertEqual(
      h.httpEvents.list,
      [HttpEvent(success: false, status: 401, responseText: "expired"), HttpEvent(success: true, status: 204, responseText: "")])
    XCTAssertEqual(h.store.ids, [])
    XCTAssertEqual(h.refreshes.count, 1)
  }

  func testTheRowsStayLockedWhileTheRefreshRuns() {
    let h = AuthSyncHarness(rows: 2, syncConfig: HttpSyncConfig(url: uploadUrl, batchSync: true))
    h.upload(scriptReply(401))
    var locked = -1
    h.onRefresh = { _ in locked = h.store.openClaimRows }
    _ = h.manual()
    XCTAssertEqual(locked, 2)
  }

  func testASecond401AfterTheRetryUnlocksAndHaltsWithoutAnotherRefresh() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401, body: "first"), scriptReply(401, body: "second"))
    let result = h.manual()
    XCTAssertEqual(result.error, SyncError(code: "SYNC_FAILED", status: 401))
    XCTAssertEqual(h.refreshes.count, 1)
    XCTAssertEqual(h.uploads.count, 2)
    XCTAssertEqual(
      h.httpEvents.list,
      [
        HttpEvent(success: false, status: 401, responseText: "first"),
        HttpEvent(success: false, status: 401, responseText: "second"),
      ])
    XCTAssertEqual(h.rpc.calls.map { $0.status }, [401, 401])
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.authEvents.list.count, 1)
  }

  func testEveryRpcBodyIsDeliveredInOrderAfterTheClaimIsUnlocked() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401, body: "first"), scriptReply(401, body: "second"))
    _ = h.manual()
    XCTAssertEqual(h.rpc.calls.map { $0.locked }, [0, 0])
    XCTAssertEqual(h.rpc.calls.map { $0.body }, ["first", "second"])
  }

  func testTheFirst401sHttpEventStillGoesOutBeforeTheRetryWhileItsRpcBodyWaits() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401, body: "first"), scriptReply(204))
    var eventsBeforeRetry = -1
    var rpcBeforeRetry = -1
    h.onUpload = { _ in
      if h.uploads.count == 2 {
        eventsBeforeRetry = h.httpEvents.list.count
        rpcBeforeRetry = h.rpc.calls.count
      }
    }
    _ = h.manual()
    XCTAssertEqual(eventsBeforeRetry, 1)
    XCTAssertEqual(rpcBeforeRetry, 0)
    XCTAssertEqual(h.rpc.calls.map { $0.locked }, [0, 0])
    XCTAssertEqual(h.rpc.calls.map { $0.body }, ["first", ""])
  }

  func testAFailedRefreshStillDeliversTheHeldRpcBodyAfterTheUnlock() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401, body: "expired"))
    h.refresh(scriptReply(500))
    _ = h.manual()
    XCTAssertEqual(h.rpc.calls.map { $0.locked }, [0])
  }

  func testAFailedRefreshAfter401UnlocksAndHaltsWithOneHttpEventForThatAttempt() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401, body: "expired"))
    h.refresh(scriptReply(500))
    let result = h.manual()
    XCTAssertEqual(result.error, SyncError(code: "SYNC_FAILED", status: 401))
    XCTAssertEqual(h.httpEvents.list, [HttpEvent(success: false, status: 401, responseText: "expired")])
    XCTAssertEqual(h.rpc.calls.map { $0.status }, [401])
    XCTAssertEqual(h.uploads.count, 1)
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.authEvents.list.first?.error, "HTTP_500")
  }

  func testA401WithoutRefreshConfiguredFailsLikeBeforeAndReadsTheBodyAfterTheUnlock() {
    let h = AuthSyncHarness(authState(url: ""))
    h.upload(scriptReply(401, body: "no"))
    let result = h.manual()
    XCTAssertEqual(result.error, SyncError(code: "SYNC_FAILED", status: 401))
    XCTAssertTrue(h.refreshes.isEmpty)
    XCTAssertEqual(h.httpEvents.list, [HttpEvent(success: false, status: 401, responseText: "no")])
    XCTAssertEqual(h.rpc.calls.map { $0.locked }, [0])
    XCTAssertTrue(h.authEvents.list.isEmpty)
  }

  func testA401AfterAProactiveRefreshDoesNotRefreshAgain() {
    let h = AuthSyncHarness(authState(expires: nowS + 30))
    h.upload(scriptReply(401))
    let result = h.manual()
    XCTAssertEqual(result.error, SyncError(code: "SYNC_FAILED", status: 401))
    XCTAssertEqual(h.refreshes.count, 1)
    XCTAssertEqual(h.uploads.count, 1)
  }

  func testA401AfterAFailedProactiveRefreshDoesNotRefreshAgainEither() {
    let h = AuthSyncHarness(authState(expires: nowS + 30))
    h.refresh(scriptReply(500))
    h.upload(scriptReply(401))
    _ = h.manual()
    XCTAssertEqual(h.refreshes.count, 1)
  }

  func testARefreshAnswering2xxWithoutATokenHaltsTheUploadAsA401() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401))
    h.refresh(scriptReply(200, body: #"{"hello":"world"}"#))
    let result = h.manual()
    XCTAssertEqual(result.error, SyncError(code: "SYNC_FAILED", status: 401))
    XCTAssertEqual(h.authEvents.list.count, 1)
    XCTAssertEqual(h.authEvents.list.first?.success, true)
    XCTAssertEqual(h.authEvents.list.first?.error, "NO_TOKEN")
    XCTAssertEqual(h.uploads.count, 1)
    XCTAssertEqual(h.store.openClaimRows, 0)
  }

  func testARefreshRedirectIsRefusedAndTheUploadHalts() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401))
    h.refresh(scriptReply(307, location: "https://auth.example.com/other"))
    let result = h.manual()
    XCTAssertEqual(result.error, SyncError(code: "SYNC_FAILED", status: 401))
    XCTAssertEqual(h.refreshes.count, 1)
    XCTAssertEqual(h.authEvents.list.first?.error, "REDIRECT_REFUSED")
  }

  // MARK: setConfig during the flow (decision 7)

  func testATokenTheAppSetDuringTheRefreshIsNotOverwrittenAndTheUploadRetriesWithIt() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401), scriptReply(204))
    h.onRefresh = { _ in
      var s = h.authConfig.state
      s.accessToken = "AT-app"
      s.refreshToken = "RT-app"
      h.authConfig.state = s
    }
    let result = h.manual()
    XCTAssertNil(result.error)
    same("kept access token", "AT-app", h.authConfig.state.accessToken)
    same("kept refresh token", "RT-app", h.authConfig.state.refreshToken)
    XCTAssertTrue(h.authConfig.writes.isEmpty)
    same("retry token", "Bearer AT-app", h.uploads[1].auth)
    XCTAssertEqual(h.store.ids, [])
  }

  func testATokenTheAppSetWhileTheUploadWasInFlightIsUsedForTheRetryWithoutARefresh() {
    let h = AuthSyncHarness()
    h.onUpload = { _ in
      if h.uploads.count == 1 {
        var s = h.authConfig.state
        s.accessToken = "AT-app"
        h.authConfig.state = s
      }
    }
    h.upload(scriptReply(401), scriptReply(204))
    let result = h.manual()
    XCTAssertNil(result.error)
    XCTAssertTrue(h.refreshes.isEmpty)
    same("retry token", "Bearer AT-app", h.uploads[1].auth)
  }

  // MARK: the retry re-reads the claim

  func testTheRetryReReadsTheClaimAndSendsOnlyTheRowsThatStillExist() {
    let h = AuthSyncHarness(rows: 3, syncConfig: HttpSyncConfig(url: uploadUrl, batchSync: true))
    h.upload(scriptReply(401), scriptReply(204))
    h.store.reloadKeeps = { $0 != 2 }
    _ = h.manual()
    XCTAssertEqual(h.uploads.count, 2)
    XCTAssertTrue(h.uploads[0].body.contains("\"id\":2"))
    XCTAssertFalse(h.uploads[1].body.contains("\"id\":2"))
    XCTAssertTrue(h.uploads[1].body.contains("\"id\":1") && h.uploads[1].body.contains("\"id\":3"))
    XCTAssertEqual(h.store.ids, [])
  }

  func testIfEveryRowWasDeletedDuringTheRefreshNothingIsRetriedAndTheDrainContinues() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401))
    h.store.reloadKeeps = { _ in false }
    let result = h.manual()
    XCTAssertNil(result.error)
    XCTAssertEqual(h.uploads.count, 1)
    XCTAssertEqual(h.httpEvents.list, [HttpEvent(success: false, status: 401, responseText: "")])
  }

  func testTheStoreIsAskedToReloadExactlyTheClaimThatGotThe401() {
    let h = AuthSyncHarness(rows: 3, syncConfig: HttpSyncConfig(url: uploadUrl, batchSync: true, maxBatchSize: 2))
    h.upload(scriptReply(401), scriptReply(204), scriptReply(204))
    let result = h.manual()
    XCTAssertNil(result.error)
    XCTAssertEqual(h.store.reloadedClaimIds, ["claim-1"])
    XCTAssertEqual(h.uploads.count, 3)
  }

  func testAStoreThatFailsToReReadTheClaimHaltsTheSyncWithoutResendingAndUnlocksTheRows() {
    let h = AuthSyncHarness()
    h.store.reloadFailure = AuthBoom()
    h.upload(scriptReply(401), scriptReply(204))
    let result = h.manual()
    XCTAssertEqual(result.error, SyncError(code: "SYNC_FAILED", status: 0))
    XCTAssertEqual(h.uploads.count, 1)
    XCTAssertEqual(h.store.ids, [1])
    XCTAssertEqual(h.store.openClaimRows, 0)
  }

  func testEachClaimMayRefreshOnce() {
    let h = AuthSyncHarness(rows: 2)
    h.upload(scriptReply(401), scriptReply(204), scriptReply(401), scriptReply(204))
    let result = h.manual()
    XCTAssertNil(result.error)
    XCTAssertEqual(h.refreshes.count, 2)
    XCTAssertEqual(h.uploads.count, 4)
  }

  // MARK: cancellation and automatic sync

  func testCancellationDuringTheRefreshUnlocksTheClaim() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401))
    h.refresh(.failure(CancellationError()))
    let result = h.manual()
    XCTAssertEqual(result.error, SyncError(code: "SYNC_FAILED", status: 0))
    XCTAssertEqual(h.store.openClaimRows, 0)
    XCTAssertEqual(h.store.ids, [1])
  }

  func testAnAutomaticSyncRefreshesAndRetriesToo() {
    let h = AuthSyncHarness()
    h.upload(scriptReply(401), scriptReply(204))
    h.coordinator.requestAutoSync(.newRecord)
    XCTAssertEqual(h.uploads.count, 2)
    XCTAssertEqual(h.refreshes.count, 1)
    XCTAssertEqual(h.store.ids, [])
  }
}

private let accessOld = "AT-old-9f3c1d7e"
private let refreshOld = "RT-old-4b8a2e61"
private let accessNew = "AT-new-71c0aa93"
private let refreshNew = "RT-new-5d2f8e04"
private let payloadSecret = "client-secret-77aa31bb"
private let headerSecret = "hdr-secret-55dd90ee"
private let allSecrets = [accessOld, refreshOld, accessNew, refreshNew, payloadSecret, headerSecret]

private struct AuthLeaky: Error, CustomStringConvertible {
  let message: String
  var description: String { message }
}

final class AuthorizationRedactionTests: XCTestCase {
  private func leaky() -> AuthState {
    authState(
      access: accessOld, refresh: refreshOld, expires: nowS + 30,
      payload: ["client_secret": payloadSecret, "refresh_token": "{refreshToken}"],
      headers: [
        "X-Client": headerSecret, "Authorization": "Bearer {accessToken}", "Content-Type": "application/json",
      ])
  }

  private func unknownExpiry() -> AuthState {
    var s = leaky()
    s.expires = -1
    return s
  }

  /// What a log reader, an event listener or a caller could see, grouped by where it came from.
  private func surfaces(_ h: AuthSyncHarness, _ diag: CapturingDiag, _ results: [SyncResult]) -> [String: String] {
    [
      "diagnostics": diag.lines.joined(separator: "\n"),
      "http events": h.httpEvents.list.map { "\($0.success) \($0.status) \($0.responseText)" }.joined(
        separator: "\n"),
      "authorization events": h.authEvents.list.map { "\($0)" }.joined(separator: "\n"),
      "sync results": results.map { "\($0)" }.joined(separator: "\n"),
    ]
  }

  private func assertNoSecret(_ surfaces: [String: String]) {
    for (where_, text) in surfaces {
      for (i, secret) in allSecrets.enumerated() {
        XCTAssertFalse(text.contains(secret), "secret #\(i) appears in \(where_)")
      }
    }
  }

  func testNoTokenOrSecretReachesDiagnosticsEventsOrResultsDuringAFullRefreshFlow() throws {
    let diag = CapturingDiag()
    let h = AuthSyncHarness(
      unknownExpiry(),
      syncConfig: HttpSyncConfig(url: uploadUrl, headers: ["X-\(accessOld)": .int(5)]), diag: diag)
    h.upload(
      scriptReply(401, body: "expired: \(accessOld) and \(refreshOld)"),
      scriptReply(204, body: "stored with \(accessNew)"))
    h.refresh(
      scriptReply(
        200,
        body:
          #"{"access_token":"\#(accessNew)","refresh_token":"\#(refreshNew)","expires_in":3600,"echo":"\#(payloadSecret) \#(headerSecret)","nested":{"jwt":"\#(accessNew)"}}"#
      ))
    let result = h.manual()
    // The flow really ran with the real tokens, so the scan below means something.
    XCTAssertNil(result.error)
    same("first upload token", "Bearer \(accessOld)", h.uploads[0].auth)
    same("retry upload token", "Bearer \(accessNew)", h.uploads[1].auth)
    XCTAssertTrue(try XCTUnwrap(h.refreshes.first).body.contains(payloadSecret))
    XCTAssertFalse(diag.lines.isEmpty)
    XCTAssertNotNil(h.authEvents.list.first?.response)
    assertNoSecret(surfaces(h, diag, [result]))
  }

  func testNoTokenOrSecretReachesDiagnosticsEventsOrResultsWhenEverythingFails() throws {
    let diag = CapturingDiag()
    let h = AuthSyncHarness(
      unknownExpiry(), syncConfig: HttpSyncConfig(url: uploadUrl, headers: ["X-\(refreshOld)": .int(5)]),
      diag: diag)
    // 1: a 401 whose body echoes the tokens, then a refresh failure whose body echoes them too.
    h.upload(scriptReply(401, body: "\(accessOld) \(refreshOld) \(payloadSecret)"))
    h.refresh(scriptReply(500, body: #"{"error":"bad \#(refreshOld)","access_token":"\#(accessNew)"}"#))
    let first = h.manual()
    // 2: transports that throw with the secrets in the error text.
    var s = h.authConfig.state
    s.expires = nowS - 5
    h.authConfig.state = s
    h.refresh(.failure(AuthLeaky(message: "refresh failed: Bearer \(accessOld) \(refreshOld) \(payloadSecret)")))
    h.upload(.failure(AuthLeaky(message: "upload failed: Authorization: Bearer \(accessOld)")))
    let second = h.manual()
    // 3: a refresh refused as a redirect, and one that answers 2xx without a token but with the secrets.
    h.upload(scriptReply(401))
    h.refresh(scriptReply(302, location: "https://evil.example.com/?t=\(accessOld)"))
    let third = h.manual()
    h.upload(scriptReply(401))
    h.refresh(scriptReply(200, body: #"{"note":"\#(accessOld) \#(refreshOld)","token":""}"#))
    let fourth = h.manual()
    XCTAssertEqual(first.error, SyncError(code: "SYNC_FAILED", status: 401))
    XCTAssertEqual(second.error, SyncError(code: "SYNC_FAILED", status: 0))
    XCTAssertEqual(third.error, SyncError(code: "SYNC_FAILED", status: 401))
    XCTAssertEqual(fourth.error, SyncError(code: "SYNC_FAILED", status: 401))
    XCTAssertFalse(diag.lines.isEmpty)
    assertNoSecret(surfaces(h, diag, [first, second, third, fourth]))
  }

  func testAKnownTokenInAnUploadResponseTextIsMaskedInTheHttpEvent() {
    let h = AuthSyncHarness(unknownExpiry())
    h.upload(scriptReply(401, body: "token \(accessOld) rejected"), scriptReply(204))
    _ = h.manual()
    same("first event text", "token [REDACTED] rejected", h.httpEvents.list[0].responseText)
  }

  func testADiagnosticsLineWithAKnownTokenIsMaskedWholeNotByPrefix() {
    let inner = CapturingDiag()
    let sink = RedactingDiagSink(inner) { [accessOld] }
    sink.log("event=x value=\(accessOld) tail=\(accessOld)ZZ")
    same("line", "event=x value=[REDACTED] tail=[REDACTED]ZZ", inner.lines[0])
  }
}
