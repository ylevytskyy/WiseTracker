import Foundation

public struct MonitoredRegionSnapshot: Sendable, Equatable {
  public let identifier: String
  public let latitude: Double
  public let longitude: Double
  public let radiusMeters: Double

  public init(identifier: String, latitude: Double, longitude: Double, radiusMeters: Double) {
    self.identifier = identifier
    self.latitude = latitude
    self.longitude = longitude
    self.radiusMeters = radiusMeters
  }
}

/// Prefix and parser for WiseTracker-owned stationary `CLCircularRegion` identifiers.
/// Format: `wisetracker.stationary.<transitionId>`
public enum StationaryRegionId {
  public static let prefix = "wisetracker.stationary."

  public static func make(transitionId: Int64) -> String {
    "\(prefix)\(transitionId)"
  }

  public static func transitionId(from identifier: String) -> Int64? {
    guard identifier.hasPrefix(prefix) else { return nil }
    return Int64(identifier.dropFirst(prefix.count))
  }

  public static func isOwnedStationary(_ identifier: String) -> Bool {
    identifier.hasPrefix(prefix)
  }
}

public protocol BackgroundFetchTaskHandle: AnyObject, Sendable {
  func setTaskCompleted(success: Bool)
  func setExpirationHandler(_ handler: (@Sendable () -> Void)?)
}

@MainActor
public protocol IOSLocationSurvivalPort: AnyObject {
  var authorizationLevel: LocationAuthLevel { get }
  var hasBackgroundLocationMode: Bool { get }
  func createManagersAndSetDelegates()
  func fetchMonitoredRegionsOffMainThread(
    _ completion: @escaping @MainActor ([MonitoredRegionSnapshot]) -> Void
  )
  func removeStationaryRegion(identifier: String)
  func armStationaryRegion(
    identifier: String,
    anchor: MotionAnchor,
    radiusMeters: Double,
    completion: @escaping @MainActor (Bool) -> Void
  )
  func startSignificantLocationChanges()
  func stopSignificantLocationChanges()
  func setPausesLocationUpdatesAutomatically(_ pauses: Bool)
}

@MainActor
public protocol IOSBackgroundTaskPort: AnyObject {
  var backgroundTimeRemaining: Double { get }
  /// Returns a valid task ID, or `nil` if the OS refused to grant a background task (`.invalid`).
  func beginTask(name: String, expirationHandler: @escaping @MainActor () -> Void) -> Int?
  func endTask(_ taskId: Int)
}

@MainActor
public protocol IOSBackgroundFetchPort: AnyObject {
  var taskIdentifier: String { get }
  @discardableResult
  func registerHandler(_ handler: @escaping @MainActor (BackgroundFetchTaskHandle) -> Void) -> Bool
  func scheduleNext(earliestBeginDate: Date?)
}

@MainActor
public protocol IOSAppStatePort: AnyObject {
  var isBackground: Bool { get }
  var isProtectedDataAvailable: Bool { get }
}

public protocol IOSBootStorePort: AnyObject, Sendable {
  func loadSavedBootId() -> String?
  func saveBootId(_ bootId: String)
}

/// Platform-neutral iOS survival & lifecycle coordinator (Milestone 6, Slice 6.1).
/// Runs early in `didFinishLaunching` without waiting for JS, handles UIScene-safe lifecycle
/// notifications, reboot / `stopOnTerminate` startup policies, and off-main-thread
/// `monitoredRegions` cleanup with transition-ownership checks.
@MainActor
public final class IOSSurvivalCoordinator {
  /// Tolerance (seconds) when comparing numeric `KERN_BOOTTIME` values so NTP clock shifts
  /// never trigger a false reboot.
  public nonisolated static let bootTimeShiftToleranceSeconds: Int64 = 60

  /// How long `willTerminate` waits for the log writer.
  static let terminateFlushTimeoutMs = 500

  public let runtime: TrackingRuntimeCore
  public let locationPort: IOSLocationSurvivalPort
  public let backgroundTaskPort: IOSBackgroundTaskPort
  public let backgroundFetchPort: IOSBackgroundFetchPort
  public let appStatePort: IOSAppStatePort
  public let bootStore: IOSBootStorePort
  private let bootIdProvider: @Sendable () -> String
  private let motionPermissionProvider: @MainActor () -> Bool

  public private(set) var didLaunchInBackground: Bool = false
  public private(set) var launchedByLocationKey: Bool = false
  public private(set) var deferredForProtectedData: Bool = false
  public private(set) var pendingBackgroundStopVerification: Bool = false
  private var bgTaskRegistered = false
  private var activeStationaryRegionId: String?

  public var onPrepareForSuspension: (@MainActor () -> Void)?
  public var onReconcileActiveTracking: (@MainActor (RuntimeState) -> Void)?
  public var onEnterForeground: (@MainActor () -> Void)?
  /// Called when a restore that ran (the saved state could be read) has finished, whatever it decided (a sync trigger).
  public var onRestoreFinished: (@MainActor () -> Void)?
  public var onBackgroundFetchTask: (@MainActor (BackgroundFetchTaskHandle) -> Void)?

  public init(
    runtime: TrackingRuntimeCore,
    locationPort: IOSLocationSurvivalPort,
    backgroundTaskPort: IOSBackgroundTaskPort,
    backgroundFetchPort: IOSBackgroundFetchPort,
    appStatePort: IOSAppStatePort,
    bootStore: IOSBootStorePort,
    bootIdProvider: @escaping @Sendable () -> String = { "process-boot" },
    motionPermissionProvider: @escaping @MainActor () -> Bool = { true }
  ) {
    self.runtime = runtime
    self.locationPort = locationPort
    self.backgroundTaskPort = backgroundTaskPort
    self.backgroundFetchPort = backgroundFetchPort
    self.appStatePort = appStatePort
    self.bootStore = bootStore
    self.bootIdProvider = bootIdProvider
    self.motionPermissionProvider = motionPermissionProvider
  }

  public func setActiveStationaryRegionId(_ id: String?) {
    activeStationaryRegionId = id
  }

  /// Called synchronously during `application(_:didFinishLaunchingWithOptions:)`.
  /// Registers `BGTaskScheduler` and creates `CLLocationManager`s + delegates on the main thread
  /// before returning, then runs native `restore` asynchronously under a short background task.
  @discardableResult
  public func didFinishLaunching(
    isBackground: Bool,
    launchedByLocationKey: Bool
  ) -> Task<Void, Never> {
    if !bgTaskRegistered {
      bgTaskRegistered = true
      _ = backgroundFetchPort.registerHandler { [weak self] task in
        guard let self else {
          task.setTaskCompleted(success: false)
          return
        }
        if let handler = self.onBackgroundFetchTask {
          handler(task)
        } else {
          task.setTaskCompleted(success: true)
        }
      }
    }
    locationPort.createManagersAndSetDelegates()

    self.launchedByLocationKey = launchedByLocationKey
    self.didLaunchInBackground = isBackground || launchedByLocationKey
    syncEnvironment(isForeground: !isBackground)

    var taskId: Int? = nil
    taskId = backgroundTaskPort.beginTask(name: "restore") { [weak self] in
      if let id = taskId {
        taskId = nil
        self?.backgroundTaskPort.endTask(id)
      }
    }

    return Task { @MainActor [weak self] in
      guard let self else { return }
      defer {
        if let id = taskId {
          taskId = nil
          self.backgroundTaskPort.endTask(id)
        }
      }
      await self.performRestore(
        entryReason: .appLaunch,
        isBackgroundLaunch: self.didLaunchInBackground,
        launchedByLocationKey: launchedByLocationKey
      )
    }
  }

  /// Idempotent native recovery entry point following Phase 6 §6.2 shared recovery rules.
  public func performRestore(
    entryReason: EntryReason,
    isBackgroundLaunch: Bool = false,
    launchedByLocationKey: Bool = false
  ) async {
    func logRestore(_ outcome: String, rebooted: Bool? = nil, enabled: Bool? = nil) {
      EngineLog.info(
        "lifecycle",
        "restore entry=\(entryReason.rawValue) background=\(isBackgroundLaunch) locationKey=\(launchedByLocationKey)"
          + (rebooted.map { " rebooted=\($0)" } ?? "") + (enabled.map { " enabled=\($0)" } ?? "") + " outcome=\(outcome)")
    }
    // `isProtectedDataAvailable` is false on every locked phone, and a phone in a pocket is locked. The engine's files
    // open after the first unlock since the boot, so what counts is whether the saved state can be read.
    if !appStatePort.isProtectedDataAvailable && !runtime.savedStateIsReadable {
      deferredForProtectedData = true
      logRestore("deferredProtectedData")
      return
    }
    deferredForProtectedData = false
    defer { onRestoreFinished?() }
    syncEnvironment(isForeground: !appStatePort.isBackground)

    let wasLive = runtime.ownsRuntimeFlags
    guard let state = try? await runtime.restore(entryReason) else { return }

    // Phase 6 §6.2 rule 6: if config can't be decrypted, leave stored data and registrations untouched.
    if runtime.lastConfigLoadUnreadable {
      logRestore("configUnreadable")
      return
    }

    let currentBoot = bootIdProvider()
    let savedBoot = bootStore.loadSavedBootId()
    let rebooted = Self.didReboot(savedBootId: savedBoot, currentBootId: currentBoot)

    let startOnBoot = configBool(state.normalizedConfig, key: "app.startOnBoot", default: false)
    let stopOnTerminate = configBool(state.normalizedConfig, key: "app.stopOnTerminate", default: true)

    // Phase 6 §6.3: `applicationState` can be transiently `.background` early in a UIScene
    // foreground launch. Only treat it as a confirmed background launch immediately if
    // `launchedByLocationKey` is set or we entered via `.backgroundFetch`; otherwise defer
    // the stop-on-terminate check until `didEnterBackground` (or clear it in `didBecomeActive`).
    // A background fetch also comes to a process that already runs: that is no relaunch, and it must not stop what the
    // app started there.
    let confirmedBackground =
      launchedByLocationKey || (entryReason == .backgroundFetch && (!wasLive || pendingBackgroundStopVerification))
    if !confirmedBackground && isBackgroundLaunch && stopOnTerminate && !rebooted && state.enabled {
      pendingBackgroundStopVerification = true
    }

    var outcome = "idle"
    defer { logRestore(outcome, rebooted: rebooted, enabled: state.enabled) }
    if rebooted && !startOnBoot {
      outcome = "stoppedAfterReboot"
      pendingBackgroundStopVerification = false
      if state.enabled {
        _ = try? await runtime.stop()
      }
      await cleanupOwnedLeftoversOffMainThread(removeAllExceptActive: false, removeBeforeTransitionId: nil)
      locationPort.stopSignificantLocationChanges()
    } else if confirmedBackground && stopOnTerminate && !rebooted {
      outcome = "stoppedBackgroundLaunch"
      pendingBackgroundStopVerification = false
      if state.enabled {
        _ = try? await runtime.stop()
      }
      await cleanupOwnedLeftoversOffMainThread(removeAllExceptActive: false, removeBeforeTransitionId: nil)
      locationPort.stopSignificantLocationChanges()
    } else if state.enabled {
      outcome = "reconciled"
      onReconcileActiveTracking?(state)
      if state.isMoving {
        // Phase 6 §6.3: after a moving relaunch, remove any old stationary regions from prior
        // processes as soon as tracking resumes.
        await cleanupOwnedLeftoversOffMainThread(removeAllExceptActive: true, removeBeforeTransitionId: nil)
      } else {
        let currentTid = runtime.currentMotionState.transitionId
        await cleanupOwnedLeftoversOffMainThread(removeAllExceptActive: false, removeBeforeTransitionId: currentTid)
      }
    } else {
      await cleanupOwnedLeftoversOffMainThread(removeAllExceptActive: false, removeBeforeTransitionId: nil)
      locationPort.stopSignificantLocationChanges()
    }

    bootStore.saveBootId(currentBoot)
  }

  public func didEnterBackground() {
    EngineLog.info("lifecycle", "didEnterBackground")
    syncEnvironment(isForeground: false)
    if pendingBackgroundStopVerification {
      pendingBackgroundStopVerification = false
      Task { @MainActor [weak self] in
        guard let self else { return }
        if self.runtime.currentMotionState.enabled {
          _ = try? await self.runtime.stop()
        }
        await self.cleanupOwnedLeftoversOffMainThread(removeAllExceptActive: false, removeBeforeTransitionId: nil)
        self.locationPort.stopSignificantLocationChanges()
      }
      return
    }
    onPrepareForSuspension?()
    backgroundFetchPort.scheduleNext(earliestBeginDate: nil)
  }

  public func willEnterForeground() {
    EngineLog.info("lifecycle", "willEnterForeground")
    pendingBackgroundStopVerification = false
    syncEnvironment(isForeground: true)
    onEnterForeground?()
    let currentState = runtime.currentMotionState
    if currentState.enabled {
      Task { @MainActor [weak self] in
        guard let self else { return }
        if let snapshot = try? await self.runtime.getState() {
          self.onReconcileActiveTracking?(snapshot)
        }
      }
    }
  }

  public func didBecomeActive() {
    EngineLog.info("lifecycle", "didBecomeActive")
    // Normal foreground launch confirmed — cancel any deferred background stop check.
    pendingBackgroundStopVerification = false
    didLaunchInBackground = false
    syncEnvironment(isForeground: true)
    if deferredForProtectedData && appStatePort.isProtectedDataAvailable {
      Task { @MainActor [weak self] in
        await self?.performRestore(entryReason: .appLaunch)
      }
    }
  }

  public func protectedDataDidBecomeAvailable() {
    if deferredForProtectedData {
      Task { @MainActor [weak self] in
        await self?.performRestore(entryReason: .appLaunch)
      }
    }
  }

  /// Best-effort termination handler (iOS may never call this).
  public func willTerminate() {
    // The process may end right after this returns: give the log writer a moment to store what is queued.
    defer { EngineLog.current.flush(timeoutMs: Self.terminateFlushTimeoutMs) }
    // Nothing was restored yet: the defaults in memory say nothing about the saved tracking, so its wake sources stay.
    if !runtime.ownsRuntimeFlags {
      EngineLog.info("lifecycle", "willTerminate beforeRestore")
      return
    }
    let config = runtime.currentConfig
    let motion = runtime.currentMotionState
    let stopOnTerminate = configBool(config, key: "app.stopOnTerminate", default: true)
    EngineLog.info("lifecycle", "willTerminate enabled=\(motion.enabled) stopOnTerminate=\(stopOnTerminate)")

    if stopOnTerminate {
      if motion.enabled {
        // Persist stop synchronously before the process exits.
        runtime.stopSynchronouslyForTermination()
      }
      if let activeId = activeStationaryRegionId {
        locationPort.removeStationaryRegion(identifier: activeId)
        activeStationaryRegionId = nil
      }
      locationPort.stopSignificantLocationChanges()
      return
    }

    guard motion.enabled else { return }
    guard locationPort.authorizationLevel == .always else { return }

    locationPort.startSignificantLocationChanges()
    if motion.trackingMode == .location, let anchor = motion.lastValidLocation ?? motion.stationaryAnchor {
      let motionCfg = MotionConfig.from(config: config)
      let radius = MotionEvaluators.effectiveStationaryRadius(config: motionCfg)
      let regionId = StationaryRegionId.make(transitionId: motion.transitionId)
      locationPort.armStationaryRegion(identifier: regionId, anchor: anchor, radiusMeters: radius) { _ in }
    }
  }

  /// Reads `monitoredRegions` off the main thread and removes stale WiseTracker-owned stationary
  /// regions, respecting `transitionId` ownership so a newly armed region is never removed.
  public func cleanupOwnedLeftoversOffMainThread(
    removeAllExceptActive: Bool = false,
    removeBeforeTransitionId: Int64?
  ) async {
    let regions: [MonitoredRegionSnapshot] = await withCheckedContinuation { cont in
      locationPort.fetchMonitoredRegionsOffMainThread { snapshot in
        cont.resume(returning: snapshot)
      }
    }
    let currentMotionTid = runtime.currentMotionState.transitionId
    let activeId = activeStationaryRegionId

    for region in regions {
      guard StationaryRegionId.isOwnedStationary(region.identifier) else { continue }
      if let activeId, region.identifier == activeId, (removeAllExceptActive || removeBeforeTransitionId != nil) {
        continue
      }
      if removeAllExceptActive {
        locationPort.removeStationaryRegion(identifier: region.identifier)
        continue
      }
      if let cutoff = removeBeforeTransitionId {
        let effectiveCutoff = min(cutoff, currentMotionTid)
        if let regionTid = StationaryRegionId.transitionId(from: region.identifier),
          regionTid >= effectiveCutoff
        {
          continue
        }
      } else if runtime.currentMotionState.enabled {
        // State became enabled while off-main-thread read was in flight; re-check ownership.
        if let regionTid = StationaryRegionId.transitionId(from: region.identifier),
          regionTid >= currentMotionTid
        {
          continue
        }
      }
      locationPort.removeStationaryRegion(identifier: region.identifier)
    }
  }

  public nonisolated static func didReboot(savedBootId: String?, currentBootId: String) -> Bool {
    guard let saved = savedBootId else { return false }
    if saved == currentBootId { return false }
    if let savedSec = Int64(saved), let currentSec = Int64(currentBootId) {
      return abs(currentSec - savedSec) > bootTimeShiftToleranceSeconds
    }
    return true
  }

  private func syncEnvironment(isForeground: Bool) {
    runtime.setMotionEnvironment(
      MotionEnvironment(
        authorization: locationPort.authorizationLevel,
        isForeground: isForeground,
        motionPermissionGranted: motionPermissionProvider(),
        nowElapsedMs: 0,
        bootId: bootIdProvider()
      )
    )
  }

  private func configBool(_ config: NormalizedConfig, key: String, default def: Bool) -> Bool {
    if case .bool(let b) = config.value(at: key) { return b }
    return def
  }
}
