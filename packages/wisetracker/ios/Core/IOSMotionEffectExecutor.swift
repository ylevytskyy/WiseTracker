import Foundation

@MainActor
public protocol IOSMotionActivityPort: AnyObject {
  var isAuthorized: Bool { get }
  func startUpdates(_ handler: @escaping @MainActor (MotionActivity) -> Void)
  func stopUpdates()
}

/// Executes iOS `MotionEffect`s produced by `MotionReducer` on `LocationHub`, Core Location
/// monitoring (`IOSLocationSurvivalPort`), Core Motion (`IOSMotionActivityPort`), timers,
/// and `preventSuspend` / heartbeat hooks (Milestone 6, Slice 6.2).
@MainActor
public final class IOSMotionEffectExecutor {
  public nonisolated static let transitionFixTargetAccuracyMeters: Double = 20.0
  public nonisolated static let defaultTransitionFixTimeoutMs: Int64 = 10_000
  public nonisolated static let defaultRetryAnchorDelayMs: Int64 = 30_000
  public nonisolated static let defaultArmRegionTimeoutMs: Int64 = 10_000

  private weak var runtime: TrackingRuntimeCore?
  private let locationHub: LocationHub
  private let locationPort: IOSLocationSurvivalPort
  private let activityPort: IOSMotionActivityPort
  private let timerScheduler: LocationTimerScheduler
  private let transitionFixTimeoutMs: Int64
  /// Wall clock for single-fix requests, so a fix recorded before the request (iOS hands over its last known location
  /// first, however old) is ignored. nil accepts fixes of any age.
  private let wallClockMs: (() -> Int64)?
  private let retryAnchorDelayMs: Int64
  private let armRegionTimeoutMs: Int64

  public private(set) var activeStationaryRegionId: String?
  public private(set) var activeStationaryTransitionId: Int64?
  public private(set) var isHoldingRegularDelivery: Bool = false
  public private(set) var isLowPrecisionActive: Bool = false
  public private(set) var isContinuousStreamActive: Bool = false
  public private(set) var isSlcActive: Bool = false

  private var trackingLeaseId: String?
  private var lowPrecisionLeaseId: String?
  private var settlementLeaseId: String?
  private var transitionFixRequest: SingleFixRequest?
  private var transitionFixActiveId: Int64?
  private var exitVerifyRequest: SingleFixRequest?
  private var exitVerifyActiveId: Int64?
  private var stopTimer: CancellableTimer?
  private var motionTriggerDelayTimer: CancellableTimer?
  private var elapsedLimitTimer: CancellableTimer?
  private var retryAnchorTimer: CancellableTimer?
  private var armRegionTimer: CancellableTimer?

  public var onActiveStationaryRegionChanged: (@MainActor (String?) -> Void)?
  public var onStartPreventSuspendAndHeartbeat: (@MainActor () -> Void)?
  public var onStopPreventSuspendAndHeartbeat: (@MainActor () -> Void)?
  /// Called with each motion state and config before its effects run, and after a config change.
  public var onMotionStateWillApply: (@MainActor (MotionState, NormalizedConfig) -> Void)?

  public init(
    runtime: TrackingRuntimeCore,
    locationHub: LocationHub,
    locationPort: IOSLocationSurvivalPort,
    activityPort: IOSMotionActivityPort,
    timerScheduler: LocationTimerScheduler? = nil,
    transitionFixTimeoutMs: Int64 = IOSMotionEffectExecutor.defaultTransitionFixTimeoutMs,
    retryAnchorDelayMs: Int64 = IOSMotionEffectExecutor.defaultRetryAnchorDelayMs,
    armRegionTimeoutMs: Int64 = IOSMotionEffectExecutor.defaultArmRegionTimeoutMs,
    wallClockMs: (() -> Int64)? = nil
  ) {
    self.wallClockMs = wallClockMs
    self.runtime = runtime
    self.locationHub = locationHub
    self.locationPort = locationPort
    self.activityPort = activityPort
    self.timerScheduler = timerScheduler ?? DefaultLocationTimerScheduler()
    self.transitionFixTimeoutMs = transitionFixTimeoutMs
    self.retryAnchorDelayMs = retryAnchorDelayMs
    self.armRegionTimeoutMs = armRegionTimeoutMs
  }

  public func attach() {
    runtime?.onMotionEffects = { [weak self] effects, state, config in
      self?.execute(effects: effects, motionState: state, config: config)
    }
    runtime?.onElasticityChanged = { [weak self] _ in
      self?.refreshContinuousStreamSettingsIfActive()
    }
    runtime?.onConfigCommitted = { [weak self] _, config in
      self?.handleConfigCommitted(config)
    }
  }

  public func execute(
    effects: [MotionEffect],
    motionState: MotionState,
    config: NormalizedConfig
  ) {
    onMotionStateWillApply?(motionState, config)
    for effect in effects {
      executeOne(effect, motionState: motionState, config: config)
    }
  }

  /// Applies runtime `setConfig`/`reset` changes to active stream, pauses setting, SLC,
  /// and `preventSuspend` without requiring `stop()`/`start()`.
  public func handleConfigCommitted(_ config: NormalizedConfig) {
    guard let runtime else { return }
    let motion = runtime.currentMotionState
    onMotionStateWillApply?(motion, config)
    applyPausesSetting(config: config)
    if isContinuousStreamActive {
      startOrUpdateContinuousStream(holdRegularDelivery: isHoldingRegularDelivery, config: config)
    }
    let motionCfg = MotionConfig.from(config: config)
    if motion.enabled && motion.trackingMode == .location {
      if !motionCfg.useSignificantChangesOnly {
        let stopOnTerminate = configBool(config, key: "app.stopOnTerminate", default: true)
        if motion.isMoving && !stopOnTerminate && locationPort.authorizationLevel == .always {
          startSlcIfAllowed()
        } else if isSlcActive {
          isSlcActive = false
          locationPort.stopSignificantLocationChanges()
        }
      }
      if !motion.isMoving {
        if motionCfg.effectivePreventSuspend && motionCfg.heartbeatIntervalSeconds > 0 {
          onStartPreventSuspendAndHeartbeat?()
        } else {
          onStopPreventSuspendAndHeartbeat?()
        }
      } else {
        onStopPreventSuspendAndHeartbeat?()
      }
    } else {
      onStopPreventSuspendAndHeartbeat?()
    }
  }

  /// Updates the active continuous-tracking lease when elasticity changes `distanceFilter`.
  public func refreshContinuousStreamSettingsIfActive() {
    guard isContinuousStreamActive, let runtime else { return }
    startOrUpdateContinuousStream(
      holdRegularDelivery: isHoldingRegularDelivery,
      config: runtime.currentConfig
    )
  }

  /// Reconciles OS registrations with persisted state after launch or foreground resume.
  public func reconcile(state: RuntimeState) {
    guard let runtime else { return }
    let motion = runtime.currentMotionState
    let config = state.normalizedConfig
    let motionCfg = MotionConfig.from(config: config)
    applyPausesSetting(config: config)

    guard motion.enabled else {
      releaseAllMotionLeases()
      cancelAllTimers()
      activityPort.stopUpdates()
      removeActiveStationaryRegionIfPresent()
      if isSlcActive {
        isSlcActive = false
        locationPort.stopSignificantLocationChanges()
      }
      onStopPreventSuspendAndHeartbeat?()
      return
    }

    if motion.trackingMode == .location {
      if motionCfg.useSignificantChangesOnly {
        releaseAllMotionLeases()
        startSlcIfAllowed()
      } else if motion.isMoving {
        startOrUpdateContinuousStream(holdRegularDelivery: false, config: config)
        let stopOnTerminate = configBool(config, key: "app.stopOnTerminate", default: true)
        if !stopOnTerminate && locationPort.authorizationLevel == .always {
          // Phase 6 §6.3: keep SLC active while moving with Always access to survive kills.
          startSlcIfAllowed()
        } else if isSlcActive {
          isSlcActive = false
          locationPort.stopSignificantLocationChanges()
        }
        if !configBool(config, key: "activity.disableMotionActivityUpdates", default: false) {
          startMotionRecognition()
        }
      } else {
        releaseContinuousAndLowPrecisionLeases()
        if !configBool(config, key: "activity.disableMotionActivityUpdates", default: false) {
          startMotionRecognition()
        }
        ensureStationaryRegionActive(motionState: motion, config: config)
        // Start preventSuspend if launched directly into background while stationary.
        onStartPreventSuspendAndHeartbeat?()
      }
    }
  }

  /// Called when `CLLocationManagerDelegate.locationManagerDidPauseLocationUpdates(_:)` fires.
  public func handleSystemDidPauseLocationUpdates() {
    guard let runtime else { return }
    Task { @MainActor in
      _ = try? await runtime.submitMotionInput(.systemDidPauseLocationUpdates)
    }
  }

  /// Called when `CLLocationManagerDelegate.locationManager(_:didExitRegion:)` fires for a
  /// WiseTracker stationary region. Seeds the stationary anchor from the exited `CLCircularRegion`
  /// when `stationaryAnchor` was lost across process termination so exit verification can succeed.
  public func handleStationaryRegionExit(
    region: MonitoredRegionSnapshot,
    lastLocation: LocationFix?
  ) {
    guard let runtime, StationaryRegionId.isOwnedStationary(region.identifier) else { return }
    let isCurrent = (activeStationaryRegionId == nil) || (activeStationaryRegionId == region.identifier)
    if isCurrent && runtime.currentMotionState.stationaryAnchor == nil {
      runtime.seedStationaryAnchorIfMissing(
        MotionAnchor(
          latitude: region.latitude,
          longitude: region.longitude,
          accuracy: 0.0
        )
      )
    }
    // `lastLocation` is the monitoring manager's last fix, of unknown age. Core Location reports a region exit once, so
    // a stale fix inside the region must not dismiss it: only a fix clearly outside is used, otherwise a fresh one is asked.
    let radius = MotionEvaluators.effectiveStationaryRadius(config: MotionConfig.from(config: runtime.currentConfig))
    let anchor = lastLocation.map { MotionAnchor.from(fix: $0) }.flatMap { candidate -> MotionAnchor? in
      let verdict = MotionEvaluators.evaluateStationaryExit(
        anchor: runtime.currentMotionState.stationaryAnchor, location: candidate, radiusMeters: radius)
      return verdict == .outside ? candidate : nil
    }
    let lastFixUse = lastLocation == nil ? "none" : (anchor == nil ? "ignored" : "used")
    EngineLog.info("region", "exit event current=\(isCurrent) lastFix=\(lastFixUse)")
    Task { @MainActor in
      _ = try? await runtime.submitMotionInput(.stationaryExit(location: anchor, isCurrentRegion: isCurrent))
    }
  }

  /// Convenience overload when only the region identifier is available.
  public func handleStationaryRegionExit(identifier: String, lastLocation: LocationFix?) {
    handleStationaryRegionExit(
      region: MonitoredRegionSnapshot(
        identifier: identifier,
        latitude: 0,
        longitude: 0,
        radiusMeters: MotionEvaluators.iosMinStationaryRadiusMeters
      ),
      lastLocation: lastLocation
    )
  }

  /// Called when `monitoringManager` delivers a Significant Location Change fix.
  public func handleSignificantLocationUpdate(_ fixes: [LocationFix]) {
    guard let runtime else { return }
    Task { @MainActor in
      // The runtime picks the route on its queue: in geofences-only mode these fixes only wake the geofence side.
      for fix in fixes where fix.isValid { try? await runtime.processSignificantChangeFix(fix) }
    }
  }

  // MARK: - Private effect execution

  private func executeOne(
    _ effect: MotionEffect,
    motionState: MotionState,
    config: NormalizedConfig
  ) {
    switch effect {
    case .emitEnabledChange, .emitActivityChange, .recordTransitionFix, .emitProviderChange:
      // Handled directly by TrackingRuntimeCore before invoking onMotionEffects.
      break

    case .startMotionRecognition:
      if !configBool(config, key: "activity.disableMotionActivityUpdates", default: false) {
        startMotionRecognition()
      }

    case .stopMotionRecognition:
      activityPort.stopUpdates()

    case .startTrackingStream(let holdRegularDelivery):
      applyPausesSetting(config: config)
      // Acquire before release so the stream never stops in between (see .applyTrackingConfig).
      startOrUpdateContinuousStream(holdRegularDelivery: holdRegularDelivery, config: config)
      releaseLowPrecisionLease()
      releaseSettlementLease()
      if !configBool(config, key: "app.stopOnTerminate", default: true)
        && locationPort.authorizationLevel == .always
      {
        // Keep SLC active while moving to survive OS kills when stopOnTerminate is false.
        startSlcIfAllowed()
      }

    case .releaseHeldDelivery:
      isHoldingRegularDelivery = false

    case .applyTrackingConfig:
      applyPausesSetting(config: config)
      // When stopTimeout is cancelled (resumeTracking), switch back from low-precision to
      // continuous tracking immediately so fixes resume being emitted, persisted, and metered.
      if isLowPrecisionActive || motionState.phase == .tracking {
        // Start the tracking lease before releasing the low-precision one: iOS may not let a
        // backgrounded app restart updates it stopped, and would suspend it (2026-12-14 walk).
        startOrUpdateContinuousStream(holdRegularDelivery: false, config: config)
        releaseLowPrecisionLease()
      } else if isContinuousStreamActive {
        startOrUpdateContinuousStream(holdRegularDelivery: isHoldingRegularDelivery, config: config)
      }

    case .keepUpdatesAtLowPrecision:
      // Phase 2 & spec §3.3: keep low-precision updates on during stopTimeout so WhenInUse
      // apps are not suspended mid-trip.
      // Acquire before release so the stream never stops in between (see .applyTrackingConfig).
      acquireLowPrecisionLease()
      releaseContinuousLease()

    case .keepAliveForSettlement:
      acquireSettlementLease()

    case .stopTrackingStreamIfNoOtherClients:
      releaseAllMotionLeases()
      if !motionState.enabled {
        cancelAllTimers()
        removeActiveStationaryRegionIfPresent()
      }

    case .requestTransitionFix(let transitionId):
      requestSingleFix(transitionId: transitionId, isExitVerification: false)

    case .cancelTransitionFix:
      cancelTransitionFix()

    case .requestExitVerificationFix(let transitionId):
      requestSingleFix(transitionId: transitionId, isExitVerification: true)

    case .armStationaryRegion(let transitionId, let anchor, let radiusMeters):
      armStationaryRegionGuarded(
        transitionId: transitionId,
        anchor: anchor,
        radiusMeters: radiusMeters
      )

    case .removeStationaryRegion(let cutoffTid):
      if let activeId = activeStationaryRegionId,
        let activeTid = activeStationaryTransitionId,
        activeTid < cutoffTid
      {
        locationPort.removeStationaryRegion(identifier: activeId)
        activeStationaryRegionId = nil
        activeStationaryTransitionId = nil
        onActiveStationaryRegionChanged?(nil)
      }

    case .ensureStationaryRegionActive:
      ensureStationaryRegionActive(motionState: motionState, config: config)

    case .retryStationaryAnchor(let transitionId, let keepWakeSource):
      if keepWakeSource && locationPort.authorizationLevel == .always {
        startSlcIfAllowed()
      }
      retryAnchorTimer?.cancel()
      retryAnchorTimer = timerScheduler.schedule(delayMs: retryAnchorDelayMs) { [weak self] in
        guard let self else { return }
        self.retryAnchorTimer = nil
        guard let runtime = self.runtime,
          runtime.currentMotionState.transitionId == transitionId,
          runtime.currentMotionState.enabled
        else { return }
        self.requestSingleFix(transitionId: transitionId, isExitVerification: false)
      }

    case .scheduleStopDelay(let token, let delayMs):
      stopTimer?.cancel()
      stopTimer = timerScheduler.schedule(delayMs: max(0, delayMs)) { [weak self] in
        guard let self, let runtime = self.runtime else { return }
        self.stopTimer = nil
        Task { @MainActor in
          _ = try? await runtime.submitMotionInput(.stopDelayFired(token: token))
        }
      }

    case .scheduleStopTimeout(let token, let delayMs):
      stopTimer?.cancel()
      stopTimer = timerScheduler.schedule(delayMs: max(0, delayMs)) { [weak self] in
        guard let self, let runtime = self.runtime else { return }
        self.stopTimer = nil
        Task { @MainActor in
          _ = try? await runtime.submitMotionInput(.stopTimeoutFired(token: token))
        }
      }

    case .cancelStopTimer:
      stopTimer?.cancel()
      stopTimer = nil

    case .scheduleMotionTriggerDelay(let token, let delayMs):
      motionTriggerDelayTimer?.cancel()
      motionTriggerDelayTimer = timerScheduler.schedule(delayMs: max(0, delayMs)) { [weak self] in
        guard let self, let runtime = self.runtime else { return }
        self.motionTriggerDelayTimer = nil
        Task { @MainActor in
          _ = try? await runtime.submitMotionInput(.motionTriggerDelayFired(token: token))
        }
      }

    case .cancelMotionTriggerDelay:
      motionTriggerDelayTimer?.cancel()
      motionTriggerDelayTimer = nil

    case .scheduleElapsedLimit(let token, let delayMs):
      elapsedLimitTimer?.cancel()
      elapsedLimitTimer = timerScheduler.schedule(delayMs: max(0, delayMs)) { [weak self] in
        guard let self, let runtime = self.runtime else { return }
        self.elapsedLimitTimer = nil
        Task { @MainActor in
          _ = try? await runtime.submitMotionInput(.elapsedLimitFired(token: token))
        }
      }

    case .cancelElapsedLimit:
      elapsedLimitTimer?.cancel()
      elapsedLimitTimer = nil

    case .startSignificantChanges:
      startSlcIfAllowed()

    case .stopSignificantChanges(let keepForScheduler):
      if !keepForScheduler {
        isSlcActive = false
        locationPort.stopSignificantLocationChanges()
      }

    case .startPreventSuspendAndHeartbeat:
      onStartPreventSuspendAndHeartbeat?()

    case .stopPreventSuspendAndHeartbeat:
      onStopPreventSuspendAndHeartbeat?()

    case .requestForegroundService, .stopForegroundServiceIfNotSticky:
      // Android-only effects.
      break

    case .ensureDepartureWakeSources:
      if !configBool(config, key: "activity.disableMotionActivityUpdates", default: false) {
        startMotionRecognition()
      }
      ensureStationaryRegionActive(motionState: motionState, config: config)

    case .restoreGeofencesOnly, .stopGeofencesAndResetEntryState:
      // Geofence reconciler arrives in Milestone 10.
      break
    }
  }

  private func armStationaryRegionGuarded(
    transitionId: Int64,
    anchor: MotionAnchor,
    radiusMeters: Double
  ) {
    let clampedRadius = max(MotionEvaluators.iosMinStationaryRadiusMeters, radiusMeters)
    let newId = StationaryRegionId.make(transitionId: transitionId)
    let previousId = activeStationaryRegionId

    armRegionTimer?.cancel()
    var settled = false
    EngineLog.info(
      "region",
      "arm tid=\(transitionId) radius=\(EngineLogLines.metres(clampedRadius)) rearm=\(previousId != nil)")

    func finishArm(success: Bool) {
      guard !settled else { return }
      settled = true
      self.armRegionTimer?.cancel()
      self.armRegionTimer = nil

      // Guard against stale completion after a newer transition already started!
      if let runtime = self.runtime,
        runtime.currentMotionState.transitionId != transitionId
      {
        EngineLog.info("region", "arm stale tid=\(transitionId) success=\(success)")
        if success {
          self.locationPort.removeStationaryRegion(identifier: newId)
        }
        return
      }

      if success {
        EngineLog.info("region", "armed tid=\(transitionId)")
        self.activeStationaryRegionId = newId
        self.activeStationaryTransitionId = transitionId
        self.onActiveStationaryRegionChanged?(newId)
        // Confirm new monitoring BEFORE removing old stationary region.
        if let old = previousId, old != newId {
          self.locationPort.removeStationaryRegion(identifier: old)
        }
        self.releaseSettlementLease()
      } else {
        EngineLog.warning("region", "arm failed tid=\(transitionId)")
        // Release settlement keepalive on failure/timeout so GPS doesn't drain indefinitely.
        self.releaseSettlementLease()
        // A failed re-arm at a wake fix (already stationary): the old region is anchored elsewhere and the reducer
        // has moved on, so do not keep holding it as "active" - that would stop ensureStationaryRegionActive retrying.
        if self.runtime?.currentMotionState.phase == .stationary {
          self.removeActiveStationaryRegionIfPresent()
        }
      }

      Task { @MainActor [weak self] in
        guard let self, let runtime = self.runtime else { return }
        _ = try? await runtime.submitMotionInput(
          .stationaryRegionArmed(
            transitionId: transitionId,
            success: success,
            anchor: success ? anchor : nil
          )
        )
      }
    }

    let timer = timerScheduler.schedule(delayMs: armRegionTimeoutMs) {
      finishArm(success: false)
    }
    armRegionTimer = timer

    locationPort.armStationaryRegion(
      identifier: newId,
      anchor: anchor,
      radiusMeters: clampedRadius
    ) { success in
      finishArm(success: success)
    }
  }

  private func removeActiveStationaryRegionIfPresent() {
    if let activeId = activeStationaryRegionId {
      activeStationaryRegionId = nil
      activeStationaryTransitionId = nil
      locationPort.removeStationaryRegion(identifier: activeId)
      onActiveStationaryRegionChanged?(nil)
    }
  }

  private func startMotionRecognition() {
    activityPort.startUpdates { [weak self] activity in
      guard let self, let runtime = self.runtime else { return }
      Task { @MainActor in
        _ = try? await runtime.submitMotionInput(.activityUpdate(activity))
      }
    }
  }

  private func applyPausesSetting(config: NormalizedConfig) {
    let pauses = configBool(config, key: "geolocation.pausesLocationUpdatesAutomatically", default: true)
    let disableStop = configBool(config, key: "activity.disableStopDetection", default: false)
    // Only let Core Location pause automatically when disableStopDetection is true and pauses != false.
    locationPort.setPausesLocationUpdatesAutomatically(pauses && disableStop)
  }

  private func startOrUpdateContinuousStream(holdRegularDelivery: Bool, config: NormalizedConfig) {
    isHoldingRegularDelivery = holdRegularDelivery
    let accuracy = DesiredAccuracy.fromPluginValue(config.value(at: "geolocation.desiredAccuracy"))
    let distanceFilter = runtime?.activeDistanceFilterMeters ?? 10.0
    let settings = LocationStreamSettings(
      accuracy: accuracy,
      distanceFilterMeters: distanceFilter,
      intervalMs: nil,
      fastestIntervalMs: -1,
      deferTimeMs: 0,
      allowsBackgroundUpdates: locationPort.hasBackgroundLocationMode,
      allowIdenticalLocations: false
    )

    if let existing = trackingLeaseId {
      locationHub.update(existing, settings: settings)
    } else {
      let lease = locationHub.acquire(
        owner: "motion-tracking",
        settings: settings,
        onLocation: { [weak self] fix in
          guard let self, let runtime = self.runtime else { return }
          if self.isHoldingRegularDelivery {
            return
          }
          Task { @MainActor in
            _ = try? await runtime.processTrackingFix(fix)
          }
        },
        onError: { _ in }
      )
      trackingLeaseId = lease.leaseId
    }
    isContinuousStreamActive = true
  }

  private func acquireLowPrecisionLease() {
    isLowPrecisionActive = true
    guard lowPrecisionLeaseId == nil else { return }
    let lease = locationHub.acquire(
      owner: "motion-stop-timeout-low-precision",
      settings: LocationStreamSettings(
        // Fine fixes: leaving the stop needs a fix further than the stationary radius plus its accuracy from the stop,
        // so 100 m fixes missed a short walk (2026-12-15). Battery cost only lasts until the stop timeout.
        accuracy: .high,
        distanceFilterMeters: 0,
        intervalMs: nil,
        fastestIntervalMs: -1,
        deferTimeMs: 0,
        allowsBackgroundUpdates: locationPort.hasBackgroundLocationMode,
        allowIdenticalLocations: true
      ),
      onLocation: { [weak self] fix in
        guard let self, let runtime = self.runtime else { return }
        Task { @MainActor in
          // Feed raw displacement to motion detection so movement cancels stopTimeout.
          _ = try? await runtime.submitMotionInput(.streamLocation(MotionAnchor.from(fix: fix)))
        }
      },
      onError: { _ in }
    )
    lowPrecisionLeaseId = lease.leaseId
  }

  private func acquireSettlementLease() {
    guard settlementLeaseId == nil else { return }
    let lease = locationHub.acquire(
      owner: "motion-settlement-keepalive",
      settings: LocationStreamSettings(
        accuracy: .low,
        distanceFilterMeters: 0,
        intervalMs: nil,
        fastestIntervalMs: -1,
        deferTimeMs: 0,
        allowsBackgroundUpdates: locationPort.hasBackgroundLocationMode,
        allowIdenticalLocations: true
      ),
      onLocation: { _ in },
      onError: { _ in }
    )
    settlementLeaseId = lease.leaseId
  }

  private func releaseContinuousLease() {
    if let lid = trackingLeaseId {
      trackingLeaseId = nil
      locationHub.release(lid)
    }
    isContinuousStreamActive = false
    isHoldingRegularDelivery = false
  }

  private func releaseLowPrecisionLease() {
    if let lid = lowPrecisionLeaseId {
      lowPrecisionLeaseId = nil
      locationHub.release(lid)
    }
    isLowPrecisionActive = false
  }

  private func releaseSettlementLease() {
    if let lid = settlementLeaseId {
      settlementLeaseId = nil
      locationHub.release(lid)
    }
  }

  private func releaseContinuousAndLowPrecisionLeases() {
    releaseContinuousLease()
    releaseLowPrecisionLease()
  }

  private func releaseAllMotionLeases() {
    releaseContinuousLease()
    releaseLowPrecisionLease()
    releaseSettlementLease()
    cancelTransitionFix()
    cancelExitVerificationFix()
  }

  private func cancelAllTimers() {
    stopTimer?.cancel()
    stopTimer = nil
    motionTriggerDelayTimer?.cancel()
    motionTriggerDelayTimer = nil
    elapsedLimitTimer?.cancel()
    elapsedLimitTimer = nil
    retryAnchorTimer?.cancel()
    retryAnchorTimer = nil
    armRegionTimer?.cancel()
    armRegionTimer = nil
  }

  private func requestSingleFix(transitionId: Int64, isExitVerification: Bool) {
    if isExitVerification {
      cancelExitVerificationFix()
      exitVerifyActiveId = transitionId
    } else {
      cancelTransitionFix()
      transitionFixActiveId = transitionId
    }

    let request = SingleFixRequest.start(
      hub: locationHub,
      owner: isExitVerification ? "motion-exit-verify-\(transitionId)" : "motion-transition-\(transitionId)",
      settings: SingleFixRequest.settings(allowsBackground: locationPort.hasBackgroundLocationMode),
      timer: timerScheduler,
      timeoutMs: transitionFixTimeoutMs,
      targetAccuracyM: Self.transitionFixTargetAccuracyMeters,
      nowMs: wallClockMs
    ) { [weak self] fix in
      guard let self else { return }
      if isExitVerification {
        self.cancelExitVerificationFix()
      } else {
        self.cancelTransitionFix()
      }
      let anchor = fix.map { MotionAnchor.from(fix: $0) }
      Task { @MainActor [weak self] in
        guard let self, let runtime = self.runtime else { return }
        if isExitVerification {
          _ = try? await runtime.submitMotionInput(
            .exitVerificationFixResult(transitionId: transitionId, fix: anchor)
          )
        } else {
          _ = try? await runtime.submitMotionInput(
            .transitionFixResult(transitionId: transitionId, fix: anchor)
          )
        }
      }
    }

    if !request.isFinished {
      if isExitVerification {
        exitVerifyRequest = request
      } else {
        transitionFixRequest = request
      }
    }
  }

  private func cancelTransitionFix() {
    transitionFixActiveId = nil
    transitionFixRequest?.cancel()
    transitionFixRequest = nil
  }

  private func cancelExitVerificationFix() {
    exitVerifyActiveId = nil
    exitVerifyRequest?.cancel()
    exitVerifyRequest = nil
  }

  private func ensureStationaryRegionActive(motionState: MotionState, config: NormalizedConfig) {
    guard activeStationaryRegionId == nil else { return }
    guard let anchor = motionState.stationaryAnchor ?? motionState.lastValidLocation else { return }
    let motionCfg = MotionConfig.from(config: config)
    let radius = MotionEvaluators.effectiveStationaryRadius(config: motionCfg)
    let expectedTid = motionState.transitionId
    let regionId = StationaryRegionId.make(transitionId: expectedTid)
    EngineLog.info("region", "ensure tid=\(expectedTid) radius=\(EngineLogLines.metres(radius))")
    locationPort.armStationaryRegion(identifier: regionId, anchor: anchor, radiusMeters: radius) { [weak self] ok in
      guard let self else { return }
      guard ok else {
        EngineLog.warning("region", "ensure failed tid=\(expectedTid)")
        return
      }
      // Guard against stale completion if state transitioned while arming.
      if let runtime = self.runtime,
        runtime.currentMotionState.transitionId != expectedTid
          || !runtime.currentMotionState.enabled
          || runtime.currentMotionState.isMoving
      {
        self.locationPort.removeStationaryRegion(identifier: regionId)
        return
      }
      self.activeStationaryRegionId = regionId
      self.activeStationaryTransitionId = expectedTid
      self.onActiveStationaryRegionChanged?(regionId)
    }
  }

  private func startSlcIfAllowed() {
    guard !isSlcActive else { return }
    isSlcActive = true
    locationPort.startSignificantLocationChanges()
  }

  private func configBool(_ config: NormalizedConfig, key: String, default def: Bool) -> Bool {
    if case .bool(let b) = config.value(at: key) { return b }
    return def
  }
}
