import XCTest
@testable import WiseTrackerCore

@MainActor
class FakeIOSLocationSurvivalPort: IOSLocationSurvivalPort {
  var callOrder: [String] = []
  var managersCreatedCount = 0
  var authorizationLevel: LocationAuthLevel = .always
  var hasBackgroundLocationMode: Bool = true
  var monitoredRegions: [MonitoredRegionSnapshot] = []
  var fetchRegionsOffMainThreadCalls = 0
  var removedRegionIds: [String] = []
  var armedRegions: [(id: String, anchor: MotionAnchor, radius: Double)] = []
  var armResults: [Bool] = []
  var slcStartCount = 0
  var slcStopCount = 0
  var pausesAutomaticallyHistory: [Bool] = []

  func createManagersAndSetDelegates() {
    managersCreatedCount += 1
    callOrder.append("createManagers")
  }

  func fetchMonitoredRegionsOffMainThread(
    _ completion: @escaping @MainActor ([MonitoredRegionSnapshot]) -> Void
  ) {
    fetchRegionsOffMainThreadCalls += 1
    callOrder.append("fetchMonitoredRegionsOffMainThread")
    let snapshot = monitoredRegions
    Task { @MainActor in
      completion(snapshot)
    }
  }

  func removeStationaryRegion(identifier: String) {
    removedRegionIds.append(identifier)
    monitoredRegions.removeAll { $0.identifier == identifier }
    callOrder.append("removeRegion:\(identifier)")
  }

  func armStationaryRegion(
    identifier: String,
    anchor: MotionAnchor,
    radiusMeters: Double,
    completion: @escaping @MainActor (Bool) -> Void
  ) {
    armedRegions.append((identifier, anchor, radiusMeters))
    callOrder.append("armRegion:\(identifier)")
    let ok = armResults.isEmpty ? true : armResults.removeFirst()
    if ok {
      monitoredRegions.append(
        MonitoredRegionSnapshot(
          identifier: identifier,
          latitude: anchor.latitude,
          longitude: anchor.longitude,
          radiusMeters: radiusMeters
        )
      )
    }
    completion(ok)
  }

  func startSignificantLocationChanges() {
    slcStartCount += 1
    callOrder.append("startSLC")
  }

  func stopSignificantLocationChanges() {
    slcStopCount += 1
    callOrder.append("stopSLC")
  }

  func setPausesLocationUpdatesAutomatically(_ pauses: Bool) {
    pausesAutomaticallyHistory.append(pauses)
  }
}

@MainActor
final class FakeIOSBackgroundTaskPort: IOSBackgroundTaskPort {
  var nextId = 1
  var activeTasks: [Int: (name: String, onExpire: @MainActor () -> Void)] = [:]
  var begunNames: [String] = []
  var endedIds: [Int] = []
  var backgroundTimeRemaining: Double = 30.0
  var refuseNextBegin = false

  func beginTask(name: String, expirationHandler: @escaping @MainActor () -> Void) -> Int? {
    begunNames.append(name)
    if refuseNextBegin {
      refuseNextBegin = false
      return nil
    }
    let id = nextId
    nextId += 1
    activeTasks[id] = (name, expirationHandler)
    return id
  }

  func endTask(_ taskId: Int) {
    activeTasks.removeValue(forKey: taskId)
    endedIds.append(taskId)
  }

  func expireTask(_ taskId: Int) {
    activeTasks[taskId]?.onExpire()
  }
}

@MainActor
final class FakeIOSBackgroundFetchPort: IOSBackgroundFetchPort {
  var taskIdentifier: String = "test.invalid.wisetracker.fetch"
  var registerCount = 0
  var scheduledDates: [Date?] = []
  var callOrderSink: ((String) -> Void)?
  var registeredHandler: (@MainActor (BackgroundFetchTaskHandle) -> Void)?

  func registerHandler(_ handler: @escaping @MainActor (BackgroundFetchTaskHandle) -> Void) -> Bool {
    registerCount += 1
    registeredHandler = handler
    callOrderSink?("registerBGTask")
    return true
  }

  func scheduleNext(earliestBeginDate: Date?) {
    scheduledDates.append(earliestBeginDate)
    callOrderSink?("scheduleBGTask")
  }
}

@MainActor
final class FakeIOSAppStatePort: IOSAppStatePort {
  var isBackground: Bool = false
  var isProtectedDataAvailable: Bool = true
}

final class FakeIOSBootStorePort: IOSBootStorePort, @unchecked Sendable {
  var savedBootId: String?
  func loadSavedBootId() -> String? { savedBootId }
  func saveBootId(_ bootId: String) { savedBootId = bootId }
}

final class InMemorySurvivalConfigStore: ConfigStorePort, @unchecked Sendable {
  var loadResult: ConfigLoadResult = .notFound
  var flags: RuntimeFlags?

  func loadConfig() -> ConfigLoadResult { loadResult }
  func saveConfig(_ config: NormalizedConfig) throws { loadResult = .loaded(config) }
  func loadRuntimeFlags() -> RuntimeFlags? { flags }
  func saveRuntimeFlags(_ flags: RuntimeFlags) throws { self.flags = flags }
}

@MainActor
final class IOSSurvivalTests: XCTestCase {
  func testDidFinishLaunchingRegistersBGTaskAndCreatesLocationManagersSynchronouslyAndRestoresWithoutJS() async throws {
    let configStore = InMemorySurvivalConfigStore()
    var saved = ConfigNormalizer.defaults(platform: .ios)
    saved = ConfigNormalizer.commit(
      current: saved,
      incoming: ["stopOnTerminate": .bool(false)],
      reset: false,
      platform: .ios
    ).current
    configStore.loadResult = .loaded(saved)
    configStore.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")

    let runtime = TrackingRuntimeCore(
      platform: .ios,
      configStore: configStore,
      bootIdProvider: { "boot-1" }
    )
    let locationPort = FakeIOSLocationSurvivalPort()
    let bgTaskPort = FakeIOSBackgroundTaskPort()
    let bgFetchPort = FakeIOSBackgroundFetchPort()
    bgFetchPort.callOrderSink = { locationPort.callOrder.append($0) }
    let appStatePort = FakeIOSAppStatePort()
    let bootStore = FakeIOSBootStorePort()
    bootStore.savedBootId = "boot-1"

    let coordinator = IOSSurvivalCoordinator(
      runtime: runtime,
      locationPort: locationPort,
      backgroundTaskPort: bgTaskPort,
      backgroundFetchPort: bgFetchPort,
      appStatePort: appStatePort,
      bootStore: bootStore,
      bootIdProvider: { "boot-1" }
    )

    let restoreTask = coordinator.didFinishLaunching(
      isBackground: true,
      launchedByLocationKey: true
    )

    // Synchronously before didFinishLaunching returns:
    XCTAssertEqual(bgFetchPort.registerCount, 1)
    XCTAssertEqual(locationPort.managersCreatedCount, 1)
    XCTAssertEqual(Array(locationPort.callOrder.prefix(2)), ["registerBGTask", "createManagers"])
    XCTAssertEqual(bgTaskPort.begunNames, ["restore"])

    // Restore completes without JS ready() ever being called, and ends its background task.
    await restoreTask.value
    let state = try await runtime.getState()
    XCTAssertTrue(state.enabled)
    XCTAssertFalse(state.ready)
    XCTAssertTrue(bgTaskPort.activeTasks.isEmpty)
    XCTAssertEqual(bgTaskPort.endedIds, [1])
  }

  func testUnreadableConfigLeavesRegistrationsUntouchedAndPreservesSavedBootId() async throws {
    let configStore = InMemorySurvivalConfigStore()
    configStore.loadResult = .unreadable("keychain-locked")
    configStore.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")

    let runtime = TrackingRuntimeCore(platform: .ios, configStore: configStore, bootIdProvider: { "boot-2" })
    let locationPort = FakeIOSLocationSurvivalPort()
    locationPort.monitoredRegions = [
      MonitoredRegionSnapshot(identifier: StationaryRegionId.make(transitionId: 3), latitude: 50.0, longitude: 30.0, radiusMeters: 50)
    ]
    let bootStore = FakeIOSBootStorePort()
    bootStore.savedBootId = "boot-1"

    let coordinator = IOSSurvivalCoordinator(
      runtime: runtime,
      locationPort: locationPort,
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: FakeIOSAppStatePort(),
      bootStore: bootStore,
      bootIdProvider: { "boot-2" }
    )

    await coordinator.performRestore(entryReason: .appLaunch)

    XCTAssertTrue(locationPort.removedRegionIds.isEmpty)
    XCTAssertEqual(locationPort.slcStopCount, 0)
    XCTAssertEqual(bootStore.savedBootId, "boot-1")
  }

  func testRebootRespectsStartOnBootPolicyAndUpdatesBootId() async throws {
    // Case A: reboot + startOnBoot: false -> stops tracking and cleans up owned regions.
    let configStoreA = InMemorySurvivalConfigStore()
    let cfgA = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["startOnBoot": .bool(false), "stopOnTerminate": .bool(false)],
      reset: false,
      platform: .ios
    ).current
    configStoreA.loadResult = .loaded(cfgA)
    configStoreA.flags = RuntimeFlags(enabled: true, isMoving: true, trackingMode: "location")

    let runtimeA = TrackingRuntimeCore(platform: .ios, configStore: configStoreA, bootIdProvider: { "boot-2" })
    let locA = FakeIOSLocationSurvivalPort()
    locA.monitoredRegions = [
      MonitoredRegionSnapshot(identifier: StationaryRegionId.make(transitionId: 4), latitude: 50.0, longitude: 30.0, radiusMeters: 50),
      MonitoredRegionSnapshot(identifier: "geofence:99", latitude: 50.1, longitude: 30.1, radiusMeters: 100),
    ]
    let bootA = FakeIOSBootStorePort()
    bootA.savedBootId = "boot-1"

    let coordA = IOSSurvivalCoordinator(
      runtime: runtimeA,
      locationPort: locA,
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: FakeIOSAppStatePort(),
      bootStore: bootA,
      bootIdProvider: { "boot-2" }
    )
    await coordA.performRestore(entryReason: .appLaunch)
    let stateA = try await runtimeA.getState()
    XCTAssertFalse(stateA.enabled)
    XCTAssertEqual(locA.removedRegionIds, [StationaryRegionId.make(transitionId: 4)])
    XCTAssertEqual(locA.slcStopCount, 1)
    XCTAssertEqual(bootA.savedBootId, "boot-2")

    // Case B: reboot + startOnBoot: true -> stays enabled and reconciles.
    let configStoreB = InMemorySurvivalConfigStore()
    let cfgB = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["startOnBoot": .bool(true), "stopOnTerminate": .bool(true)],
      reset: false,
      platform: .ios
    ).current
    configStoreB.loadResult = .loaded(cfgB)
    configStoreB.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")

    let runtimeB = TrackingRuntimeCore(platform: .ios, configStore: configStoreB, bootIdProvider: { "boot-2" })
    let locB = FakeIOSLocationSurvivalPort()
    let bootB = FakeIOSBootStorePort()
    bootB.savedBootId = "boot-1"
    var reconciledCount = 0

    let coordB = IOSSurvivalCoordinator(
      runtime: runtimeB,
      locationPort: locB,
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: FakeIOSAppStatePort(),
      bootStore: bootB,
      bootIdProvider: { "boot-2" }
    )
    coordB.onReconcileActiveTracking = { _ in reconciledCount += 1 }
    await coordB.performRestore(entryReason: .appLaunch, isBackgroundLaunch: true, launchedByLocationKey: true)
    let stateB = try await runtimeB.getState()
    XCTAssertTrue(stateB.enabled)
    XCTAssertEqual(reconciledCount, 1)
    XCTAssertEqual(bootB.savedBootId, "boot-2")
  }

  func testBackgroundLaunchWithStopOnTerminateStopsTrackingWhileForegroundDoesNot() async throws {
    let cfg = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["stopOnTerminate": .bool(true)],
      reset: false,
      platform: .ios
    ).current

    // Background location relaunch -> stops.
    let storeBg = InMemorySurvivalConfigStore()
    storeBg.loadResult = .loaded(cfg)
    storeBg.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")
    let runtimeBg = TrackingRuntimeCore(platform: .ios, configStore: storeBg, bootIdProvider: { "boot-1" })
    let appStateBg = FakeIOSAppStatePort()
    appStateBg.isBackground = true
    let bootBg = FakeIOSBootStorePort()
    bootBg.savedBootId = "boot-1"
    let coordBg = IOSSurvivalCoordinator(
      runtime: runtimeBg,
      locationPort: FakeIOSLocationSurvivalPort(),
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: appStateBg,
      bootStore: bootBg,
      bootIdProvider: { "boot-1" }
    )
    await coordBg.performRestore(entryReason: .appLaunch, isBackgroundLaunch: true, launchedByLocationKey: true)
    let stateBg = try await runtimeBg.getState()
    XCTAssertFalse(stateBg.enabled)

    // Foreground launch -> stays enabled.
    let storeFg = InMemorySurvivalConfigStore()
    storeFg.loadResult = .loaded(cfg)
    storeFg.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")
    let runtimeFg = TrackingRuntimeCore(platform: .ios, configStore: storeFg, bootIdProvider: { "boot-1" })
    let appStateFg = FakeIOSAppStatePort()
    appStateFg.isBackground = false
    let bootFg = FakeIOSBootStorePort()
    bootFg.savedBootId = "boot-1"
    let coordFg = IOSSurvivalCoordinator(
      runtime: runtimeFg,
      locationPort: FakeIOSLocationSurvivalPort(),
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: appStateFg,
      bootStore: bootFg,
      bootIdProvider: { "boot-1" }
    )
    await coordFg.performRestore(entryReason: .appLaunch, isBackgroundLaunch: false, launchedByLocationKey: false)
    let stateFg = try await runtimeFg.getState()
    XCTAssertTrue(stateFg.enabled)
  }

  func testOffMainThreadCleanupChecksTransitionOwnershipBeforeRemovingRegions() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    _ = try await runtime.start() // transitionId becomes 1
    _ = try await runtime.changePace(isMoving: true) // transitionId becomes 2
    let currentTid = runtime.currentMotionState.transitionId
    XCTAssertGreaterThanOrEqual(currentTid, 2)

    let loc = FakeIOSLocationSurvivalPort()
    loc.monitoredRegions = [
      MonitoredRegionSnapshot(identifier: StationaryRegionId.make(transitionId: 0), latitude: 50.0, longitude: 30.0, radiusMeters: 25),
      MonitoredRegionSnapshot(identifier: StationaryRegionId.make(transitionId: currentTid), latitude: 50.0, longitude: 30.0, radiusMeters: 25),
      MonitoredRegionSnapshot(identifier: "geofence:user-1", latitude: 50.0, longitude: 30.0, radiusMeters: 100),
    ]

    let coord = IOSSurvivalCoordinator(
      runtime: runtime,
      locationPort: loc,
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: FakeIOSAppStatePort(),
      bootStore: FakeIOSBootStorePort()
    )

    await coord.cleanupOwnedLeftoversOffMainThread(removeBeforeTransitionId: currentTid)
    XCTAssertEqual(loc.fetchRegionsOffMainThreadCalls, 1)
    XCTAssertEqual(loc.removedRegionIds, [StationaryRegionId.make(transitionId: 0)])
  }

  func testWillTerminateRefreshesWakeSourcesWhenStopOnTerminateFalseAndStopsWhenTrue() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    _ = try await runtime.setConfig(["stopOnTerminate": .bool(false), "stationaryRadius": .int(10)])
    _ = try await runtime.start()
    _ = try await runtime.submitMotionInput(
      .streamLocation(MotionAnchor(latitude: 50.45, longitude: 30.52, accuracy: 8.0))
    )

    let loc = FakeIOSLocationSurvivalPort()
    let coord = IOSSurvivalCoordinator(
      runtime: runtime,
      locationPort: loc,
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: FakeIOSAppStatePort(),
      bootStore: FakeIOSBootStorePort()
    )

    coord.willTerminate()
    XCTAssertEqual(loc.slcStartCount, 1)
    XCTAssertEqual(loc.armedRegions.count, 1)
    // Radius clamped to iOS minimum 25 m.
    XCTAssertEqual(loc.armedRegions[0].radius, 25.0)
    XCTAssertEqual(loc.armedRegions[0].anchor.latitude, 50.45)

    // Now switch stopOnTerminate: true
    _ = try await runtime.setConfig(["stopOnTerminate": .bool(true)])
    coord.setActiveStationaryRegionId(loc.armedRegions[0].id)
    coord.willTerminate()
    XCTAssertEqual(loc.slcStopCount, 1)
    XCTAssertTrue(loc.removedRegionIds.contains(loc.armedRegions[0].id))
  }

  func testBeforeTheFirstUnlockTheRestoreWaitsForIt() async throws {
    let store = InMemorySurvivalConfigStore()
    store.loadResult = .unreadable("before the first unlock")
    store.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")

    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store, bootIdProvider: { "boot-1" })
    let appState = FakeIOSAppStatePort()
    appState.isProtectedDataAvailable = false
    let bootStore = FakeIOSBootStorePort()

    let coord = IOSSurvivalCoordinator(
      runtime: runtime,
      locationPort: FakeIOSLocationSurvivalPort(),
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: appState,
      bootStore: bootStore,
      bootIdProvider: { "boot-1" }
    )

    await coord.performRestore(entryReason: .appLaunch)
    XCTAssertTrue(coord.deferredForProtectedData)
    XCTAssertNil(bootStore.savedBootId)

    store.loadResult = .loaded(ConfigNormalizer.defaults(platform: .ios))
    appState.isProtectedDataAvailable = true
    coord.protectedDataDidBecomeAvailable()
    try? await Task.sleep(nanoseconds: 20_000_000)
    XCTAssertFalse(coord.deferredForProtectedData)
    XCTAssertEqual(bootStore.savedBootId, "boot-1")
  }

  func testMovingRelaunchRemovesPriorProcessStationaryRegionsEvenWhenTransitionIdIsZero() async throws {
    let store = InMemorySurvivalConfigStore()
    let cfg = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["stopOnTerminate": .bool(false)],
      reset: false,
      platform: .ios
    ).current
    store.loadResult = .loaded(cfg)
    store.flags = RuntimeFlags(enabled: true, isMoving: true, trackingMode: "location")

    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store, bootIdProvider: { "boot-1" })
    let loc = FakeIOSLocationSurvivalPort()
    loc.monitoredRegions = [
      MonitoredRegionSnapshot(identifier: StationaryRegionId.make(transitionId: 5), latitude: 50.0, longitude: 30.0, radiusMeters: 50),
      MonitoredRegionSnapshot(identifier: "geofence:user-1", latitude: 50.1, longitude: 30.1, radiusMeters: 100),
    ]
    let bootStore = FakeIOSBootStorePort()
    bootStore.savedBootId = "boot-1"

    let coord = IOSSurvivalCoordinator(
      runtime: runtime,
      locationPort: loc,
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: FakeIOSAppStatePort(),
      bootStore: bootStore,
      bootIdProvider: { "boot-1" }
    )

    await coord.performRestore(entryReason: .appLaunch, isBackgroundLaunch: true, launchedByLocationKey: true)
    XCTAssertEqual(runtime.currentMotionState.transitionId, 0)
    XCTAssertEqual(loc.removedRegionIds, [StationaryRegionId.make(transitionId: 5)])
  }

  func testDoubleRestoreDuringStopPendingDoesNotClobberLiveMotionPhase() async throws {
    let store = InMemorySurvivalConfigStore()
    store.loadResult = .loaded(ConfigNormalizer.defaults(platform: .ios))
    store.flags = RuntimeFlags(enabled: true, isMoving: true, trackingMode: "location")

    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store, bootIdProvider: { "boot-1" })
    _ = try await runtime.restore(.appLaunch)
    XCTAssertEqual(runtime.currentMotionState.phase, .tracking)

    // Enter stopPending via still activity.
    _ = try await runtime.submitMotionInput(.activityUpdate(MotionActivity(type: .still, confidence: 100, timestampMs: 1_000)))
    XCTAssertEqual(runtime.currentMotionState.phase, .stopPending)

    // Second restore (e.g., JS reload) must NOT overwrite live .stopPending phase.
    _ = try await runtime.restore(.appLaunch)
    XCTAssertEqual(runtime.currentMotionState.phase, .stopPending)
  }

  func testTransientBackgroundLaunchClearedByDidBecomeActiveDoesNotStopTracking() async throws {
    let store = InMemorySurvivalConfigStore()
    let cfg = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["stopOnTerminate": .bool(true)],
      reset: false,
      platform: .ios
    ).current
    store.loadResult = .loaded(cfg)
    store.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")

    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store, bootIdProvider: { "boot-1" })
    let appState = FakeIOSAppStatePort()
    appState.isBackground = true
    let bootStore = FakeIOSBootStorePort()
    bootStore.savedBootId = "boot-1"

    let coord = IOSSurvivalCoordinator(
      runtime: runtime,
      locationPort: FakeIOSLocationSurvivalPort(),
      backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(),
      appStatePort: appState,
      bootStore: bootStore,
      bootIdProvider: { "boot-1" }
    )

    // Normal UIScene foreground launch where applicationState is transiently .background
    // (launchedByLocationKey == false) must NOT immediately stop tracking.
    await coord.performRestore(entryReason: .appLaunch, isBackgroundLaunch: true, launchedByLocationKey: false)
    XCTAssertTrue(coord.pendingBackgroundStopVerification)
    let stateBeforeActive = try await runtime.getState()
    XCTAssertTrue(stateBeforeActive.enabled)

    // Scene becomes active -> clears pending check and keeps tracking enabled.
    appState.isBackground = false
    coord.didBecomeActive()
    XCTAssertFalse(coord.pendingBackgroundStopVerification)
    let stateAfterActive = try await runtime.getState()
    XCTAssertTrue(stateAfterActive.enabled)
  }

  func testNtpBootTimeShiftWithinToleranceDoesNotTriggerFalseReboot() {
    XCTAssertFalse(IOSSurvivalCoordinator.didReboot(savedBootId: "1700000000", currentBootId: "1700000005"))
    XCTAssertTrue(IOSSurvivalCoordinator.didReboot(savedBootId: "1700000000", currentBootId: "1700000500"))
    XCTAssertTrue(IOSSurvivalCoordinator.didReboot(savedBootId: "boot-1", currentBootId: "boot-2"))
    XCTAssertFalse(IOSSurvivalCoordinator.didReboot(savedBootId: nil, currentBootId: "1700000000"))
  }
}
