import Foundation

/// Generation-guarded `preventSuspend` background-task renewal + `heartbeatInterval` controller
/// (Milestone 6, Slice 6.3; Phase 6 §6.3).
/// - Starts renewal at 10 s remaining (avoiding iOS 26 5 s clash with expiration handler).
/// - Ignores brief "unlimited" (`>= .greatestFiniteMagnitude / 2`) readings by re-checking in 1 s.
/// - Uses a transient low-precision `LocationHub` lease to renew its private background task
///   without disturbing other clients or letting stationary `motionchange` end its task.
@MainActor
public final class PreventSuspendController {
  public nonisolated static let renewalThresholdSeconds: Double = 10.0
  public nonisolated static let unlimitedRecheckMs: Int64 = 1_000
  public nonisolated static let defaultLeaseStartTimeoutMs: Int64 = 5_000
  /// A fix worse than this is not used as the anchor of a relaunched still phone.
  public nonisolated static let maxSeedAccuracyMeters: Double = 100.0

  private weak var runtime: TrackingRuntimeCore?
  private let locationHub: LocationHub
  private let locationPort: IOSLocationSurvivalPort
  private let backgroundTaskPort: IOSBackgroundTaskPort
  private let appStatePort: IOSAppStatePort
  private let timerScheduler: LocationTimerScheduler
  private let leaseStartTimeoutMs: Int64
  private let recoverWithRegionMonitoring: @MainActor () -> Void

  private var currentTaskId: Int?
  private var generation = UUID()
  private var renewalTimer: CancellableTimer?
  private var heartbeatTimer: CancellableTimer?
  /// Called after every `heartbeat` event (a sync trigger, slice 8.2).
  public var onHeartbeat: (@MainActor () -> Void)?
  private var activeRenewalLeaseId: String?
  private var activeRenewalTimeoutTimer: CancellableTimer?
  /// A low-accuracy stream held while still with `preventSuspend` (see `syncKeepAlive`). iOS 27 keeps the app running in the
  /// background only if a stream is already running when it leaves the screen (iPhone 13 Pro, 2026-12-15).
  private var keepAliveLeaseId: String?
  private var lastDepartureSkipReason: String?

  public var isActive: Bool {
    currentTaskId != nil
  }

  public init(
    runtime: TrackingRuntimeCore,
    locationHub: LocationHub,
    locationPort: IOSLocationSurvivalPort,
    backgroundTaskPort: IOSBackgroundTaskPort,
    appStatePort: IOSAppStatePort,
    timerScheduler: LocationTimerScheduler? = nil,
    leaseStartTimeoutMs: Int64 = PreventSuspendController.defaultLeaseStartTimeoutMs,
    recoverWithRegionMonitoring: @escaping @MainActor () -> Void
  ) {
    self.runtime = runtime
    self.locationHub = locationHub
    self.locationPort = locationPort
    self.backgroundTaskPort = backgroundTaskPort
    self.appStatePort = appStatePort
    self.timerScheduler = timerScheduler ?? DefaultLocationTimerScheduler()
    self.leaseStartTimeoutMs = leaseStartTimeoutMs
    self.recoverWithRegionMonitoring = recoverWithRegionMonitoring
  }

  public func startIfNeeded() {
    guard shouldContinue else {
      stop()
      return
    }
    guard currentTaskId == nil else { return }
    let gen = UUID()
    generation = gen
    guard let taskId = beginTask(gen) else {
      recoverWithRegionMonitoring()
      stop()
      return
    }
    currentTaskId = taskId
    EngineLog.info("preventSuspend", "start")
    scheduleCheck(gen)
    scheduleHeartbeat(gen)
  }

  public func stop() {
    generation = UUID()
    renewalTimer?.cancel()
    renewalTimer = nil
    heartbeatTimer?.cancel()
    heartbeatTimer = nil
    cancelActiveRenewalLease()
    if let tid = currentTaskId {
      currentTaskId = nil
      backgroundTaskPort.endTask(tid)
    }
  }

  /// Holds the keep-alive stream while tracking is on, not moving, and `preventSuspend` applies, whether the app is on
  /// screen or not. Called before each motion state's effects run, so the tracking stream it replaces is still running when it
  /// is acquired and the OS stream never stops (a stopped stream cannot be restarted in the background).
  public func syncKeepAlive(motion: MotionState, config: NormalizedConfig) {
    let wanted = motion.enabled && !motion.isMoving && MotionConfig.from(config: config).effectivePreventSuspend
    if wanted, keepAliveLeaseId == nil {
      keepAliveLeaseId = locationHub.acquire(
        owner: "prevent-suspend-keepalive",
        settings: LocationStreamSettings(
          accuracy: .low,
          distanceFilterMeters: 0,
          intervalMs: nil,
          fastestIntervalMs: -1,
          deferTimeMs: 0,
          allowsBackgroundUpdates: true,
          allowIdenticalLocations: true
        ),
        onLocation: { [weak self] fix in self?.checkDeparture(with: fix) },
        onError: { _ in }
      ).leaseId
      EngineLog.info("preventSuspend", "keep-alive stream on")
    } else if !wanted, let lid = keepAliveLeaseId {
      keepAliveLeaseId = nil
      locationHub.release(lid)
      EngineLog.info("preventSuspend", "keep-alive stream off")
    }
  }

  private var shouldContinue: Bool {
    guard let runtime else { return false }
    let motion = runtime.currentMotionState
    let config = runtime.currentConfig
    let motionCfg = MotionConfig.from(config: config)
    return motionCfg.effectivePreventSuspend
      && motionCfg.heartbeatIntervalSeconds > 0
      && motion.enabled
      && !motion.isMoving
      && motionCfg.pausesLocationUpdatesAutomatically
      && appStatePort.isBackground
      && locationPort.hasBackgroundLocationMode
      && locationPort.authorizationLevel == .always
  }

  private func beginTask(_ gen: UUID) -> Int? {
    var assignedId: Int? = nil
    assignedId = backgroundTaskPort.beginTask(name: "preventSuspend") { [weak self] in
      guard let self, let id = assignedId else { return }
      // Only end if still current (avoid double-ending a task already ended by `stop()`).
      let wasCurrent = (self.generation == gen && self.currentTaskId == id)
      guard wasCurrent else { return }
      self.currentTaskId = nil
      self.backgroundTaskPort.endTask(id)
      EngineLog.warning("preventSuspend", "task expired, falling back to the region wake")
      self.recoverWithRegionMonitoring()
      self.stop()
    }
    return assignedId
  }

  private func scheduleCheck(_ gen: UUID) {
    renewalTimer?.cancel()
    let remaining = backgroundTaskPort.backgroundTimeRemaining
    let delayMs: Int64
    if !remaining.isFinite || remaining >= .greatestFiniteMagnitude / 2.0 {
      delayMs = Self.unlimitedRecheckMs
    } else {
      let secs = max(0.1, remaining - Self.renewalThresholdSeconds)
      delayMs = Int64((secs * 1000.0).rounded())
    }
    renewalTimer = timerScheduler.schedule(delayMs: delayMs) { [weak self] in
      self?.checkOrRenew(gen)
    }
  }

  private func checkOrRenew(_ gen: UUID) {
    guard gen == generation, shouldContinue else {
      if gen == generation { stop() }
      return
    }
    let remaining = backgroundTaskPort.backgroundTimeRemaining
    if !remaining.isFinite || remaining >= .greatestFiniteMagnitude / 2.0
      || remaining > Self.renewalThresholdSeconds
    {
      scheduleCheck(gen)
      return
    }

    cancelActiveRenewalLease()
    var settled = false

    func completeRenewal(started: Bool) {
      guard !settled else { return }
      settled = true
      cancelActiveRenewalLease()
      guard gen == self.generation, self.shouldContinue else {
        if gen == self.generation { self.stop() }
        return
      }
      guard started, let replacement = self.beginTask(gen) else {
        EngineLog.warning("preventSuspend", "renewal failed started=\(started), falling back to the region wake")
        self.recoverWithRegionMonitoring()
        self.stop()
        return
      }
      if let old = self.currentTaskId {
        self.backgroundTaskPort.endTask(old)
      }
      self.currentTaskId = replacement
      EngineLog.debug("preventSuspend", "renewed")
      self.scheduleCheck(gen)
    }

    let lease = locationHub.acquire(
      owner: "prevent-suspend-renew",
      settings: LocationStreamSettings(
        accuracy: .low,
        distanceFilterMeters: 0,
        intervalMs: nil,
        fastestIntervalMs: -1,
        deferTimeMs: 0,
        allowsBackgroundUpdates: true,
        allowIdenticalLocations: true
      ),
      onLocation: { [weak self] fix in
        if !settled { self?.checkDeparture(with: fix) }
        completeRenewal(started: true)
      },
      onError: { _ in
        completeRenewal(started: false)
      }
    )

    // Even when another client keeps the stream running, wait for a fix: a running stream alone does not extend iOS
    // background time, and renewing without one looped every 0.2 s until the task expired (2026-12-15 desk test).
    if !settled {
      activeRenewalLeaseId = lease.leaseId
      activeRenewalTimeoutTimer = timerScheduler.schedule(delayMs: leaseStartTimeoutMs) {
        completeRenewal(started: false)
      }
    } else {
      locationHub.release(lease.leaseId)
    }
  }

  /// The renewal fix is the only look at the position while the phone sits still: when it is further from the anchor than
  /// both the stationary region and its own accuracy, a fresh fix is asked for through the same path a region exit takes
  /// (a clearly outside fix departs, an unclear one re-anchors). The renewal fix itself is never trusted: it can be a
  /// cached one, and a poor one would trip on every renewal.
  private func checkDeparture(with fix: LocationFix) {
    guard let runtime else { return }
    let motion = runtime.currentMotionState
    // A relaunch restores "stationary" from the saved flags without its anchor: the first usable fix becomes it, or no walk
    // could ever be measured (iPhone 13 Pro, 2026-12-15).
    if motion.enabled, !motion.isMoving, motion.phase == .stationary, motion.stationaryAnchor == nil,
      fix.accuracy.isFinite, fix.accuracy >= 0, fix.accuracy <= Self.maxSeedAccuracyMeters
    {
      runtime.seedStationaryAnchorIfMissing(MotionAnchor.from(fix: fix))
      EngineLog.info("preventSuspend", "anchor seeded from a keep-alive fix acc=\(Int(fix.accuracy.rounded()))m")
      return
    }
    guard motion.enabled, !motion.isMoving, motion.phase == .stationary,
      motion.pendingExitVerificationTransitionId == nil, let anchor = motion.stationaryAnchor
    else {
      let reason = "phase=\(motion.phase) moving=\(motion.isMoving) pending=\(motion.pendingExitVerificationTransitionId != nil)"
        + " anchor=\(motion.stationaryAnchor != nil)"
      if reason != lastDepartureSkipReason {
        lastDepartureSkipReason = reason
        EngineLog.debug("preventSuspend", "departure check skipped \(reason)")
      }
      return
    }
    lastDepartureSkipReason = nil
    let radius = MotionEvaluators.effectiveStationaryRadius(config: MotionConfig.from(config: runtime.currentConfig))
    let probe = MotionAnchor.from(fix: fix)
    let dist = haversineMeters(anchor.latitude, anchor.longitude, probe.latitude, probe.longitude)
    let accuracy = probe.accuracy.isFinite ? max(0.0, probe.accuracy) : 0.0
    // The same test the check itself applies (distance less accuracy beyond the radius): a fix only just past the radius
    // would be judged "unclear" and re-anchor there, so a steady walk was re-anchored every few steps and never departed.
    let away = dist - accuracy > radius
    let fields = EngineLogLines.distanceFields(anchor: anchor, fix: probe)
    if away {
      EngineLog.info("preventSuspend", "renewal fix \(fields) check=exit")
      Task { @MainActor in
        _ = try? await runtime.submitMotionInput(.stationaryExit(location: nil, isCurrentRegion: true))
      }
    } else {
      EngineLog.debug("preventSuspend", "renewal fix \(fields) check=none")
    }
  }

  private func scheduleHeartbeat(_ gen: UUID) {
    heartbeatTimer?.cancel()
    guard let runtime else { return }
    let motionCfg = MotionConfig.from(config: runtime.currentConfig)
    guard motionCfg.heartbeatIntervalSeconds > 0 else { return }
    let delayMs = Int64(motionCfg.heartbeatIntervalSeconds) * 1000
    heartbeatTimer = timerScheduler.schedule(delayMs: delayMs) { [weak self] in
      guard let self, gen == self.generation, self.shouldContinue, let runtime = self.runtime else {
        return
      }
      let motion = runtime.currentMotionState
      var locationPayload: RuntimePayload = .null
      if let anchor = motion.lastValidLocation ?? motion.stationaryAnchor {
        locationPayload = .object([
          "coords": .object([
            "latitude": .double(anchor.latitude),
            "longitude": .double(anchor.longitude),
            "accuracy": .double(anchor.accuracy),
          ]),
          "is_moving": .bool(motion.isMoving),
        ])
      }
      runtime.emitEvent(name: "heartbeat", payload: .object(["location": locationPayload]))
      self.onHeartbeat?()
      self.scheduleHeartbeat(gen)
    }
  }

  private func cancelActiveRenewalLease() {
    activeRenewalTimeoutTimer?.cancel()
    activeRenewalTimeoutTimer = nil
    if let lid = activeRenewalLeaseId {
      activeRenewalLeaseId = nil
      locationHub.release(lid)
    }
  }
}

/// Thread-safe one-shot completion guard for `BGAppRefreshTask`.
public final class OneShotBackgroundFetchCompletion: @unchecked Sendable {
  private let lock = NSLock()
  private var completed = false
  private let task: BackgroundFetchTaskHandle

  public init(task: BackgroundFetchTaskHandle) {
    self.task = task
  }

  public func finish(success: Bool) {
    let shouldComplete: Bool = lock.withLock {
      if completed { return false }
      completed = true
      return true
    }
    if shouldComplete {
      task.setTaskCompleted(success: success)
    }
  }
}

/// Coordinates `BGAppRefreshTask` execution with immediate rescheduling and one-shot completion
/// (Milestone 6, Slice 6.3; Phase 6 §6.3).
@MainActor
public final class IOSBackgroundFetchCoordinator {
  private weak var runtime: TrackingRuntimeCore?
  private let backgroundFetchPort: IOSBackgroundFetchPort
  private let onRestore: (@MainActor () async -> Void)?
  private let onAuditPosition: (@MainActor () async -> Void)?
  private let onAutoSync: (@MainActor () async -> Void)?

  public init(
    runtime: TrackingRuntimeCore,
    backgroundFetchPort: IOSBackgroundFetchPort,
    onRestore: (@MainActor () async -> Void)? = nil,
    onAuditPosition: (@MainActor () async -> Void)? = nil,
    onAutoSync: (@MainActor () async -> Void)? = nil
  ) {
    self.runtime = runtime
    self.backgroundFetchPort = backgroundFetchPort
    self.onRestore = onRestore
    self.onAuditPosition = onAuditPosition
    self.onAutoSync = onAutoSync
  }

  public func handle(_ task: BackgroundFetchTaskHandle) {
    // Schedule next refresh BEFORE starting work.
    backgroundFetchPort.scheduleNext(earliestBeginDate: nil)
    let completion = OneShotBackgroundFetchCompletion(task: task)

    let work = Task { @MainActor [weak self] in
      guard let self, let runtime = self.runtime else { return false }
      if let onRestore = self.onRestore {
        await onRestore()
      } else {
        _ = try? await runtime.restore(.backgroundFetch)
      }
      if Task.isCancelled { return false }
      await self.onAuditPosition?()
      if Task.isCancelled { return false }
      await self.onAutoSync?()
      return !Task.isCancelled
    }

    task.setExpirationHandler {
      work.cancel()
      completion.finish(success: false)
    }

    Task {
      let succeeded = await work.value
      completion.finish(success: succeeded)
    }
  }
}
