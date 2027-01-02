import Foundation

/// Sendable JSON-like value used across the Swift runtime shell and event gate.
public enum RuntimePayload: Sendable, Equatable {
  case null
  case bool(Bool)
  case int(Int)
  case double(Double)
  case string(String)
  case array([RuntimePayload])
  case object([String: RuntimePayload])

  public func toAny() -> Any {
    switch self {
    case .null: return NSNull()
    case .bool(let v): return v
    case .int(let v): return v
    case .double(let v): return v
    case .string(let v): return v
    case .array(let arr): return arr.map { $0.toAny() }
    case .object(let dict): return dict.mapValues { $0.toAny() }
    }
  }

  public static func fromAny(_ value: Any?) -> RuntimePayload {
    guard let value = value else { return .null }
    if value is NSNull { return .null }
    // Check NSNumber BEFORE `as? Bool` because Foundation bridges NSNumber(0/1) to Bool.
    if let n = value as? NSNumber {
      if CFGetTypeID(n) == CFBooleanGetTypeID() {
        return .bool(n.boolValue)
      }
      let d = n.doubleValue
      if d.isFinite, floor(d) == d, d >= Double(Int.min), d < Double(Int.max) {
        return .int(Int(d))
      }
      return .double(d)
    }
    if let b = value as? Bool { return .bool(b) }
    if let i = value as? Int { return .int(i) }
    if let d = value as? Double { return .double(d) }
    if let s = value as? String { return .string(s) }
    if let arr = value as? [Any] { return .array(arr.map { fromAny($0) }) }
    if let dict = value as? [String: Any] {
      var out: [String: RuntimePayload] = [:]
      for (k, v) in dict {
        out[k] = fromAny(v)
      }
      return .object(out)
    }
    return .string(String(describing: value))
  }

  public static func fromDictionary(_ dict: [String: Any]) -> [String: RuntimePayload] {
    var out: [String: RuntimePayload] = [:]
    for (k, v) in dict {
      out[k] = fromAny(v)
    }
    return out
  }
}

/// Snapshot of the native-authoritative runtime state returned by `ready`, `start`, `stop`, etc.
public struct RuntimeState: Sendable, Equatable {
  public var enabled: Bool
  public var isMoving: Bool
  public var trackingMode: String
  public var ready: Bool
  public var isFirstBoot: Bool
  public var odometer: Double
  public var normalizedConfig: NormalizedConfig
  public var config: [String: RuntimePayload]

  public init(
    enabled: Bool = false,
    isMoving: Bool = false,
    trackingMode: String = "location",
    ready: Bool = false,
    isFirstBoot: Bool = true,
    odometer: Double = 0.0,
    normalizedConfig: NormalizedConfig = ConfigNormalizer.defaults(platform: .ios),
    config: [String: RuntimePayload]? = nil
  ) {
    self.enabled = enabled
    self.isMoving = isMoving
    self.trackingMode = trackingMode
    self.ready = ready
    self.isFirstBoot = isFirstBoot
    self.odometer = odometer
    self.normalizedConfig = normalizedConfig
    self.config = config ?? Self.buildConfigDictionary(from: normalizedConfig)
  }

  public static func buildConfigDictionary(from normalized: NormalizedConfig) -> [String: RuntimePayload] {
    var out = normalized.toNestedPayload()
    // Preserve top-level flat v4 mirrors for backward compatibility alongside v5 compound groups.
    for (path, value) in normalized.values {
      if let leaf = path.split(separator: ".").last.map(String.init), out[leaf] == nil {
        out[leaf] = value
      }
    }
    return out
  }

  public func toDictionary() -> [String: Any] {
    var dict: [String: Any] = config.mapValues { $0.toAny() }
    dict["enabled"] = enabled
    dict["isMoving"] = isMoving
    dict["trackingMode"] = trackingMode
    dict["ready"] = ready
    dict["isFirstBoot"] = isFirstBoot
    dict["odometer"] = odometer
    return dict
  }
}

/// Native-authoritative runtime controller:
/// - Serializes all state transitions through `TrackingCommandQueue`
/// - Gates and buffers pre-`ready` events via `EventManager` (100/type cap)
/// - Commits normalized config atomically with diffed change notifications and encrypted storage
/// - Isolates bridge-owned watches so JS reload cleans watches without stopping native tracking
@MainActor
public final class TrackingRuntimeCore {
  public static let shared = TrackingRuntimeCore()

  public let platform: ConfigPlatform
  public let queue: TrackingCommandQueue
  public let events: EventManager<RuntimePayload>
  private let configStore: ConfigStorePort?
  private let locationHub: LocationHub?
  private let locationStore: TrackingLocationStorePort?
  private let clock: ProtectedClock
  private let timerScheduler: LocationTimerScheduler
  private let bootIdProvider: @Sendable () -> String
  private let onConfigChanged: (@Sendable (ConfigCommitResult) -> Void)?
  private let diag: DiagSink?
  private var shell: TrackingRuntimeShell<RuntimeState>!

  @MainActor
  private final class ActiveWatch {
    let watchId: String
    let bridgeId: String
    let options: WatchPositionOptionsParsed
    var leaseId: String?
    var timeoutTimer: CancellableTimer?
    var cancelled = false

    init(watchId: String, bridgeId: String, options: WatchPositionOptionsParsed) {
      self.watchId = watchId
      self.bridgeId = bridgeId
      self.options = options
    }

    func stop(hub: LocationHub?) {
      cancelled = true
      timeoutTimer?.cancel()
      timeoutTimer = nil
      if let lid = leaseId {
        leaseId = nil
        hub?.release(lid)
      }
    }
  }

  private var state: RuntimeState
  private var hasRestored = false
  public private(set) var lastConfigLoadUnreadable = false
  /// Whether `state` holds the saved runtime flags or newer ones. Until then its "disabled" is only a default, and an
  /// event must not save it over the real flags.
  public private(set) var ownsRuntimeFlags = false
  public var onMotionEffects: (@MainActor ([MotionEffect], MotionState, NormalizedConfig) -> Void)?
  public var onElasticityChanged: (@MainActor (Double) -> Void)?
  public var onConfigCommitted: (@MainActor (ConfigCommitResult, NormalizedConfig) -> Void)?
  public var geofenceHooks: GeofenceRuntimeHooks?
  private var odometerState = OdometerState()
  private let locationFilter = LocationFilter()
  private var elasticityTracker: ElasticityTracker
  private var motionState = MotionState()
  private var motionEnvironment = MotionEnvironment()
  private var configuredStartMoving = false
  private var emittedSyntheticTransitionId: Int64? = nil
  private var watchesByBridge: [String: Set<String>] = [:]
  private var watchOwner: [String: String] = [:]
  private var activeWatches: [String: ActiveWatch] = [:]

  public init(
    platform: ConfigPlatform = .ios,
    queue: TrackingCommandQueue = TrackingCommandQueue(),
    events: EventManager<RuntimePayload> = EventManager<RuntimePayload>(),
    configStore: ConfigStorePort? = nil,
    locationHub: LocationHub? = nil,
    locationStore: TrackingLocationStorePort? = nil,
    clock: ProtectedClock = WallFallbackClock(),
    timerScheduler: LocationTimerScheduler? = nil,
    bootIdProvider: @escaping @Sendable () -> String = { "process-boot" },
    onConfigChanged: (@Sendable (ConfigCommitResult) -> Void)? = nil,
    diag: DiagSink? = nil
  ) {
    self.diag = diag
    self.platform = platform
    self.queue = queue
    self.events = events
    self.configStore = configStore
    self.locationHub = locationHub
    self.locationStore = locationStore
    self.clock = clock
    self.timerScheduler = timerScheduler ?? DefaultLocationTimerScheduler()
    self.bootIdProvider = bootIdProvider
    self.onConfigChanged = onConfigChanged
    let defaults = ConfigNormalizer.defaults(platform: platform)
    self.elasticityTracker = ElasticityTracker(settings: ElasticitySettings.from(config: defaults))
    self.state = RuntimeState(normalizedConfig: defaults)
    self.shell = TrackingRuntimeShell<RuntimeState>(queue: queue) { [weak self] _ in
      guard let self else { return RuntimeState() }
      return self.restoreFromStoreLocked()
    }
  }

  public var activeWatchIds: Set<String> {
    Set(watchOwner.keys)
  }

  /// Whether a restore would get the saved config and flags now. False before the first unlock after a boot.
  public var savedStateIsReadable: Bool {
    guard let configStore, case .loaded = configStore.loadConfig() else { return false }
    return configStore.loadRuntimeFlags() != nil
  }

  public func restore(_ reason: EntryReason) async throws -> RuntimeState {
    let restored = try await shell.restore(reason)
    geofenceHooks?.onForce()
    return restored
  }

  public func attachBridge(
    bridgeId: String,
    sink: @escaping (TrackingEvent<RuntimePayload>) -> Void
  ) {
    events.attach(bridgeId: bridgeId, ready: false, sink: sink)
  }

  /// Cleans up bridge-owned watches and detaches the event sink without stopping native tracking.
  public func detachBridge(bridgeId: String) {
    let wasActive = events.activeBridgeId == bridgeId
    events.detach(bridgeId: bridgeId)
    if wasActive && events.activeBridgeId == nil {
      state.ready = false
    }
    if let owned = watchesByBridge.removeValue(forKey: bridgeId) {
      for watchId in owned {
        if watchOwner[watchId] == bridgeId {
          watchOwner.removeValue(forKey: watchId)
          activeWatches.removeValue(forKey: watchId)?.stop(hub: locationHub)
        }
      }
    }
  }

  public func emitEvent(name: String, payload: RuntimePayload, watchId: String? = nil) {
    events.emit(TrackingEvent(name: name, payload: payload, watchId: watchId))
  }

  public func ready(
    bridgeId: String,
    config: [String: RuntimePayload] = [:]
  ) async throws -> RuntimeState {
    try await queue.enqueue { [self] in
      guard self.events.activeBridgeId == bridgeId else {
        return self.snapshotLocked()
      }
      if !self.hasRestored && self.configStore != nil {
        _ = self.restoreFromStoreLocked()
      }
      let resetFlag: Bool
      if case .bool(let flag) = config["reset"] {
        resetFlag = flag
      } else {
        resetFlag = true
      }

      if self.state.isFirstBoot {
        try self.commitConfigLocked(config, reset: true)
        self.state.isFirstBoot = false
      } else if resetFlag {
        try self.commitConfigLocked(config, reset: true)
      }
      self.state.ready = true
      self.events.markReady(bridgeId: bridgeId)
      self.geofenceHooks?.onForce()
      return self.snapshotLocked()
    }
  }

  public func setConfig(_ config: [String: RuntimePayload]) async throws -> RuntimeState {
    try await queue.enqueue { [self] in
      try self.commitConfigLocked(config, reset: false)
      return self.snapshotLocked()
    }
  }

  /// Slice 8.3 compare-and-swap for a refreshed token pair. Runs on the same serial queue as `setConfig`, so it is
  /// atomic against it: only when the stored `authorization.accessToken` and `authorization.refreshToken` still equal
  /// the expected full values are the new ones committed (saved encrypted, like any config change). A mismatch
  /// leaves the app's values alone and returns false. Never logs a token.
  public func compareAndSwapAuthorization(
    expectedAccess: String, expectedRefresh: String, access: String, refresh: String, expires: Int64
  ) async throws -> Bool {
    try await queue.enqueue { [self] in
      let stored = AuthState.from(config: self.state.normalizedConfig)
      guard stored.accessToken == expectedAccess, stored.refreshToken == expectedRefresh else { return false }
      try self.commitConfigLocked(
        [
          "authorization": .object([
            "accessToken": .string(access), "refreshToken": .string(refresh), "expires": .int(Int(expires)),
          ])
        ], reset: false)
      return true
    }
  }

  public func reset(_ config: [String: RuntimePayload] = [:]) async throws -> RuntimeState {
    try await queue.enqueue { [self] in
      try self.commitConfigLocked(config, reset: true)
      return self.snapshotLocked()
    }
  }

  public func getState() async throws -> RuntimeState {
    try await queue.enqueue { [self] in
      self.snapshotLocked()
    }
  }

  public func start() async throws -> RuntimeState {
    try await queue.enqueue { [self] in
      _ = self.applyMotionInputLocked(.start)
      return self.snapshotLocked()
    }
  }

  public func startGeofences() async throws -> RuntimeState {
    try await queue.enqueue { [self] in
      let hooks = self.geofenceHooks
      // The geofence wake source comes on before the motion input can stop the motion owner of the shared monitor.
      // Bounded: a busy geofence worker (a long reconcile) must not stall the runtime queue and every command behind it.
      if let hooks { await Self.boundedWait(seconds: 1) { await hooks.prepareGeofences() } }
      _ = self.applyMotionInputLocked(.startGeofences)
      return self.snapshotLocked()
    }
  }

  /// Runs `op` in its own task and returns when it finishes or after `seconds`, whichever is first; `op` is not cancelled.
  private static func boundedWait(seconds: Double, _ op: @escaping @Sendable () async -> Void) async {
    let gate = ResumeOnce()
    await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in
      gate.store(k)
      Task {
        await op()
        gate.fire()
      }
      Task {
        try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
        gate.fire()
      }
    }
  }

  public func stop() async throws -> RuntimeState {
    try await queue.enqueue { [self] in
      self.odometerState = self.odometerState.onStop()
      self.locationFilter.reset()
      self.state.odometer = self.odometerState.total
      self.persistOdometerStateLocked()
      _ = self.applyMotionInputLocked(.stop)
      return self.snapshotLocked()
    }
  }

  public func setMotionEnvironment(_ env: MotionEnvironment) {
    if env.authorization != motionEnvironment.authorization {
      EngineLog.info("auth", "location \(motionEnvironment.authorization.rawValue)->\(env.authorization.rawValue)")
    }
    motionEnvironment = env
  }

  public var currentMotionState: MotionState {
    motionState
  }

  public var currentConfig: NormalizedConfig {
    state.normalizedConfig
  }

  /// What the geofence worker needs from the runtime (read through the main actor).
  public func geofenceSettings() -> GeofenceSettings {
    let radius: Double
    switch state.normalizedConfig.value(at: "geolocation.geofenceProximityRadius") {
    case .int(let v)?: radius = Double(v)
    case .double(let v)?: radius = v
    default: radius = 0
    }
    var initialTriggerEntry = true
    if case .bool(let b)? = state.normalizedConfig.value(at: "geolocation.geofenceInitialTriggerEntry") { initialTriggerEntry = b }
    return GeofenceSettings(
      enabled: state.enabled, trackingMode: state.trackingMode == "geofences" ? .geofences : .location,
      proximityRadius: radius, initialTriggerEntry: initialTriggerEntry)
  }

  /// What the geofence transition service needs to build a record (read through the main actor).
  public func geofenceRecordContext() -> GeofenceRecordContext {
    GeofenceRecordContext(
      config: state.normalizedConfig, enabled: state.enabled, isMoving: state.isMoving, odometer: odometerState.total)
  }

  /// Feeds a fix the runtime received to the geofence side, only while tracking is enabled.
  private func feedGeofenceFixLocked(_ fix: LocationFix) {
    guard state.enabled, let hooks = geofenceHooks else { return }
    hooks.onFix(
      GeofenceFix(
        lat: fix.latitude, lon: fix.longitude, accuracy: fix.accuracy, monotonicMs: fix.elapsedRealtimeMs,
        timeMs: fix.timestampMs))
  }

  /// A fix from a geofence wake source (iOS significant changes in geofences-only mode). It only feeds the geofence
  /// side: no motion input, filter, odometer, record or `location` event.
  public func processGeofenceSourceFix(_ raw: LocationFix) async throws {
    try await queue.enqueue { [self] in
      guard raw.isValid, self.state.enabled else { return }
      self.feedGeofenceFixLocked(raw)
    }
  }

  public func seedStationaryAnchorIfMissing(_ anchor: MotionAnchor) {
    if motionState.stationaryAnchor == nil {
      motionState.stationaryAnchor = anchor
    }
    if motionState.lastValidLocation == nil {
      motionState.lastValidLocation = anchor
    }
  }

  /// Synchronous best-effort stop for `applicationWillTerminate` when `stopOnTerminate: true`
  /// so `enabled = false` is persisted before the process exits.
  public func stopSynchronouslyForTermination() {
    odometerState = odometerState.onStop()
    locationFilter.reset()
    state.odometer = odometerState.total
    persistOdometerStateLocked()
    _ = applyMotionInputLocked(.stop)
  }

  public func motionStateSnapshot() async -> MotionState {
    (try? await queue.enqueue { [self] in self.motionState }) ?? motionState
  }

  @discardableResult
  public func submitMotionInput(_ input: MotionInput) async throws -> MotionReduction {
    try await queue.enqueue { [self] in
      self.applyMotionInputLocked(input)
    }
  }

  public var activeDistanceFilterMeters: Double {
    elasticityTracker.activeDistanceFilter
  }

  public func getOdometer() async throws -> Double {
    try await queue.enqueue { [self] in
      self.odometerState.total
    }
  }

  public func setOdometer(_ value: Double) async throws -> RuntimePayload {
    guard value.isFinite, value >= 0.0 else {
      throw NSError(
        domain: "WiseTracker",
        code: 400,
        userInfo: [NSLocalizedDescriptionKey: "INVALID_ARGUMENT"]
      )
    }
    let canRequestPosition: Bool = try await queue.enqueue { [self] in
      self.state.enabled && (self.locationHub?.hasForegroundPermission ?? false)
    }
    if canRequestPosition {
      let odoSettings: OdometerSettings = try await queue.enqueue { [self] in
        OdometerSettings.from(config: self.state.normalizedConfig)
      }
      let targetAcc = odoSettings.accuracyThreshold > 0.0 ? odoSettings.accuracyThreshold : 20.0
      let payload = try await getCurrentPosition(options: [
        "samples": .int(3),
        "desiredAccuracy": .double(targetAcc),
        "persist": .bool(false),
      ])
      return try await queue.enqueue { [self] in
        // Re-check enabled: if stop() ran while getCurrentPosition was in flight,
        // do NOT anchor the odometer to a late fix while stopped.
        let anchorFix = self.state.enabled ? Self.locationFix(from: payload) : nil
        self.odometerState = self.odometerState.resetTo(
          value: value,
          anchorFix: anchorFix,
          currentBootId: anchorFix != nil ? self.bootIdProvider() : nil
        )
        self.state.odometer = self.odometerState.total
        self.persistOdometerStateLocked()
        if case .object(var dict) = payload {
          dict["odometer"] = .double(self.odometerState.total)
          dict["odometer_error"] = .double(self.odometerState.error)
          return .object(dict)
        }
        return payload
      }
    }

    return try await queue.enqueue { [self] in
      // Tracking off, location off, or permission missing: never turn location on
      // and never use the synthetic (0, 0) coordinate as an anchor.
      self.odometerState = self.odometerState.resetTo(value: value, anchorFix: nil, currentBootId: nil)
      self.state.odometer = self.odometerState.total
      self.persistOdometerStateLocked()
      let nowWallMs = Int64(Date().timeIntervalSince1970 * 1000.0)
      let synthetic = LocationFix(
        latitude: 0.0,
        longitude: 0.0,
        accuracy: 0.0,
        timestampMs: nowWallMs,
        elapsedRealtimeMs: self.clock.nowMs(),
        isMock: false,
        isMoving: self.state.isMoving,
        odometer: self.odometerState.total,
        odometerError: self.odometerState.error,
        sample: false,
        extras: [:]
      )
      return synthetic.toRecordPayload(nowElapsedMs: self.clock.nowMs())
    }
  }

  public func resetOdometer() async throws -> RuntimePayload {
    try await setOdometer(0.0)
  }

  /// Processes a raw continuous-tracking fix through elasticity, multi-policy location filter,
  /// and cross-platform Kalman odometer (active only in continuous location tracking mode).
  @discardableResult
  public func processTrackingFix(_ raw: LocationFix) async throws -> LocationFilterDecision {
    try await queue.enqueue { [self] in self.streamFixLocked(raw) }
  }

  /// Queues a fix of the continuous stream at once: fixes that come together keep their order, and a command given after
  /// them runs after them.
  public func postTrackingFix(_ raw: LocationFix) {
    queue.post { [self] in _ = self.streamFixLocked(raw) }
  }

  /// Queues a location for motion detection only, in the order of the calls.
  public func postStreamLocation(_ raw: LocationFix) {
    queue.post { [self] in _ = self.applyMotionInputLocked(.streamLocation(MotionAnchor.from(fix: raw))) }
  }

  private func streamFixLocked(_ raw: LocationFix) -> LocationFilterDecision {
    // Only the first fix can be a cached one. Later ones may come late in a batch, and the filter drops older ones.
    if !locationFilter.hasReference, ignoresCachedFixLocked(raw) { return .ignore(reason: "old") }
    return trackingFixLocked(raw)
  }

  /// A fix older than this says nothing about where the phone is now.
  static let maxCachedFixAgeMs: Int64 = 300_000

  /// iOS can hand over a cached fix, hours old, when updates start again, as after a relaunch. It must not become a new
  /// point or a motion input.
  private func ignoresCachedFixLocked(_ raw: LocationFix) -> Bool {
    // Geofences-only mode records nothing, and an old place can be the only one that picks the nearest geofences.
    guard state.trackingMode != "geofences" else { return false }
    let ageMs = clock.nowMs() - raw.elapsedRealtimeMs
    guard ageMs > Self.maxCachedFixAgeMs else { return false }
    EngineLog.info("fix", "ignored reason=old age=\(ageMs / 1000)s")
    return true
  }

  /// A significant-change fix (iOS). The mode is read inside the queued job, so a fix queued behind a mode switch
  /// follows the mode that switch sets: geofences-only feeds the geofence side only, location mode goes through tracking.
  public func postSignificantChangeFix(_ raw: LocationFix) {
    queue.post { [self] in
      if EngineLog.current.isEnabled(.info) {
        let dist = self.motionState.stationaryAnchor.map {
          EngineLogLines.metres(haversineMeters($0.latitude, $0.longitude, raw.latitude, raw.longitude))
        }
        EngineLog.info("slc", "fix acc=\(EngineLogLines.metres(raw.accuracy)) dist=\(dist ?? "none") mode=\(self.state.trackingMode)")
      }
      if self.state.trackingMode == "geofences" {
        guard raw.isValid, self.state.enabled else { return }
        self.feedGeofenceFixLocked(raw)
      } else if self.ignoresCachedFixLocked(raw) {
        // With `useSignificantChangesOnly` it can be the only position that lets geofences be registered.
        guard raw.isValid, self.state.enabled else { return }
        self.feedGeofenceFixLocked(raw)
      } else {
        _ = self.trackingFixLocked(raw)
      }
    }
  }

  /// The body of `processTrackingFix`; runs on the runtime queue.
  private func trackingFixLocked(_ raw: LocationFix) -> LocationFilterDecision {
    guard raw.isValid else { return .ignore(reason: "invalid") }
    guard state.enabled else { return .ignore(reason: "disabled") }
    // Spec §4.3: raw locations reach motion detection BEFORE LocationFilter.
    _ = applyMotionInputLocked(.streamLocation(MotionAnchor.from(fix: raw)))
    let elasticitySettings = ElasticitySettings.from(config: state.normalizedConfig)
    let elasticityResult = elasticityTracker.update(
      speed: raw.speed,
      accuracy: raw.accuracy,
      settings: elasticitySettings
    )
    if elasticityResult.changed {
      onElasticityChanged?(elasticityResult.effectiveDistanceFilter)
    }

    let filterSettings = LocationFilterSettings.effective(from: state.normalizedConfig)
    let decision = locationFilter.evaluate(
      raw,
      settings: filterSettings,
      activeDistanceFilter: elasticityTracker.activeDistanceFilter
    )
    if case .ignore = decision {} else { feedGeofenceFixLocked(raw) }
    switch decision {
    case .ignore(let reason):
      EngineLog.debug("fix", "ignored reason=\(reason)")
      return decision
    case .reject(_, let reason, let accuracy, _):
      EngineLog.debug("fix", "rejected reason=\(reason.rawValue) acc=\(EngineLogLines.metres(accuracy))")
      if let rejectionPayload = decision.rejectionEventPayload(nowElapsedMs: clock.nowMs()) {
        events.emit(TrackingEvent(name: "locationfilter", payload: rejectionPayload))
      }
      return decision
    case .accept(let original, let stepMeters):
      EngineLog.debug("fix", "accepted acc=\(EngineLogLines.metres(original.accuracy)) step=\(EngineLogLines.metres(stepMeters))")
      let useSlc: Bool
      if case .bool(let b) = state.normalizedConfig.value(at: "geolocation.useSignificantChangesOnly") {
        useSlc = b
      } else {
        useSlc = false
      }
      let continuousTracking = state.enabled && state.trackingMode == "location" && !useSlc
      var atomicOdometerJson: String? = nil
      if continuousTracking {
        let odoSettings = OdometerSettings.from(config: state.normalizedConfig)
        odometerState = odometerState.accept(
          fix: original,
          settings: odoSettings,
          isMoving: state.isMoving,
          currentBootId: bootIdProvider()
        )
        state.odometer = odometerState.total
        atomicOdometerJson = odometerState.toJson()
      }
      var enriched = original
      enriched.odometer = odometerState.total
      enriched.odometerError = odometerState.error
      let payload = buildAndMaybePersistFixLocked(
        enriched,
        source: .tracking,
        requestedPersist: nil,
        callExtras: [:],
        odometerStateJson: atomicOdometerJson
      )
      events.emit(TrackingEvent(name: "location", payload: payload))
      return decision
    }
  }

  public func changePace(isMoving: Bool) async throws -> RuntimeState {
    try await queue.enqueue { [self] in
      let beforeTid = self.motionState.transitionId
      _ = self.applyMotionInputLocked(.changePace(moving: isMoving))
      if self.motionState.transitionId != beforeTid && self.locationHub == nil {
        self.emittedSyntheticTransitionId = self.motionState.transitionId
        let syntheticLocation: RuntimePayload = .object([
          "is_moving": .bool(isMoving)
        ])
        let motionPayload: RuntimePayload = .object([
          "isMoving": .bool(isMoving),
          "location": syntheticLocation,
        ])
        self.events.emitMotionTransition(location: syntheticLocation, motionChange: motionPayload)
      }
      return self.snapshotLocked()
    }
  }

  public func getCurrentPosition(
    options: [String: RuntimePayload] = [:]
  ) async throws -> RuntimePayload {
    guard let hub = locationHub else {
      throw LocationErrorCode.locationUnknown
    }
    let snapshot = try await getState()
    guard hub.hasForegroundPermission else {
      throw LocationErrorCode.permissionDenied
    }

    let parsed = CurrentPositionOptions.parse(options, config: snapshot.normalizedConfig)
    let target = parsed.effectiveTargetAccuracy(config: snapshot.normalizedConfig)
    let startedAtMs = clock.nowMs()

    func cacheQualifies(_ fix: LocationFix) -> Bool {
      guard parsed.maximumAgeMs > 0 else { return false }
      let ageMs = clock.nowMs() - fix.elapsedRealtimeMs
      guard ageMs >= 0 && ageMs <= parsed.maximumAgeMs else { return false }
      if let explicitAcc = parsed.explicitDesiredAccuracy {
        guard explicitAcc > 0 && fix.accuracy <= explicitAcc else { return false }
      }
      return true
    }

    if let cached = hub.freshestFix, cacheQualifies(cached) {
      return finishCurrentPositionLocked(cached, parsed: parsed)
    }

    @MainActor
    final class RequestState {
      var samples: [LocationFix] = []
      var finished = false
      var leaseId: String?
      var timeoutTimer: CancellableTimer?
      var continuation: CheckedContinuation<RuntimePayload, Error>?

      func finish(_ result: Result<RuntimePayload, Error>, hub: LocationHub) {
        guard !finished else { return }
        finished = true
        timeoutTimer?.cancel()
        timeoutTimer = nil
        if let lid = leaseId {
          leaseId = nil
          hub.release(lid)
        }
        let cont = continuation
        continuation = nil
        if let cont {
          switch result {
          case .success(let payload): cont.resume(returning: payload)
          case .failure(let error): cont.resume(throwing: error)
          }
        }
      }
    }

    let reqState = RequestState()

    return try await withTaskCancellationHandler {
      try await withCheckedThrowingContinuation { continuation in
        if Task.isCancelled {
          continuation.resume(throwing: CancellationError())
          return
        }
        reqState.continuation = continuation

        let lease = hub.acquire(
          owner: "getCurrentPosition-\(UUID().uuidString)",
          settings: LocationStreamSettings(
            accuracy: .high,
            distanceFilterMeters: 0,
            intervalMs: 1000,
            fastestIntervalMs: -1,
            deferTimeMs: 0,
            allowsBackgroundUpdates: false,
            allowIdenticalLocations: true,
            enforceClientIntervalThrottle: false
          ),
          onLocation: { [weak self] fix in
            guard let self, !reqState.finished else { return }
            guard fix.isValid, fix.elapsedRealtimeMs >= startedAtMs else { return }
            reqState.samples.append(fix)
            var sampleFix = fix
            sampleFix.sample = true
            sampleFix.isMoving = self.state.isMoving
            let samplePayload = sampleFix.toRecordPayload(nowElapsedMs: self.clock.nowMs())
            self.events.emit(TrackingEvent(name: "location", payload: samplePayload))

            let hitTarget = target > 0 && fix.accuracy <= target
            if hub.isApproximateOnly || hitTarget || reqState.samples.count >= parsed.samples {
              if let best = reqState.samples.min(by: { $0.accuracy < $1.accuracy }) {
                let payload = self.finishCurrentPositionLocked(best, parsed: parsed)
                reqState.finish(.success(payload), hub: hub)
              }
            }
          },
          onError: { [weak self] code in
            guard let self, !reqState.finished else { return }
            if let best = reqState.samples.min(by: { $0.accuracy < $1.accuracy }) {
              let payload = self.finishCurrentPositionLocked(best, parsed: parsed)
              reqState.finish(.success(payload), hub: hub)
            } else {
              reqState.finish(.failure(code), hub: hub)
            }
          }
        )
        if reqState.finished {
          hub.release(lease.leaseId)
          return
        }
        reqState.leaseId = lease.leaseId

        let delayMs = Int64((parsed.timeoutSeconds * 1000.0).rounded())
        let timer = self.timerScheduler.schedule(delayMs: delayMs) { [weak self] in
          guard let self, !reqState.finished else { return }
          if let best = reqState.samples.min(by: { $0.accuracy < $1.accuracy }) {
            let payload = self.finishCurrentPositionLocked(best, parsed: parsed)
            reqState.finish(.success(payload), hub: hub)
          } else if let cached = hub.freshestFix, cacheQualifies(cached) {
            let payload = self.finishCurrentPositionLocked(cached, parsed: parsed)
            reqState.finish(.success(payload), hub: hub)
          } else {
            reqState.finish(.failure(LocationErrorCode.timeout), hub: hub)
          }
        }
        if reqState.finished {
          timer.cancel()
        } else {
          reqState.timeoutTimer = timer
        }
      }
    } onCancel: {
      Task { @MainActor in
        reqState.finish(.failure(CancellationError()), hub: hub)
      }
    }
  }

  public func watchPosition(
    bridgeId: String,
    watchId: String,
    options: [String: RuntimePayload]
  ) async throws {
    try await queue.enqueue { [self] in
      guard self.events.activeBridgeId == bridgeId else { return }
      // Stop any existing watch with the same ID cleanly before replacing
      self.activeWatches.removeValue(forKey: watchId)?.stop(hub: self.locationHub)

      self.watchOwner[watchId] = bridgeId
      self.watchesByBridge[bridgeId, default: []].insert(watchId)

      guard let hub = self.locationHub else { return }
      guard hub.hasForegroundPermission else {
        self.watchOwner.removeValue(forKey: watchId)
        self.watchesByBridge[bridgeId]?.remove(watchId)
        if self.watchesByBridge[bridgeId]?.isEmpty == true {
          self.watchesByBridge.removeValue(forKey: bridgeId)
        }
        self.events.emit(
          TrackingEvent(
            name: "watchpositionerror",
            payload: .int(LocationErrorCode.permissionDenied.rawValue),
            watchId: watchId
          )
        )
        return
      }
      let parsed = WatchPositionOptionsParsed.parse(options)
      let watch = ActiveWatch(watchId: watchId, bridgeId: bridgeId, options: parsed)
      self.activeWatches[watchId] = watch

      @MainActor
      func armWatchdog() {
        watch.timeoutTimer?.cancel()
        watch.timeoutTimer = self.timerScheduler.schedule(delayMs: parsed.timeoutMs) { [weak self] in
          guard let self, !watch.cancelled else { return }
          self.events.emit(
            TrackingEvent(
              name: "watchpositionerror",
              payload: .int(LocationErrorCode.timeout.rawValue),
              watchId: watchId
            )
          )
          // Per-fix timeout NEVER kills the watch stream: re-arm for the next fix.
          armWatchdog()
        }
      }

      let lease = hub.acquire(
        owner: "watch-\(watchId)",
        settings: LocationStreamSettings(
          accuracy: parsed.desiredAccuracy,
          distanceFilterMeters: 0,
          intervalMs: parsed.intervalMs,
          fastestIntervalMs: -1,
          deferTimeMs: 0,
          allowsBackgroundUpdates: false,
          allowIdenticalLocations: false
        ),
        onLocation: { [weak self] fix in
          guard let self, !watch.cancelled else { return }
          armWatchdog()
          let payload = self.buildAndMaybePersistFixLocked(
            fix,
            source: .watch,
            requestedPersist: parsed.persist,
            callExtras: parsed.extras
          )
          self.events.emit(TrackingEvent(name: "watchposition", payload: payload, watchId: watchId))
          self.feedGeofenceFixLocked(fix)
        },
        onError: { [weak self] code in
          guard let self, !watch.cancelled else { return }
          self.events.emit(
            TrackingEvent(
              name: "watchpositionerror",
              payload: .int(code.rawValue),
              watchId: watchId
            )
          )
        }
      )
      watch.leaseId = lease.leaseId
      armWatchdog()
    }
  }

  public func stopWatchPosition(watchId: String) async throws -> Bool {
    try await queue.enqueue { [self] in
      guard let owner = self.watchOwner.removeValue(forKey: watchId) else { return false }
      self.watchesByBridge[owner]?.remove(watchId)
      if self.watchesByBridge[owner]?.isEmpty == true {
        self.watchesByBridge.removeValue(forKey: owner)
      }
      self.activeWatches.removeValue(forKey: watchId)?.stop(hub: self.locationHub)
      return true
    }
  }

  private func finishCurrentPositionLocked(
    _ raw: LocationFix,
    parsed: CurrentPositionOptions
  ) -> RuntimePayload {
    let payload = buildAndMaybePersistFixLocked(
      raw,
      source: .currentPosition,
      requestedPersist: parsed.persist,
      callExtras: parsed.extras
    )
    let persisted = PersistencePolicy.shouldPersist(
      source: .currentPosition,
      sample: false,
      requestedPersist: parsed.persist,
      enabled: state.enabled,
      config: state.normalizedConfig
    )
    if persisted {
      events.emit(TrackingEvent(name: "location", payload: payload))
    }
    feedGeofenceFixLocked(raw)
    return payload
  }

  func buildAndMaybePersistFixLocked(
    _ raw: LocationFix,
    source: InsertSource,
    event: String? = nil,
    requestedPersist: Bool?,
    callExtras: [String: RuntimePayload],
    odometerStateJson: String? = nil,
    enabledOverride: Bool? = nil,
    isMovingOverride: Bool? = nil
  ) -> RuntimePayload {
    var mergedExtras: [String: RuntimePayload] = [:]
    if case .object(let cfgExtras) = state.normalizedConfig.value(at: "persistence.extras") {
      mergedExtras = cfgExtras
    }
    for (k, v) in callExtras {
      mergedExtras[k] = v
    }

    var finalFix = raw
    finalFix.sample = false
    finalFix.isMoving = isMovingOverride ?? state.isMoving
    finalFix.extras = mergedExtras

    let payload = finalFix.toRecordPayload(nowElapsedMs: clock.nowMs())
    if let locationStore {
      let json = LocationJsonSerializer.serialize(payload)
      let nowWallMs = Int64(Date().timeIntervalSince1970 * 1000.0)
      // Render once, at insert time: a later template change never touches queued rows.
      let willPersist = PersistencePolicy.shouldPersist(
        source: source,
        sample: false,
        requestedPersist: requestedPersist,
        enabled: enabledOverride ?? state.enabled,
        config: state.normalizedConfig
      )
      let rendered: RenderedPayload
      if willPersist, case .object(let renderRecord) = payload {
        rendered = PayloadRenderer.render(
          source: source, record: renderRecord, extras: mergedExtras, config: state.normalizedConfig, diag: diag,
          event: event)
      } else {
        rendered = RenderedPayload(payloadJson: json, renderError: nil)
      }
      let input = LocationRecordInput(
        uuid: finalFix.uuid,
        source: source,
        event: event,
        occurredAtMs: finalFix.timestampMs,
        insertedAtMs: nowWallMs,
        recordJson: json,
        payloadJson: rendered.payloadJson,
        renderError: rendered.renderError,
        sample: false,
        requestedPersist: requestedPersist
      )
      _ = try? locationStore.insertLocationWithOdometerState(
        input,
        odometerStateJson: odometerStateJson,
        enabled: enabledOverride ?? state.enabled,
        config: state.normalizedConfig,
        nowMs: nowWallMs
      )
    }
    return payload
  }

  private func snapshotLocked() -> RuntimeState {
    var copy = state
    copy.ready = events.isReady
    copy.odometer = odometerState.total
    return copy
  }

  private func restoreFromStoreLocked() -> RuntimeState {
    // Idempotent once successfully restored so JS reloads or repeated wakeups never clobber
    // live motion phases (.stopPending, .settling, .starting, etc.).
    if hasRestored && !lastConfigLoadUnreadable {
      return snapshotLocked()
    }
    hasRestored = true
    if let snapshot = try? locationStore?.loadOdometerState(),
      let restoredOdo = OdometerState.fromJson(snapshot.stateJson)
    {
      odometerState = restoredOdo
      state.odometer = restoredOdo.total
    }
    guard let configStore else { return snapshotLocked() }
    switch configStore.loadConfig() {
    case .loaded(let savedConfig):
      lastConfigLoadUnreadable = false
      state.normalizedConfig = savedConfig
      state.config = RuntimeState.buildConfigDictionary(from: savedConfig)
      _ = elasticityTracker.reset(to: ElasticitySettings.from(config: savedConfig))
      state.isFirstBoot = false
      if let flags = configStore.loadRuntimeFlags() {
        ownsRuntimeFlags = true
        state.enabled = flags.enabled
        state.trackingMode = flags.trackingMode
        state.isMoving = flags.trackingMode == "geofences" ? false : flags.isMoving
      }
      syncMotionStateFromRuntimeFlagsLocked()
    case .notFound:
      lastConfigLoadUnreadable = false
      ownsRuntimeFlags = true
      let defaults = ConfigNormalizer.defaults(platform: platform)
      state.normalizedConfig = defaults
      state.config = RuntimeState.buildConfigDictionary(from: defaults)
      _ = elasticityTracker.reset(to: ElasticitySettings.from(config: defaults))
      state.isFirstBoot = true
    case .unreadable:
      // Safe fallback: start stopped on defaults with isFirstBoot = true,
      // and leave stored config, DB data, geofences, alarms and jobs untouched.
      lastConfigLoadUnreadable = true
      ownsRuntimeFlags = false
      let defaults = ConfigNormalizer.defaults(platform: platform)
      state.enabled = false
      state.isMoving = false
      state.trackingMode = "location"
      state.normalizedConfig = defaults
      state.config = RuntimeState.buildConfigDictionary(from: defaults)
      _ = elasticityTracker.reset(to: ElasticitySettings.from(config: defaults))
      state.isFirstBoot = true
      syncMotionStateFromRuntimeFlagsLocked()
    }
    // An unreadable config says nothing about the level: the persisted one stays until a config can be read.
    if !lastConfigLoadUnreadable { EngineLog.current.apply(config: state.normalizedConfig) }
    return snapshotLocked()
  }

  private func commitConfigLocked(_ incoming: [String: RuntimePayload], reset: Bool) throws {
    if reset {
      configuredStartMoving = false
    }
    if case .bool(let m) = incoming["isMoving"] {
      configuredStartMoving = m
    } else if case .object(let geo) = incoming["geolocation"], case .bool(let m) = geo["isMoving"] {
      configuredStartMoving = m
    }
    let prevUseSlc: Bool
    if case .bool(let b) = state.normalizedConfig.value(at: "geolocation.useSignificantChangesOnly") {
      prevUseSlc = b
    } else {
      prevUseSlc = false
    }
    let result = ConfigNormalizer.commit(
      current: state.normalizedConfig,
      incoming: incoming,
      reset: reset,
      platform: platform
    )
    if let configStore {
      try configStore.saveConfig(result.current)
    }
    lastConfigLoadUnreadable = false
    state.normalizedConfig = result.current
    state.config = RuntimeState.buildConfigDictionary(from: result.current)
    if !result.changedKeys.isDisjoint(with: ["logger.logLevel", "logger.logMaxDays"]) {
      EngineLog.current.apply(config: result.current)
    }
    if !result.changedKeys.isEmpty {
      // Keys only: a value can be a token or a URL.
      EngineLog.info("config", "changed keys=\(result.changedKeys.sorted().joined(separator: ","))")
    }
    let elasticityKeys: Set<String> = [
      "geolocation.distanceFilter",
      "geolocation.disableElasticity",
      "geolocation.elasticityMultiplier",
      "geolocation.filter.trackingAccuracyThreshold",
    ]
    if reset || !result.changedKeys.isDisjoint(with: elasticityKeys) {
      _ = elasticityTracker.reset(to: ElasticitySettings.from(config: result.current))
    }
    if result.changedKeys.contains("geolocation.useSignificantChangesOnly") {
      _ = applyMotionInputLocked(.configChanged(previousUseSignificantChangesOnly: prevUseSlc))
    }
    if !result.changedKeys.isEmpty {
      onConfigChanged?(result)
      onConfigCommitted?(result, result.current)
    }
  }

  private func syncMotionStateFromRuntimeFlagsLocked() {
    let mode: TrackingMode = state.trackingMode == "geofences" ? .geofences : .location
    let coercedMoving = mode == .geofences ? false : state.isMoving
    let useSlc: Bool
    if case .bool(let b) = state.normalizedConfig.value(at: "geolocation.useSignificantChangesOnly") {
      useSlc = b
    } else {
      useSlc = false
    }
    state.isMoving = coercedMoving
    motionState.enabled = state.enabled
    motionState.trackingMode = mode
    motionState.isMoving = coercedMoving
    motionState.significantChangesActive = state.enabled && mode == .location && useSlc
    if !state.enabled {
      motionState.phase = .disabled
    } else if mode == .geofences {
      motionState.phase = .geofencesOnly
    } else {
      motionState.phase = coercedMoving ? .tracking : .stationary
    }
  }

  @discardableResult
  private func applyMotionInputLocked(_ input: MotionInput) -> MotionReduction {
    let wasEnabled = state.enabled
    let wasTrackingMode = state.trackingMode
    let wasPhase = motionState.phase
    var env = motionEnvironment
    if env.nowElapsedMs == 0 {
      env.nowElapsedMs = clock.nowMs()
    }
    if env.bootId.isEmpty {
      env.bootId = bootIdProvider()
    }
    let motionCfg = MotionConfig.from(config: state.normalizedConfig, startMoving: configuredStartMoving)
    let before = motionState
    let reduction = MotionReducer.reduce(state: motionState, input: input, config: motionCfg, env: env)
    motionState = reduction.state
    if EngineLog.current.isEnabled(.info) {
      for line in EngineLogLines.motion(before: before, after: reduction.state, input: input, config: motionCfg) {
        EngineLog.info("motion", line)
      }
    }
    state.enabled = motionState.enabled
    state.isMoving = motionState.isMoving
    state.trackingMode = motionState.trackingMode.rawValue
    switch input {
    case .start, .startGeofences, .stop: ownsRuntimeFlags = true  // The app decides, whatever was saved.
    default: break
    }
    if ownsRuntimeFlags { persistRuntimeFlagsLocked() }

    if let hooks = geofenceHooks {
      if reduction.effects.contains(.stopGeofencesAndResetEntryState) {
        hooks.onStopped()
      } else if (state.enabled && !wasEnabled) || state.trackingMode != wasTrackingMode
        || (motionState.phase == .stationary && wasPhase != .stationary)
      {
        hooks.onForce()
      }
    }

    for effect in reduction.effects {
      switch effect {
      case .emitEnabledChange(let enabled):
        events.emit(TrackingEvent(name: "enabledchange", payload: .bool(enabled)))
      case .emitActivityChange(let activity):
        events.emit(
          TrackingEvent(
            name: "activitychange",
            payload: .object([
              "activity": .string(activity.type.rawValue),
              "confidence": .int(activity.confidence),
            ])
          )
        )
      case .emitProviderChange:
        events.emit(TrackingEvent(name: "providerchange", payload: .object(["enabled": .bool(false)])))
      case .recordTransitionFix(let anchor, let isMoving, let tid):
        let fix = LocationFix(
          latitude: anchor.latitude,
          longitude: anchor.longitude,
          accuracy: anchor.accuracy,
          timestampMs: anchor.timestampMs,
          elapsedRealtimeMs: anchor.elapsedRealtimeMs,
          isMock: anchor.isMock,
          isMoving: isMoving
        )
        let useSlc: Bool
        if case .bool(let b) = state.normalizedConfig.value(at: "geolocation.useSignificantChangesOnly") {
          useSlc = b
        } else {
          useSlc = false
        }
        // Use pre-stop enabled/trackingMode so stopOnStationary final-leg fix still updates odometer & persists.
        let activeForFix = state.enabled || wasEnabled
        let modeForFix = state.enabled ? state.trackingMode : wasTrackingMode
        let continuous = activeForFix && modeForFix == "location" && !useSlc
        var atomicOdoJson: String? = nil
        if continuous {
          let odoSettings = OdometerSettings.from(config: state.normalizedConfig)
          odometerState = odometerState.accept(
            fix: fix,
            settings: odoSettings,
            isMoving: isMoving,
            currentBootId: bootIdProvider()
          )
          state.odometer = odometerState.total
          atomicOdoJson = odometerState.toJson()
        }
        var enriched = fix
        enriched.odometer = odometerState.total
        enriched.odometerError = odometerState.error
        feedGeofenceFixLocked(fix)
        let locPayload = buildAndMaybePersistFixLocked(
          enriched,
          source: .motionchange,
          event: "motionchange",
          requestedPersist: nil,
          callExtras: [:],
          odometerStateJson: atomicOdoJson,
          enabledOverride: activeForFix,
          isMovingOverride: isMoving
        )
        if emittedSyntheticTransitionId == tid {
          emittedSyntheticTransitionId = nil
        } else {
          let motionPayload: RuntimePayload = .object([
            "isMoving": .bool(isMoving),
            "location": locPayload,
          ])
          events.emitMotionTransition(location: locPayload, motionChange: motionPayload)
        }
      default:
        break
      }
    }
    if !reduction.effects.isEmpty {
      onMotionEffects?(reduction.effects, motionState, state.normalizedConfig)
    }
    return reduction
  }

  private func persistOdometerStateLocked() {
    let nowWallMs = Int64(Date().timeIntervalSince1970 * 1000.0)
    try? locationStore?.saveOdometerState(stateJson: odometerState.toJson(), updatedAtMs: nowWallMs)
  }

  private static func locationFix(from payload: RuntimePayload) -> LocationFix? {
    guard case .object(let dict) = payload,
      case .object(let coords) = dict["coords"],
      let lat = CurrentPositionOptions.doubleValue(coords["latitude"]),
      let lon = CurrentPositionOptions.doubleValue(coords["longitude"]),
      let acc = CurrentPositionOptions.doubleValue(coords["accuracy"])
    else { return nil }
    let elapsedMs = CurrentPositionOptions.int64Value(dict["elapsed_realtime_ms"]) ?? 0
    let nowWallMs = Int64(Date().timeIntervalSince1970 * 1000.0)
    return LocationFix(
      latitude: lat,
      longitude: lon,
      accuracy: acc,
      speed: CurrentPositionOptions.doubleValue(coords["speed"]),
      timestampMs: nowWallMs,
      elapsedRealtimeMs: elapsedMs
    )
  }

  private func persistRuntimeFlagsLocked() {
    let flags = RuntimeFlags(
      enabled: state.enabled,
      isMoving: state.isMoving,
      trackingMode: state.trackingMode
    )
    try? configStore?.saveRuntimeFlags(flags)
  }
}


public struct GeofenceSettings: Sendable, Equatable {
  public let enabled: Bool
  public let trackingMode: GeofenceTrackingMode
  public let proximityRadius: Double
  /// `geolocation.geofenceInitialTriggerEntry`.
  public let initialTriggerEntry: Bool

  public init(enabled: Bool, trackingMode: GeofenceTrackingMode, proximityRadius: Double, initialTriggerEntry: Bool = true) {
    self.enabled = enabled
    self.trackingMode = trackingMode
    self.proximityRadius = proximityRadius
    self.initialTriggerEntry = initialTriggerEntry
  }
}

/// Resumes its continuation the first time `fire` is called.
private final class ResumeOnce: @unchecked Sendable {
  private let lock = NSLock()
  private var continuation: CheckedContinuation<Void, Never>?
  func store(_ k: CheckedContinuation<Void, Never>) { lock.withLock { continuation = k } }
  func fire() {
    let k = lock.withLock { () -> CheckedContinuation<Void, Never>? in
      defer { continuation = nil }
      return continuation
    }
    k?.resume()
  }
}
