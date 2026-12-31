import Foundation

/// iOS side of slice 10.1c: Core Location client for the geofence port, the coordinator's state, the
/// `geofenceschange` event sink and the launch cleanup of orphan regions. One instance per process, created by
/// `RuntimeHost.startLifecycleObservers`. Nothing here blocks the main thread: `monitoredRegions` is read off main,
/// and the coordinator's own worker makes every call.
final class IOSGeofenceHost: RegionMonitorClient, GeofenceStateProvider, GeofenceEvents, GeofenceTransitionEvents,
  InitialStatePort, @unchecked Sendable
{
  /// A start that neither succeeded nor failed within this time is `timedOut` (design section 3).
  static let startTimeoutNanoseconds: UInt64 = 5_000_000_000

  private let runtime: TrackingRuntimeCore
  private let provider: IOSLocationProvider
  private let registry: GeofenceRegistry
  private let log: GeofenceLog
  private let launchLock = NSLock()
  private var lastLaunchLine = ""

  init(runtime: TrackingRuntimeCore, provider: IOSLocationProvider, registry: GeofenceRegistry, log: GeofenceLog) {
    self.runtime = runtime
    self.provider = provider
    self.registry = registry
    self.log = log
  }

  /// Builds the coordinator over the database and hooks the runtime to it. Called on the main actor, once.
  @MainActor
  static func install(runtime: TrackingRuntimeCore, provider: IOSLocationProvider, db: TrackingDatabase) {
    guard runtime.geofenceHooks == nil else { return }
    let log = DiagGeofenceLog()
    provider.geofenceLog = log
    let host = IOSGeofenceHost(runtime: runtime, provider: provider, registry: db, log: log)
    // Region callbacks carry no trigger fix: a transition takes one fresh fix, else `manager.location` if at most 2 min old.
    let hub = provider.hub ?? RuntimeHost.locationHub
    let timer = DefaultLocationTimerScheduler()
    let freshFix = HubFreshFixPort(
      hub: hub, timer: timer, allowsBackground: { [weak provider] in provider?.hasBackgroundLocationMode ?? false },
      fallback: { [weak provider] in
        guard let location = provider?.monitoringManager.location else { return nil }
        return TFix(
          lat: location.coordinate.latitude, lon: location.coordinate.longitude, accuracy: location.horizontalAccuracy,
          timeMs: Int64(location.timestamp.timeIntervalSince1970 * 1000.0))
      }, log: log)
    let keepAlive = IOSDwellKeepAlive(hub: hub, timer: timer, provider: provider, config: { runtime.currentConfig }, log: log)
    let transitions = GeofenceTransitionService(
      store: db, events: host, freshFix: freshFix,
      contextProvider: { await MainActor.run { runtime.geofenceRecordContext() } }, dwellMode: .TIMER,
      enabled: { await host.enabled }, nowMs: { Int64(Date().timeIntervalSince1970 * 1000.0) },
      onRecordInserted: { SyncRuntime.request(.newRecord) }, log: log, initialCheck: .REQUEST_STATE, initialState: host,
      initialTriggerEntry: { await host.settings().initialTriggerEntry }, keepAlive: keepAlive,
      // The service filters out live registrations and logs the counts.
      removeStale: { requestIds in
        Task { @MainActor in provider.stopMonitoringRegions(identifiers: requestIds) {} }
      }, registry: db)
    let coordinator = GeofenceCoordinator(
      state: host, store: db, registry: db,
      reconciler: GeofenceReconciler(
        registry: db, native: ClientBackedGeofencePort(client: host, log: log), events: host, log: log),
      log: log, transitions: transitions, proximity: IOSProximityTriggerPort(provider: provider, log: log),
      nowWallMs: { Int64(Date().timeIntervalSince1970 * 1000.0) }, nowMonotonicMs: { MonotonicClock().nowMs() })
    keepAlive.onDue = { coordinator.checkTransitions() }
    keepAlive.onFix = { coordinator.onFix($0) }
    provider.onGeofenceTransition = { requestId, action, receivedAtMs in
      log.line("geofence transition: request=\(requestId) action=\(action.rawValue) fix=no")
      coordinator.onTransition(
        GeofenceNativeTransition(requestIds: [requestId], action: action, fix: nil, receivedAtMs: receivedAtMs))
    }
    provider.onGeofenceState = { requestId, state in coordinator.onInitialState(requestId: requestId, state: state) }
    let geofenceRuntime = GeofenceRuntime(coordinator: coordinator, resetStates: { try db.resetStates() })
    GeofenceRuntime.host = geofenceRuntime
    runtime.geofenceHooks = geofenceRuntime
  }

  // MARK: RegionMonitorClient

  func start(requestId: String, latitude: Double, longitude: Double, radius: Double) async -> RegionStartResult {
    await withCheckedContinuation { (continuation: CheckedContinuation<RegionStartResult, Never>) in
      let once = StartOnce(continuation)
      once.timer = Task {
        try? await Task.sleep(nanoseconds: Self.startTimeoutNanoseconds)
        once.resume(.timedOut)
      }
      Task { @MainActor in
        self.provider.startMonitoringGeofence(
          identifier: requestId, latitude: latitude, longitude: longitude, radius: radius
        ) { ok in once.resume(ok ? .started : .failed) }
      }
    }
  }

  func isMonitored(_ requestId: String) async -> Bool {
    await regionIdentifiers().contains(requestId)
  }

  func stop(_ requestIds: [String]) async {
    await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
      Task { @MainActor in
        self.provider.stopMonitoringRegions(identifiers: requestIds) { continuation.resume() }
      }
    }
  }

  // MARK: InitialStatePort

  /// Asks Core Location for the state of each region; the answers arrive through `provider.onGeofenceState`.
  func request(_ requestIds: [String]) {
    Task { @MainActor in
      for id in requestIds { self.provider.requestGeofenceState(id) }
    }
  }

  // MARK: GeofenceStateProvider

  var enabled: Bool { get async { await settings().enabled } }
  var trackingMode: GeofenceTrackingMode { get async { await settings().trackingMode } }
  var proximityRadius: Double { get async { await settings().proximityRadius } }

  /// First call of every evaluation: read the regions off main, stop orphan geofence regions (no registry row) and
  /// count the regions other code owns. A registry that cannot be read skips the cleanup, never stops anything.
  func capacity() async -> Int {
    let identifiers = await regionIdentifiers()
    var registered: Set<String>?
    if let rows = try? await registry.load() { registered = Set(rows.map { $0.requestId }) }
    let plan = GeofenceLaunchCleanup.plan(regionIdentifiers: identifiers, registeredRequestIds: registered ?? [])
    var orphans = plan.orphans
    if registered == nil { orphans = [] }
    if !orphans.isEmpty { await stop(orphans) }
    logLaunch(plan, stopped: orphans.count)
    return GeofenceSlots.ios(foreignRegionCount: plan.foreign)
  }

  func epoch() async -> String { "ios" }

  func maxRegisterableRadius() async -> Double? {
    await MainActor.run { self.provider.maxRegionMonitoringDistance }
  }

  // MARK: GeofenceEvents

  func geofencesChange(on: [StoredGeofence], off: [String]) async {
    await MainActor.run {
      self.runtime.emitEvent(name: GeofenceChangeEvent.name, payload: GeofenceChangeEvent.payload(on: on, off: off))
    }
  }

  // MARK: GeofenceTransitionEvents

  func geofence(_ payload: RuntimePayload) async {
    await MainActor.run { self.runtime.emitEvent(name: "geofence", payload: payload) }
  }

  func locationFilter(_ payload: RuntimePayload) async {
    await MainActor.run { self.runtime.emitEvent(name: "locationfilter", payload: payload) }
  }

  // MARK: helpers

  func settings() async -> GeofenceSettings {
    await MainActor.run { self.runtime.geofenceSettings() }
  }

  private func regionIdentifiers() async -> [String] {
    await withCheckedContinuation { (continuation: CheckedContinuation<[String], Never>) in
      Task { @MainActor in
        self.provider.fetchMonitoredRegionsOffMainThread { continuation.resume(returning: $0.map { $0.identifier }) }
      }
    }
  }

  /// One line on a process's first evaluation and whenever the counts change, never per evaluation.
  private func logLaunch(_ plan: GeofenceLaunchCleanup.Plan, stopped: Int) {
    let line =
      "geofence launch: owned=\(plan.owned) stationary=\(plan.stationary) foreign=\(plan.foreign) orphans=\(stopped)"
    let changed = launchLock.withLock { () -> Bool in
      if line == lastLaunchLine { return false }
      lastLaunchLine = line
      return true
    }
    if changed { log.line(line) }
  }
}

/// iOS proximity trigger: there is no proximity region; arming turns the geofence owner of significant location
/// changes on, disarming turns it off (slice 10.2d design section 5). Calls run on the main thread in order.
final class IOSProximityTriggerPort: ProximityTriggerPort, @unchecked Sendable {
  private let provider: IOSLocationProvider
  private let log: GeofenceLog

  init(provider: IOSLocationProvider, log: GeofenceLog) {
    self.provider = provider
    self.log = log
  }

  /// iOS needs no centre and has no exit to fire: significant changes wake the app wherever it is.
  func arm(centreLat: Double?, centreLon: Double?, radiusM: Double, exitIfOutside: Bool) { set(true) }

  func disarm() { set(false) }

  private func set(_ on: Bool) {
    DispatchQueue.main.async {
      MainActor.assumeIsolated {
        self.provider.setGeofenceSignificantChanges(on)
        self.log.line("geofence slc: \(on ? "on" : "off")")
      }
    }
  }
}

/// Resumes a continuation once, from whichever of the delegate callback or the timeout comes first.
private final class StartOnce: @unchecked Sendable {
  private let lock = NSLock()
  private var continuation: CheckedContinuation<RegionStartResult, Never>?
  var timer: Task<Void, Never>?

  init(_ continuation: CheckedContinuation<RegionStartResult, Never>) { self.continuation = continuation }

  func resume(_ result: RegionStartResult) {
    let c = lock.withLock { () -> CheckedContinuation<RegionStartResult, Never>? in
      defer { continuation = nil }
      return continuation
    }
    guard let c else { return }
    timer?.cancel()
    c.resume(returning: result)
  }
}
