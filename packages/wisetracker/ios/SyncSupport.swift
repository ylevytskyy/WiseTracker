import Foundation
import Network

/// What a sync log line may carry (slice 8.2, decision 13): status codes, counts, claim ids and the URL host.
/// Never the query string, userinfo, path, header values, params, bodies or coordinates.
public enum SyncLog {
  public static func host(of url: String) -> String {
    guard let host = URLComponents(string: url)?.host, !host.isEmpty else { return "invalid" }
    return host.lowercased()
  }
}

/// Maps the system path to the network rule's inputs (decision 4).
public enum NetworkMapping {
  public static func map(satisfied: Bool, wifi: Bool) -> NetworkState {
    NetworkState(connected: satisfied, onWifi: satisfied && wifi)
  }
}

/// Says when connectivity came back. The first state seen counts as a restore when it is connected, because a trigger
/// that ran before the first path update saw no connection.
public struct RestoreDetector {
  private var last: Bool?
  private var lastWifi = false

  public init() {}

  /// True when connectivity came back or Wi-Fi became available (cellular to Wi-Fi), so a queue held back by
  /// `disableAutoSyncOnCellular` gets its drain.
  public mutating func update(_ state: NetworkState) -> Bool {
    defer {
      last = state.connected
      lastWifi = state.connected && state.onWifi
    }
    guard state.connected else { return false }
    return last != true || (state.onWifi && !lastWifi)
  }
}

/// `NWPathMonitor` as the network state port. `onRestored` fires on the monitor queue.
public final class PathMonitorNetworkState: NetworkStatePort, @unchecked Sendable {
  private let monitor = NWPathMonitor()
  private let queue = DispatchQueue(label: "test.invalid.wisetracker.network")
  private let lock = NSLock()
  private var current = NetworkState(connected: false, onWifi: false)
  private var detector = RestoreDetector()
  public var onRestored: (() -> Void)?

  public init() {}

  public func start() {
    monitor.pathUpdateHandler = { [weak self] path in
      guard let self else { return }
      let next = NetworkMapping.map(satisfied: path.status == .satisfied, wifi: path.usesInterfaceType(.wifi))
      self.lock.lock()
      self.current = next
      let restored = self.detector.update(next)
      let callback = self.onRestored
      self.lock.unlock()
      if restored { callback?() }
    }
    monitor.start(queue: queue)
  }

  public func state() -> NetworkState {
    lock.lock()
    defer { lock.unlock() }
    return current
  }
}

/// Reads the http settings of one sync check from the normalized config.
public enum HttpConfigReader {
  public static func read(_ config: NormalizedConfig) -> HttpSyncConfig {
    func string(_ key: String) -> String? {
      if case .string(let v) = config.value(at: key) { return v }
      return nil
    }
    func int(_ key: String) -> Int? {
      switch config.value(at: key) {
      case .int(let v): return v
      case .double(let v) where v.isFinite: return Int(v)
      default: return nil
      }
    }
    func bool(_ key: String) -> Bool? {
      if case .bool(let v) = config.value(at: key) { return v }
      return nil
    }
    func object(_ key: String) -> [String: RuntimePayload] {
      if case .object(let v) = config.value(at: key) { return v }
      return [:]
    }
    return HttpSyncConfig(
      url: string("http.url") ?? "", method: string("http.method") ?? "POST", autoSync: bool("http.autoSync") ?? true,
      autoSyncThreshold: int("http.autoSyncThreshold") ?? 0, batchSync: bool("http.batchSync") ?? false,
      maxBatchSize: int("http.maxBatchSize") ?? -1, timeoutMs: int("http.timeout") ?? 60000,
      headers: object("http.headers"), params: object("http.params"),
      rootProperty: string("http.httpRootProperty") ?? "location",
      disableAutoSyncOnCellular: bool("http.disableAutoSyncOnCellular") ?? false,
      order: config.locationsOrderDirection)
  }
}

/// The `http` event payload for JS: { success, status, responseText } (src/types.ts).
public enum HttpEventPayload {
  public static func make(_ event: HttpEvent) -> RuntimePayload {
    .object([
      "success": .bool(event.success), "status": .int(event.status), "responseText": .string(event.responseText),
    ])
  }
}

/// Emits `http` events through a closure (the host sends them to JS on the main thread).
public final class ClosureHttpEventSink: HttpEventSink {
  private let emit: (RuntimePayload) -> Void

  public init(emit: @escaping (RuntimePayload) -> Void) { self.emit = emit }

  public func http(_ event: HttpEvent) { emit(HttpEventPayload.make(event)) }
}

/// Drops every response body; the app wires `RpcService` instead (slice 9.1b).
public final class NoopRpcSink: RpcSink {
  public init() {}

  public func responseBody(status: Int, body: String) {}
}

/// The result of a manual sync as the bridge needs it.
public enum SyncBridge {
  /// The uploaded rows' record_json as parsed JSON, in upload order. A row that does not parse becomes null.
  public static func parse(records: [String]) -> [Any] {
    records.map { text in
      (try? JSONSerialization.jsonObject(with: Data(text.utf8), options: [.fragmentsAllowed])) ?? NSNull()
    }
  }
}

/// Runs a sync task under an OS background task (decision 12). The starter and the cancel hooks are injected.
public struct BackgroundDrainScope {
  public typealias Begin = (_ name: String, _ onExpire: @escaping () -> Void) -> Int?

  let begin: Begin
  let end: (Int) -> Void
  let cancelRequests: () -> Void
  let clearCancel: () -> Void
  let expiryGraceSeconds: Double

  public init(
    begin: @escaping Begin, end: @escaping (Int) -> Void, cancelRequests: @escaping () -> Void,
    clearCancel: @escaping () -> Void, expiryGraceSeconds: Double = 0.5
  ) {
    self.begin = begin
    self.end = end
    self.cancelRequests = cancelRequests
    self.clearCancel = clearCancel
    self.expiryGraceSeconds = expiryGraceSeconds
  }

  /// Expiry cancels the request, gives the task a moment to unlock its claim, then ends the OS task. Ending is once only.
  public func run(_ work: () -> Void) {
    clearCancel()
    let state = ScopeState()
    let id = begin("wisetracker.sync") {
      cancelRequests()
      _ = state.finished.wait(timeout: .now() + expiryGraceSeconds)
      state.endOnce(end)
    }
    state.setId(id)
    defer {
      state.finished.signal()
      state.endOnce(end)
    }
    work()
  }

  private final class ScopeState: @unchecked Sendable {
    let finished = DispatchSemaphore(value: 0)
    private let lock = NSLock()
    private var id: Int?
    private var ended = false

    func setId(_ value: Int?) {
      lock.lock()
      id = value
      lock.unlock()
    }

    func endOnce(_ end: (Int) -> Void) {
      lock.lock()
      let toEnd = ended ? nil : id
      ended = true
      lock.unlock()
      if let toEnd { end(toEnd) }
    }
  }
}

/// One task at a time, in order, each under a background task scope.
public final class BackgroundSerialExecutor: SyncExecutor {
  private let queue = DispatchQueue(label: "test.invalid.wisetracker.sync")
  private let scope: BackgroundDrainScope

  public init(scope: BackgroundDrainScope) { self.scope = scope }

  public func execute(_ task: @escaping () -> Void) {
    queue.async { [scope] in scope.run(task) }
  }
}

/// `UploadStorePort` over the encrypted tracking database. Stale claims of dead sessions are recovered once, when the
/// adapter is created, before any drain (decision 10).
public final class TrackingUploadStore: UploadStorePort {
  private let db: TrackingDatabase
  private let sessionId: String
  private let config: () -> NormalizedConfig
  private let wallClockMs: () -> Int64
  /// The order each open claim was taken in, so a reload returns its rows the same way.
  private let ordersLock = NSLock()
  private var claimOrders: [String: SortOrder] = [:]

  /// Claims whose order is still remembered (tests check nothing is kept once a claim is closed or empty).
  var rememberedClaimCount: Int {
    ordersLock.lock()
    defer { ordersLock.unlock() }
    return claimOrders.count
  }

  public init(
    db: TrackingDatabase, sessionId: String, config: @escaping () -> NormalizedConfig,
    wallClockMs: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000.0) }, diag: DiagSink? = nil
  ) {
    self.db = db
    self.sessionId = sessionId
    self.config = config
    self.wallClockMs = wallClockMs
    do {
      let recovered = try db.recoverStaleClaims(currentSessionId: sessionId)
      diag?.log("event=syncRecover count=\(recovered)")
    } catch {
      diag?.log("event=syncRecoverFailed")
    }
  }

  public func claim(limit: Int?, order: SortOrder, sessionId: String, nowMs: Int64) throws -> UploadClaim {
    let claim = try db.claim(limit: limit, order: order, sessionId: sessionId, nowMs: nowMs)
    // An empty claim is never unlocked or destroyed, so only a claim that holds rows is remembered.
    if claim.records.isEmpty { return claim }
    ordersLock.lock()
    claimOrders[claim.claimId] = order
    ordersLock.unlock()
    return claim
  }

  public func reloadClaim(claimId: String) throws -> UploadClaim {
    ordersLock.lock()
    let order = claimOrders[claimId] ?? .asc
    ordersLock.unlock()
    return try db.reloadClaim(claimId: claimId, order: order, sessionId: sessionId)
  }

  public func destroyClaim(claimId: String) throws -> Int {
    forgetOrder(claimId)
    return try db.destroyClaim(claimId: claimId)
  }

  public func unlockClaim(claimId: String) throws -> Int {
    forgetOrder(claimId)
    return try db.unlockClaim(claimId: claimId)
  }

  private func forgetOrder(_ claimId: String) {
    ordersLock.lock()
    claimOrders[claimId] = nil
    ordersLock.unlock()
  }

  public func uploadableCount() throws -> Int { try db.getUploadableCount() }

  public func prune() throws {
    let cfg = config()
    try db.prune(
      nowMs: wallClockMs(), maxDaysToPersist: cfg.maxDaysToPersist, maxRecordsToPersist: cfg.maxRecordsToPersist)
  }
}

/// Wraps the tracking database and tells `onInserted` after every stored row: "motionchange" rows are MOTION_CHANGE
/// triggers, every other row is NEW_RECORD (decision 3).
public final class NotifyingLocationStore: TrackingLocationStorePort {
  private let inner: TrackingLocationStorePort
  private let onTrigger: (SyncTrigger) -> Void

  public init(inner: TrackingLocationStorePort, onTrigger: @escaping (SyncTrigger) -> Void) {
    self.inner = inner
    self.onTrigger = onTrigger
  }

  public func insertLocation(_ input: LocationRecordInput, enabled: Bool, config: NormalizedConfig, nowMs: Int64) throws
    -> InsertLocationResult
  {
    notify(try inner.insertLocation(input, enabled: enabled, config: config, nowMs: nowMs), input)
  }

  public func insertLocationWithOdometerState(
    _ input: LocationRecordInput, odometerStateJson: String?, enabled: Bool, config: NormalizedConfig, nowMs: Int64
  ) throws -> InsertLocationResult {
    notify(
      try inner.insertLocationWithOdometerState(
        input, odometerStateJson: odometerStateJson, enabled: enabled, config: config, nowMs: nowMs), input)
  }

  public func saveOdometerState(stateJson: String, updatedAtMs: Int64) throws {
    try inner.saveOdometerState(stateJson: stateJson, updatedAtMs: updatedAtMs)
  }

  public func loadOdometerState() throws -> OdometerSnapshot? { try inner.loadOdometerState() }

  private func notify(_ result: InsertLocationResult, _ input: LocationRecordInput) -> InsertLocationResult {
    if case .inserted = result { onTrigger(input.event == "motionchange" ? .motionChange : .newRecord) }
    return result
  }
}
