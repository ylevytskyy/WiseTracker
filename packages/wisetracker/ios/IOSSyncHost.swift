import Foundation
import UIKit

/// One sync worker per process on iOS (slice 8.2b): the coordinator, the URLSession transport, the path monitor, the
/// background task scope and every trigger that is not a store insert.
public final class IOSSyncHost: @unchecked Sendable {
  public let transport: URLSessionTransport
  private let coordinator: SyncCoordinator
  private let executor: BackgroundSerialExecutor
  private let monitor: PathMonitorNetworkState
  private var tokens: [NSObjectProtocol] = []

  public init(
    store: UploadStorePort, sessionId: String, config: @escaping () -> HttpSyncConfig, events: HttpEventSink,
    diag: DiagSink?, authConfig: AuthConfigPort? = nil, authEvents: AuthorizationEventSink? = nil,
    rpc: RpcSink = NoopRpcSink()
  ) {
    let transport = URLSessionTransport(diag: diag)
    let scope = BackgroundDrainScope(
      begin: IOSSyncHost.beginBackgroundTask, end: IOSSyncHost.endBackgroundTask,
      cancelRequests: { transport.cancelInFlight() }, clearCancel: { transport.clearCancel() })
    let executor = BackgroundSerialExecutor(scope: scope)
    let monitor = PathMonitorNetworkState()
    self.transport = transport
    self.executor = executor
    self.monitor = monitor
    // Refresh uses the same transport as the uploads: it never follows a redirect, and `cancelInFlight` (background
    // expiry) cancels a refresh together with the drain.
    var auth: AuthorizationService?
    if let authConfig, let authEvents {
      auth = AuthorizationService(
        config: authConfig, transport: transport, clockMs: { Int64(Date().timeIntervalSince1970 * 1000.0) },
        events: authEvents, diag: diag)
    }
    self.coordinator = SyncCoordinator(
      store: store, transport: transport, network: monitor, events: events, rpc: rpc,
      clock: { Int64(Date().timeIntervalSince1970 * 1000.0) }, executor: executor, config: config,
      sessionId: sessionId, diag: diag, auth: auth)
    monitor.onRestored = { [weak self] in self?.request(.connectivityRestored) }
    monitor.start()
    observeApp()
  }

  public func request(_ trigger: SyncTrigger) { coordinator.requestAutoSync(trigger) }

  public func sync(completion: @escaping (SyncResult) -> Void) { coordinator.sync(completion: completion) }

  /// Requests one automatic check and returns after it (and anything queued before it) ran. Cancelling the task
  /// cancels the request in flight.
  public func requestAndWait(_ trigger: SyncTrigger) async {
    await withTaskCancellationHandler {
      await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
        coordinator.requestAutoSync(trigger)
        executor.execute { continuation.resume() }
      }
    } onCancel: {
      transport.cancelInFlight()
    }
  }

  private func observeApp() {
    let center = NotificationCenter.default
    tokens.append(
      center.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: nil) {
        [weak self] _ in self?.request(.appResume)
      })
    tokens.append(
      center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: nil) {
        [weak self] _ in self?.request(.appPause)
      })
  }

  private static func beginBackgroundTask(name: String, onExpire: @escaping () -> Void) -> Int? {
    var id = UIBackgroundTaskIdentifier.invalid
    let begin = { id = UIApplication.shared.beginBackgroundTask(withName: name) { onExpire() } }
    if Thread.isMainThread { begin() } else { DispatchQueue.main.sync(execute: begin) }
    return id == .invalid ? nil : id.rawValue
  }

  private static func endBackgroundTask(_ id: Int) {
    let end = { UIApplication.shared.endBackgroundTask(UIBackgroundTaskIdentifier(rawValue: id)) }
    if Thread.isMainThread { end() } else { DispatchQueue.main.async(execute: end) }
  }
}

/// The stores that outlive the JS runtime and the process-wide sync host.
enum NativeStores {
  static let directory: URL? = try? LocationStore.defaultDirectory()
  static let trackingDb: TrackingDatabase? = directory.flatMap { try? TrackingDatabase(directory: $0) }
  /// The store directory, looked up again on every call: `directory` stays nil for the process when it could not be
  /// created before the first unlock, and the logger must not.
  private static func logDirectory() -> URL? { directory ?? (try? LocationStore.defaultDirectory()) }
  /// logs.db and the engine logger that writes to it, installed once at process start. The level comes from the last
  /// applied config (a small file next to logs.db), so lines that arrive before the config is restored are kept. A
  /// logs.db that cannot be opened (before the first unlock) is retried on later writes.
  static let engineLogger: EngineLogger = {
    let store = LazyLogStore { logDirectory().flatMap { try? LogsDatabase(directory: $0) } }
    let logger = EngineLogger(queue: BoundedLogQueue(store: store), levelStore: LogLevelStore(directory: logDirectory))
    EngineLog.install(logger)
    return logger
  }()
  /// The one geofence service of the process: the bridge methods and the RPC dispatcher both use it. `changed` reads
  /// `GeofenceRuntime.host` lazily (set by `RuntimeHost.startLifecycleObservers`), so there is no init cycle; a write
  /// before the host exists only changes the stored rows, and `ready()` / `restore()` force the first evaluation.
  static let geofenceService: GeofenceService? = trackingDb.map {
    GeofenceService(store: $0, log: DiagGeofenceLog(), changed: { GeofenceRuntime.host?.handle($0) })
  }
}

enum SyncRuntime {
  /// One random session id per process (decision 10).
  static let sessionId = UUID().uuidString

  /// Nil when the tracking database could not be opened.
  static let host: IOSSyncHost? = {
    guard let db = NativeStores.trackingDb, let geofences = NativeStores.geofenceService else { return nil }
    let store = TrackingUploadStore(
      db: db, sessionId: sessionId, config: { readConfig() }, diag: Diag.sink)
    return IOSSyncHost(
      store: store, sessionId: sessionId, config: { HttpConfigReader.read(readConfig()) },
      events: ClosureHttpEventSink { payload in
        DispatchQueue.main.async {
          MainActor.assumeIsolated { RuntimeHost.shared.emitEvent(name: "http", payload: payload) }
        }
      }, diag: Diag.sink, authConfig: RuntimeAuthConfigPort(runtime: { runtime() }),
      authEvents: RuntimeAuthorizationEventSink(runtime: { runtime() }),
      // RPC commands run on the service's own worker, never on the sync executor (slice 9.1 decision 5).
      rpc: RpcService(
        dispatcher: RuntimeRpcDispatcher(
          runtime: { RuntimeHost.shared }, destroyLocations: { try db.destroyLocations() }, geofences: geofences),
        diag: Diag.sink))
  }()

  /// The runtime lives on the main actor; the host may be created on any thread.
  private static func runtime() -> TrackingRuntimeCore {
    if Thread.isMainThread { return MainActor.assumeIsolated { RuntimeHost.shared } }
    return DispatchQueue.main.sync { MainActor.assumeIsolated { RuntimeHost.shared } }
  }

  static func request(_ trigger: SyncTrigger) { host?.request(trigger) }

  /// The runtime config lives on the main thread; the sync worker reads it through a short hop.
  static func readConfig() -> NormalizedConfig {
    if Thread.isMainThread { return MainActor.assumeIsolated { RuntimeHost.shared.currentConfig } }
    return DispatchQueue.main.sync { MainActor.assumeIsolated { RuntimeHost.shared.currentConfig } }
  }
}
