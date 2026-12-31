import Foundation

/// Shared native runtime host wired across `WiseTrackerAppDelegateSubscriber` (early launch)
/// and `WiseTrackerModule` (JS bridge). Native state outlives JS reloads.
@MainActor
public enum RuntimeHost {
  public static let locationProvider = IOSLocationProvider()

  public static let locationHub: LocationHub = {
    let hub = LocationHub(provider: locationProvider)
    locationProvider.hub = hub
    return hub
  }()

  public static let activityAdapter = IOSMotionActivityAdapter()
  public static let backgroundTaskAdapter = UIKitBackgroundTaskAdapter()
  public static let backgroundFetchAdapter = IOSBackgroundFetchAdapter()
  public static let appStateAdapter = UIKitAppStateAdapter()
  public static let bootStore = UserDefaultsBootStore()
  public static let lifecycleObserver = IOSNotificationLifecycleObserver()

  public static let shared: TrackingRuntimeCore = {
    _ = NativeStores.engineLogger
    let configStore = NativeStores.directory.map { EncryptedConfigStore(directory: $0) }
    // Every stored row asks the sync worker for a check (new record, or motionchange that bypasses the threshold).
    let trackingStore = NativeStores.trackingDb.map {
      NotifyingLocationStore(inner: $0) { trigger in SyncRuntime.request(trigger) }
    }
    return TrackingRuntimeCore(
      platform: .ios,
      configStore: configStore,
      locationHub: locationHub,
      locationStore: trackingStore,
      clock: MonotonicClock(),
      bootIdProvider: { Self.currentBootId() },
      diag: Diag.sink
    )
  }()

  public static let motionExecutor: IOSMotionEffectExecutor = {
    let executor = IOSMotionEffectExecutor(
      runtime: shared,
      locationHub: locationHub,
      locationPort: locationProvider,
      activityPort: activityAdapter,
      wallClockMs: { Int64(Date().timeIntervalSince1970 * 1000.0) }
    )
    executor.attach()
    return executor
  }()

  public static let preventSuspendController: PreventSuspendController = {
    PreventSuspendController(
      runtime: shared,
      locationHub: locationHub,
      locationPort: locationProvider,
      backgroundTaskPort: backgroundTaskAdapter,
      appStatePort: appStateAdapter,
      recoverWithRegionMonitoring: {
        motionExecutor.execute(
          effects: [.ensureStationaryRegionActive],
          motionState: shared.currentMotionState,
          config: shared.currentConfig
        )
      }
    )
  }()

  public static let backgroundFetchCoordinator: IOSBackgroundFetchCoordinator = {
    IOSBackgroundFetchCoordinator(
      runtime: shared,
      backgroundFetchPort: backgroundFetchAdapter,
      onRestore: {
        await survivalCoordinator.performRestore(entryReason: .backgroundFetch)
      },
      onAuditPosition: {
        if let state = try? await shared.getState(), state.enabled {
          motionExecutor.reconcile(state: state)
        }
      },
      onAutoSync: {
        await SyncRuntime.host?.requestAndWait(.backgroundFetch)
      }
    )
  }()

  public static let survivalCoordinator: IOSSurvivalCoordinator = {
    let coordinator = IOSSurvivalCoordinator(
      runtime: shared,
      locationPort: locationProvider,
      backgroundTaskPort: backgroundTaskAdapter,
      backgroundFetchPort: backgroundFetchAdapter,
      appStatePort: appStateAdapter,
      bootStore: bootStore,
      bootIdProvider: { Self.currentBootId() },
      motionPermissionProvider: { activityAdapter.isAuthorized }
    )

    // Wire cross-component callbacks once.
    _ = motionExecutor
    _ = preventSuspendController
    _ = backgroundFetchCoordinator

    preventSuspendController.onHeartbeat = {
      SyncRuntime.request(.heartbeat)
    }
    motionExecutor.onActiveStationaryRegionChanged = { regionId in
      coordinator.setActiveStationaryRegionId(regionId)
    }
    motionExecutor.onStartPreventSuspendAndHeartbeat = {
      preventSuspendController.startIfNeeded()
    }
    motionExecutor.onStopPreventSuspendAndHeartbeat = {
      preventSuspendController.stop()
    }
    motionExecutor.onMotionStateWillApply = { motion, config in
      preventSuspendController.syncKeepAlive(motion: motion, config: config)
    }

    locationProvider.onSystemDidPauseLocationUpdates = {
      motionExecutor.handleSystemDidPauseLocationUpdates()
    }
    locationProvider.onDidExitStationaryRegion = { region, lastFix in
      motionExecutor.handleStationaryRegionExit(region: region, lastLocation: lastFix)
    }
    locationProvider.onSignificantLocationUpdate = { fixes in
      motionExecutor.handleSignificantLocationUpdate(fixes)
    }
    locationProvider.onAuthorizationChanged = { auth in
      shared.setMotionEnvironment(
        MotionEnvironment(
          authorization: auth,
          isForeground: !appStateAdapter.isBackground,
          motionPermissionGranted: activityAdapter.isAuthorized,
          nowElapsedMs: 0,
          bootId: Self.currentBootId()
        )
      )
      if auth == .denied && shared.currentMotionState.enabled {
        Task { @MainActor in
          _ = try? await shared.submitMotionInput(.permissionRevoked)
        }
      }
    }

    coordinator.onReconcileActiveTracking = { state in
      motionExecutor.reconcile(state: state)
    }
    coordinator.onPrepareForSuspension = {
      if shared.currentMotionState.enabled && !shared.currentMotionState.isMoving {
        motionExecutor.execute(
          effects: [.ensureStationaryRegionActive],
          motionState: shared.currentMotionState,
          config: shared.currentConfig
        )
        preventSuspendController.startIfNeeded()
      }
    }
    coordinator.onEnterForeground = {
      preventSuspendController.stop()
      preventSuspendController.syncKeepAlive(motion: shared.currentMotionState, config: shared.currentConfig)
    }
    coordinator.onRestoreFinished = {
      preventSuspendController.syncKeepAlive(motion: shared.currentMotionState, config: shared.currentConfig)
      SyncRuntime.request(.boot)
    }
    coordinator.onBackgroundFetchTask = { task in
      backgroundFetchCoordinator.handle(task)
    }

    return coordinator
  }()

  public static func startLifecycleObservers() {
    // Geofence hooks first, so the restore and ready that follow force the first evaluation (slice 10.1c).
    if let db = NativeStores.trackingDb {
      IOSGeofenceHost.install(runtime: shared, provider: locationProvider, db: db)
    }
    _ = SyncRuntime.host  // recovers stale claims, starts the path monitor and the app resume/pause triggers
    lifecycleObserver.start(coordinator: survivalCoordinator)
  }

  public nonisolated static func currentBootId() -> String {
    var tv = timeval()
    var size = MemoryLayout<timeval>.stride
    var mib: [Int32] = [CTL_KERN, KERN_BOOTTIME]
    if sysctl(&mib, 2, &tv, &size, nil, 0) == 0 {
      return "\(tv.tv_sec)"
    }
    return "process-boot"
  }
}
