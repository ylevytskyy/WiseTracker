import Foundation

public struct HttpResponse: Sendable, Equatable {
  public var status: Int
  public var locationHeader: String?
  public var body: String

  public init(status: Int, locationHeader: String? = nil, body: String = "") {
    self.status = status
    self.locationHeader = locationHeader
    self.body = body
  }
}

public struct HttpEvent: Sendable, Equatable {
  public var success: Bool
  public var status: Int
  public var responseText: String

  public init(success: Bool, status: Int, responseText: String) {
    self.success = success
    self.status = status
    self.responseText = responseText
  }
}

public protocol UploadStorePort: AnyObject {
  func claim(limit: Int?, order: SortOrder, sessionId: String, nowMs: Int64) throws -> UploadClaim
  func destroyClaim(claimId: String) throws -> Int
  func unlockClaim(claimId: String) throws -> Int
  /// The rows of `claimId` that still exist and are still held by that claim, in the claim's order, for the retry
  /// after a token refresh (rows may have been deleted meanwhile). An empty claim when none is left.
  func reloadClaim(claimId: String) throws -> UploadClaim
  func uploadableCount() throws -> Int
  func prune() throws
}

/// Network failures come back as status 0. Cancellation is thrown as `CancellationError`.
public protocol HttpTransportPort: AnyObject {
  func send(method: String, url: String, headers: [String: String], body: String, timeoutMs: Int) throws
    -> HttpResponse
}

public protocol NetworkStatePort: AnyObject {
  func state() -> NetworkState
}

public protocol HttpEventSink: AnyObject {
  func http(_ event: HttpEvent)
}

public protocol RpcSink: AnyObject {
  func responseBody(status: Int, body: String)
}

/// Runs tasks one at a time, in order. Tests use one that runs them inline.
public protocol SyncExecutor: AnyObject {
  func execute(_ task: @escaping () -> Void)
}

public struct SyncError: Sendable, Equatable {
  public var code: String
  public var status: Int

  public init(code: String, status: Int) {
    self.code = code
    self.status = status
  }
}

public struct SyncResult: Sendable, Equatable {
  public var uploadedRecordJson: [String]
  public var error: SyncError?

  public init(uploadedRecordJson: [String], error: SyncError?) {
    self.uploadedRecordJson = uploadedRecordJson
    self.error = error
  }
}

/// Runs one sync worker: every drain (automatic or manual) runs on `executor`, which must run its tasks one at
/// a time, in order (decision 2 of slice 8.2). The coordinator holds no lock during a drain, so the serial
/// executor is the only mutex. The `rpc` sink is called on the worker after the claim is settled; it must
/// not block waiting for the worker (enqueue, then return).
public final class SyncCoordinator: @unchecked Sendable {
  private static let successStatuses: Set<Int> = [200, 201, 204]
  private static let defaultTimeoutMs = 60_000
  private static let maxTextBytes = 64 * 1024

  private let store: UploadStorePort
  private let transport: HttpTransportPort
  private let network: NetworkStatePort
  private let events: HttpEventSink
  private let rpc: RpcSink
  private let clock: () -> Int64
  private let executor: SyncExecutor
  private let config: () -> HttpSyncConfig
  private let sessionId: String
  private let diag: DiagSink?
  private let auth: AuthorizationService?

  private let lock = NSLock()
  private var pending: SyncTrigger?
  private var workerQueued = false

  public init(
    store: UploadStorePort, transport: HttpTransportPort, network: NetworkStatePort,
    events: HttpEventSink, rpc: RpcSink, clock: @escaping () -> Int64, executor: SyncExecutor,
    config: @escaping () -> HttpSyncConfig, sessionId: String = UUID().uuidString, diag: DiagSink? = nil,
    auth: AuthorizationService? = nil
  ) {
    self.store = store
    self.transport = transport
    self.network = network
    self.events = events
    self.rpc = rpc
    self.clock = clock
    self.executor = executor
    self.config = config
    self.sessionId = sessionId
    // With an authorization service, every diagnostics line is masked for the secrets it knows.
    if let auth, let diag {
      self.diag = RedactingDiagSink(diag) { auth.knownSecrets() }
    } else {
      self.diag = diag
    }
    self.auth = auth
  }

  /// Asks for an automatic check. Triggers that arrive while one is queued or running merge into one pending
  /// check (the threshold bypass sticks) that is queued as its own executor task once the current one ends, so a
  /// manual `sync` queued meanwhile runs before it.
  public func requestAutoSync(_ trigger: SyncTrigger) {
    lock.lock()
    pending = pending.map { $0.merge(trigger) } ?? trigger
    let start = !workerQueued
    workerQueued = true
    lock.unlock()
    if start { executor.execute { [self] in runAutoCheck() } }
  }

  /// Queues one manual drain behind whatever is running and calls `completion` on the worker when it ends.
  public func sync(completion: @escaping (SyncResult) -> Void) {
    executor.execute { [self] in completion(runManual()) }
  }

  /// One conflated check. However it ends, a trigger merged meanwhile gets its own task; otherwise the worker is free.
  private func runAutoCheck() {
    lock.lock()
    let next = pending
    pending = nil
    if next == nil { workerQueued = false }
    lock.unlock()
    guard let trigger = next else { return }
    defer {
      lock.lock()
      let more = pending != nil
      if !more { workerQueued = false }
      lock.unlock()
      if more { executor.execute { [self] in runAutoCheck() } }
    }
    do {
      try automaticCheck(trigger)
    } catch is CancellationError {
      diag?.log("event=syncCancelled")
    } catch {
      diag?.log("event=syncHalted")
    }
  }

  private func automaticCheck(_ trigger: SyncTrigger) throws {
    let cfg = config()
    let count = cfg.autoSyncThreshold > 0 && !trigger.bypassThreshold ? try store.uploadableCount() : 0
    guard SyncTriggerGate.allowed(trigger: trigger, config: cfg, network: network.state(), uploadableCount: count)
    else { return }
    var uploaded: [String] = []
    _ = try drain(manual: false, uploaded: &uploaded)
  }

  private func runManual() -> SyncResult {
    guard !isBlank(config().url) else {
      return SyncResult(uploadedRecordJson: [], error: SyncError(code: "NO_URL", status: 0))
    }
    var uploaded: [String] = []
    var failedStatus: Int?
    do {
      failedStatus = try drain(manual: true, uploaded: &uploaded)
    } catch {
      if !(error is CancellationError) { diag?.log("event=syncHalted") }
      failedStatus = 0
    }
    return SyncResult(
      uploadedRecordJson: uploaded, error: failedStatus.map { SyncError(code: "SYNC_FAILED", status: $0) })
  }

  /// Uploads until the queue is empty. Returns the failing status (0 for no response), or nil when it ended cleanly.
  private func drain(manual: Bool, uploaded: inout [String]) throws -> Int? {
    try store.prune()
    while true {
      let cfg = config()
      if isBlank(cfg.url) { return nil }
      if !manual && !(cfg.autoSync && SyncTriggerGate.networkAllows(config: cfg, network: network.state())) {
        return nil
      }
      let claim = try store.claim(
        limit: UploadBody.chunkSize(batchSync: cfg.batchSync, maxBatchSize: cfg.maxBatchSize),
        order: cfg.order, sessionId: sessionId, nowMs: clock())
      if claim.records.isEmpty { return nil }
      // Rpc bodies produced while the claim is held wait here and go out, in order, once it is destroyed or unlocked.
      var heldRpc: [HttpResponse] = []
      let attempt: Attempt
      do {
        defer {
          // The claim is destroyed or unlocked by now: the rpc hand-off runs outside the critical section.
          for response in heldRpc { rpc.responseBody(status: response.status, body: response.body) }
        }
        attempt = try upload(claim, cfg, &uploaded, &heldRpc)
        if !attempt.emitted { emit(attempt, &heldRpc) }
      }
      if !attempt.success { return attempt.status }
    }
  }

  /// One `http` event for one attempt now; its body is queued on `heldRpc` for the rpc hook (see `drain`).
  private func emit(_ attempt: Attempt, _ heldRpc: inout [HttpResponse]) {
    let text = attempt.response?.body ?? ""
    events.http(HttpEvent(success: attempt.success, status: attempt.status, responseText: Self.capText(redact(text))))
    if let response = attempt.response, response.status != 0 { heldRpc.append(response) }
  }

  /// Masks the tokens the authorization service knows, before the text can leave in an event.
  private func redact(_ text: String) -> String {
    guard let auth else { return text }
    return SecretRedactor.redact(text, secrets: auth.knownSecrets())
  }

  /// `emitted`: the attempt's event went out and its rpc body is queued (a 401 that was refreshed after).
  private struct Attempt {
    let success: Bool
    let status: Int
    let response: HttpResponse?
    var emitted = false
  }

  /// The requests for one claim. Destroys the claim on success; unlocks it in every case (a no-op after destroy).
  /// A 401 with refresh configured is refreshed after once per claim (a proactive refresh counts), then the claim's
  /// rows are re-read and sent again; the 401 attempt itself emits its event right away and queues its rpc body on
  /// `heldRpc` (decision 8 of slice 8.2: rpc bodies go out only after the claim is settled).
  private func upload(
    _ claim: UploadClaim, _ cfg: HttpSyncConfig, _ uploaded: inout [String], _ heldRpc: inout [HttpResponse]
  ) throws -> Attempt {
    defer {
      do { _ = try store.unlockClaim(claimId: claim.claimId) } catch { diag?.log("event=syncUnlockFailed") }
    }
    var records = claim.records
    guard var body = bodyFor(records, cfg) else { return Attempt(success: false, status: 0, response: nil) }
    let timeoutMs = timeoutOf(cfg)
    var refreshAttempted = try auth?.refreshIfNeeded(timeoutMs: timeoutMs) ?? false
    while true {
      let state = try auth?.snapshot()
      var headers = UploadHeaders.merge(cfg.headers, diag: diag)
      if let state {
        headers = AuthHeader.apply(headers, strategy: state.strategy, accessToken: state.accessToken)
      }
      let response: HttpResponse
      EngineLog.info("sync", "attempt count=\(records.count)")
      do {
        response = try send(cfg, headers, body)
      } catch is CancellationError {
        throw CancellationError()
      } catch {
        diag?.log("event=syncTransportError")
        EngineLog.warning("sync", "result status=0 count=\(records.count) ok=false error=transport")
        return Attempt(success: false, status: 0, response: nil)
      }
      let ok = Self.successStatuses.contains(response.status)
      EngineLog.info("sync", "result status=\(response.status) count=\(records.count) ok=\(ok)")
      if ok {
        _ = try store.destroyClaim(claimId: claim.claimId)
        uploaded.append(contentsOf: records.map { $0.recordJson })
        return Attempt(success: true, status: response.status, response: response)
      }
      let failed = Attempt(success: false, status: response.status, response: response)
      guard response.status == 401, let auth, let state, !refreshAttempted, state.canRefresh else { return failed }
      refreshAttempted = true
      emit(failed, &heldRpc)
      if !(try auth.refreshAfter(rejectedToken: state.accessToken, timeoutMs: timeoutMs)) {
        return Attempt(success: false, status: response.status, response: response, emitted: true)
      }
      records = try store.reloadClaim(claimId: claim.claimId).records
      // Every row was deleted while the token was refreshed: nothing is left to send.
      if records.isEmpty { return Attempt(success: true, status: response.status, response: response, emitted: true) }
      guard let rebuilt = bodyFor(records, cfg) else { return Attempt(success: false, status: 0, response: nil) }
      body = rebuilt
    }
  }

  /// The request body for `records`, or nil (after a diagnostics line) when it cannot be built.
  private func bodyFor(_ records: [ClaimedLocation], _ cfg: HttpSyncConfig) -> String? {
    let built = UploadBody.build(
      payloads: records.map { $0.payloadJson }, batch: cfg.batchSync, rootProperty: cfg.rootProperty,
      params: cfg.params)
    if built.body == nil { diag?.log("event=syncBodyError code=\(built.errorCode ?? "none")") }
    return built.body
  }

  private func timeoutOf(_ cfg: HttpSyncConfig) -> Int { cfg.timeoutMs <= 0 ? Self.defaultTimeoutMs : cfg.timeoutMs }

  /// Sends the request and follows 307 and 308 as `RedirectPolicy` allows. Returns the last response.
  private func send(_ cfg: HttpSyncConfig, _ headers: [String: String], _ body: String) throws -> HttpResponse {
    let method = isBlank(cfg.method) ? "POST" : cfg.method
    let timeoutMs = timeoutOf(cfg)
    var url = cfg.url
    var hops = 0
    while true {
      let response = try transport.send(method: method, url: url, headers: headers, body: body, timeoutMs: timeoutMs)
      guard (300...399).contains(response.status) else { return response }
      switch RedirectPolicy.next(currentUrl: url, status: response.status, location: response.locationHeader, hops: hops)
      {
      case .follow(let next):
        url = next
        hops += 1
      case .fail:
        return response
      }
    }
  }

  private func isBlank(_ s: String) -> Bool { s.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

  /// The longest prefix of `text` whose UTF-8 form fits in 64 KiB, never cutting a character.
  private static func capText(_ text: String) -> String {
    var bytes = 0
    var out = String.UnicodeScalarView()
    for scalar in text.unicodeScalars {
      let v = scalar.value
      let size = v < 0x80 ? 1 : v < 0x800 ? 2 : v < 0x10000 ? 3 : 4
      if bytes + size > maxTextBytes { return String(out) }
      bytes += size
      out.append(scalar)
    }
    return text
  }
}
