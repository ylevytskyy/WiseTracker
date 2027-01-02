import XCTest

@testable import WiseTrackerCore

/// The decision points of the stationary wake paths write short, greppable, coordinate-free lines to the log store.
@MainActor
extension IOSStationaryWakeTests {
  private func installLogger(_ level: String = "Debug") -> (MemoryLogStore, EngineLogger) {
    let store = MemoryLogStore()
    let logger = EngineLogger(queue: BoundedLogQueue(store: store, capacity: 500, clock: { 9_000 }))
    logger.level = LogLevel.parse(level)
    EngineLog.install(logger)
    return (store, logger)
  }

  func testRegionExitAndExitVerificationWriteTheirDecisionsToTheLog() async throws {
    let (store, logger) = installLogger()
    defer { EngineLog.install(.disabled) }
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    let regionId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    let stale = LocationFix(
      latitude: 50.4501, longitude: 30.5234, accuracy: 10.0, timestampMs: 2_000, elapsedRealtimeMs: 2_000)
    rig.executor.handleStationaryRegionExit(identifier: regionId, lastLocation: stale)
    await settle()
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 10.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    logger.flush()
    let lines = store.lines

    XCTAssertTrue(lines.contains("motion tracking->stopPending reason=activity"), "got \(lines)")
    XCTAssertTrue(lines.contains("motion settling->stationary reason=regionArmed"), "got \(lines)")
    XCTAssertTrue(lines.contains { $0.hasPrefix("region arm tid=") && $0.hasSuffix("radius=25m rearm=false") }, "got \(lines)")
    XCTAssertTrue(lines.contains { $0.hasPrefix("region armed tid=") }, "got \(lines)")
    XCTAssertTrue(lines.contains("region exit event current=true lastFix=ignored"), "got \(lines)")
    XCTAssertTrue(lines.contains("motion exit verdict=unclear fix=none"), "got \(lines)")
    XCTAssertTrue(lines.contains("motion exitVerify verdict=outside dist=656m acc=10m"), "got \(lines)")
    XCTAssertTrue(lines.contains { $0.hasPrefix("motion stationary->") && $0.hasSuffix("reason=exitVerifyFix") }, "got \(lines)")
    for line in lines {
      XCTAssertFalse(line.contains("50.45"), "a coordinate reached the log: \(line)")
      XCTAssertFalse(line.contains("30.52"), "a coordinate reached the log: \(line)")
    }
  }

  func testAnUnclearVerificationFixWritesAVerdictAndTheRearmInsteadOfADeparture() async throws {
    let (store, logger) = installLogger()
    defer { EngineLog.install(.disabled) }
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    let regionId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    rig.executor.handleStationaryRegionExit(identifier: regionId, lastLocation: nil)
    await settle()
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.4506, longitude: 30.5234, accuracy: 140.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    rig.scheduler.fireLastActive()
    await settle()
    logger.flush()
    let lines = store.lines
    XCTAssertTrue(lines.contains("motion exitVerify verdict=unclear dist=56m acc=140m"), "got \(lines)")
    XCTAssertTrue(lines.contains { $0.hasPrefix("region arm tid=") && $0.hasSuffix("radius=140m rearm=true") }, "got \(lines)")
    XCTAssertFalse(lines.contains { $0.hasPrefix("motion stationary->tracking") })
  }

  func testAFailedRearmIsLoggedAsFailed() async throws {
    let (store, logger) = installLogger()
    defer { EngineLog.install(.disabled) }
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    let oldId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    rig.executor.handleStationaryRegionExit(identifier: oldId, lastLocation: nil)
    await settle()
    rig.port.armResults = [false]
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.45012, longitude: 30.52342, accuracy: 8.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    logger.flush()
    XCTAssertTrue(store.lines.contains { $0.hasPrefix("region arm failed tid=") }, "got \(store.lines)")
  }

  func testASignificantChangeFixWritesItsAccuracyAndDistanceToTheAnchor() async throws {
    let (store, logger) = installLogger()
    defer { EngineLog.install(.disabled) }
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    rig.executor.handleSignificantLocationUpdate([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 65.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    logger.flush()
    let lines = store.lines
    XCTAssertTrue(lines.contains("slc fix acc=65m dist=656m mode=location"), "got \(lines)")
    XCTAssertTrue(lines.contains { $0.hasPrefix("motion stationary->") && $0.hasSuffix("reason=streamFix") }, "got \(lines)")
  }

  func testAcceptedAndRejectedFixesAreDebugLinesOnly() async throws {
    let (infoStore, infoLogger) = installLogger("Info")
    let infoRig = try await enterStationary(transitionFixAccuracy: 10)
    infoRig.executor.handleSignificantLocationUpdate([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 65.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    infoLogger.flush()
    XCTAssertTrue(infoStore.lines.contains { $0.hasPrefix("slc fix ") }, "the slc line is Info")
    XCTAssertFalse(infoStore.lines.contains { $0.hasPrefix("fix ") }, "fix lines are Debug")

    let (store, logger) = installLogger("Debug")
    defer { EngineLog.install(.disabled) }
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    rig.executor.handleSignificantLocationUpdate([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 65.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    // Far too inaccurate to be tracked: rejected by the location filter.
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.4570, longitude: 30.5234, accuracy: 5_000.0, timestampMs: 910_000, elapsedRealtimeMs: 910_000)
    ])
    await settle()
    logger.flush()
    XCTAssertTrue(store.rows.contains { $0.tag == "fix" && $0.message.hasPrefix("accepted acc=65m") && $0.level == 4 }, "got \(store.lines)")
  }

  func testARejectedFixAndAnIgnoredFixAreDebugLinesWithTheirReason() async throws {
    let (store, logger) = installLogger("Debug")
    defer { EngineLog.install(.disabled) }
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    func significantChange(_ lat: Double, accuracy: Double, at ms: Int64) async {
      rig.executor.handleSignificantLocationUpdate([
        LocationFix(latitude: lat, longitude: 30.5234, accuracy: accuracy, timestampMs: ms, elapsedRealtimeMs: ms)
      ])
      await settle()
    }
    await significantChange(50.4560, accuracy: 65.0, at: 900_000)  // accepted: the first fix of a new track
    await significantChange(50.4570, accuracy: 5_000.0, at: 910_000)  // far too inaccurate
    await significantChange(50.4575, accuracy: 8.0, at: 850_000)  // older than the accepted one
    logger.flush()
    let fixRows = store.rows.filter { $0.tag == "fix" }
    XCTAssertTrue(fixRows.contains { $0.message == "rejected reason=low-accuracy acc=5000m" && $0.level == 4 }, "got \(store.lines)")
    XCTAssertTrue(fixRows.contains { $0.message == "ignored reason=out-of-order" && $0.level == 4 }, "got \(store.lines)")
  }

  func testARegionThatCannotBeArmedAgainIsLoggedAsEnsureFailed() async throws {
    let (store, logger) = installLogger()
    defer { EngineLog.install(.disabled) }
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    let oldId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    rig.executor.handleStationaryRegionExit(identifier: oldId, lastLocation: nil)
    await settle()
    rig.port.armResults = [false, false]
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.45012, longitude: 30.52342, accuracy: 8.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    logger.flush()
    XCTAssertTrue(store.lines.contains { $0.hasPrefix("region ensure tid=") }, "got \(store.lines)")
    XCTAssertTrue(store.lines.contains { $0.hasPrefix("region ensure failed tid=") }, "got \(store.lines)")
  }

  func testALaunchTimeRegionExitIsStoredBeforeTheConfigIsRestoredWhenALevelWasPersisted() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    let regionId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    let file = FileManager.default.temporaryDirectory.appendingPathComponent("wt-level-\(UUID().uuidString)/logger-level.json")
    defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
    LogLevelStore(fileURL: file).save(LogLevelStore.Saved(level: .debug, maxDays: 3))

    // A new process: the logger is created before anything has restored the config.
    let store = MemoryLogStore()
    let logger = EngineLogger(
      queue: BoundedLogQueue(store: store, capacity: 100, clock: { 1 }), levelStore: LogLevelStore(fileURL: file))
    EngineLog.install(logger)
    defer { EngineLog.install(.disabled) }
    rig.executor.handleStationaryRegionExit(identifier: regionId, lastLocation: nil)
    await settle()
    logger.flush()
    XCTAssertTrue(store.lines.contains("region exit event current=true lastFix=none"), "got \(store.lines)")
  }

  func testNothingIsWrittenWhenTheLevelIsOff() async throws {
    let (store, logger) = installLogger("Off")
    defer { EngineLog.install(.disabled) }
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    rig.executor.handleSignificantLocationUpdate([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 65.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    logger.flush()
    XCTAssertTrue(store.rows.isEmpty)
  }

  func testAConfigChangeLogsOnlyTheKeysNeverTheValues() async throws {
    let (store, logger) = installLogger("Info")
    defer { EngineLog.install(.disabled) }
    let runtime = TrackingRuntimeCore(platform: .ios)
    _ = try await runtime.setConfig(["accessToken": .string("abc123SECRETvalue"), "distanceFilter": .int(25)])
    logger.flush()
    let line = try XCTUnwrap(store.lines.first { $0.hasPrefix("config changed keys=") })
    XCTAssertTrue(line.contains("authorization.accessToken"))
    XCTAssertFalse(line.contains("abc123SECRETvalue"))
  }
}

/// App lifecycle and restore decisions of the iOS survival coordinator.
@MainActor
final class EngineLogLifecycleTests: XCTestCase {
  private func install() -> (MemoryLogStore, EngineLogger) {
    let store = MemoryLogStore()
    let logger = EngineLogger(queue: BoundedLogQueue(store: store, capacity: 500, clock: { 9_000 }))
    logger.level = .info
    EngineLog.install(logger)
    return (store, logger)
  }

  override func tearDown() {
    EngineLog.install(.disabled)
    super.tearDown()
  }

  private func coordinator(
    stopOnTerminate: Bool, enabled: Bool, savedBoot: String, currentBoot: String, background: Bool,
    protectedDataAvailable: Bool = true, unreadableConfig: Bool = false
  ) -> IOSSurvivalCoordinator {
    let cfg = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios), incoming: ["stopOnTerminate": .bool(stopOnTerminate), "logLevel": .string("Info")],
      reset: false, platform: .ios
    ).current
    let store = InMemorySurvivalConfigStore()
    store.loadResult = unreadableConfig ? .unreadable("test") : .loaded(cfg)
    store.flags = RuntimeFlags(enabled: enabled, isMoving: false, trackingMode: "location")
    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store, bootIdProvider: { currentBoot })
    let appState = FakeIOSAppStatePort()
    appState.isBackground = background
    appState.isProtectedDataAvailable = protectedDataAvailable
    let boot = FakeIOSBootStorePort()
    boot.savedBootId = savedBoot
    return IOSSurvivalCoordinator(
      runtime: runtime, locationPort: FakeIOSLocationSurvivalPort(), backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(), appStatePort: appState, bootStore: boot,
      bootIdProvider: { currentBoot })
  }

  func testABackgroundLocationRelaunchWithStopOnTerminateLogsTheStopOutcome() async {
    let (store, logger) = install()
    let c = coordinator(stopOnTerminate: true, enabled: true, savedBoot: "b1", currentBoot: "b1", background: true)
    await c.performRestore(entryReason: .appLaunch, isBackgroundLaunch: true, launchedByLocationKey: true)
    logger.flush()
    XCTAssertTrue(
      store.lines.contains(
        "lifecycle restore entry=appLaunch background=true locationKey=true rebooted=false enabled=true outcome=stoppedBackgroundLaunch"
      ), "got \(store.lines)")
  }

  func testAForegroundRelaunchOfEnabledTrackingLogsReconciled() async {
    let (store, logger) = install()
    let c = coordinator(stopOnTerminate: false, enabled: true, savedBoot: "b1", currentBoot: "b1", background: false)
    await c.performRestore(entryReason: .appLaunch)
    logger.flush()
    XCTAssertTrue(
      store.lines.contains(
        "lifecycle restore entry=appLaunch background=false locationKey=false rebooted=false enabled=true outcome=reconciled"),
      "got \(store.lines)")
  }

  func testARebootWithoutStartOnBootLogsStoppedAfterReboot() async {
    let (store, logger) = install()
    let c = coordinator(stopOnTerminate: false, enabled: true, savedBoot: "b1", currentBoot: "b2", background: true)
    await c.performRestore(entryReason: .boot, isBackgroundLaunch: true, launchedByLocationKey: false)
    logger.flush()
    XCTAssertTrue(store.lines.contains { $0.hasPrefix("lifecycle restore entry=boot ") && $0.hasSuffix("rebooted=true enabled=true outcome=stoppedAfterReboot") }, "got \(store.lines)")
  }

  func testLaunchAndForegroundBackgroundTransitionsAreLogged() async {
    let (store, logger) = install()
    let c = coordinator(stopOnTerminate: false, enabled: false, savedBoot: "b1", currentBoot: "b1", background: true)
    let task = c.didFinishLaunching(isBackground: true, launchedByLocationKey: true)
    await task.value
    c.didEnterBackground()
    c.willEnterForeground()
    c.didBecomeActive()
    logger.flush()
    let lines = store.lines
    XCTAssertTrue(lines.contains { $0.hasPrefix("lifecycle restore entry=appLaunch background=true locationKey=true ") }, "got \(lines)")
    XCTAssertTrue(lines.contains("lifecycle didEnterBackground"), "got \(lines)")
    XCTAssertTrue(lines.contains("lifecycle willEnterForeground"), "got \(lines)")
    XCTAssertTrue(lines.contains("lifecycle didBecomeActive"), "got \(lines)")
  }

  func testRestoreAppliesTheSavedDebugLevelFromTheStoredConfig() async throws {
    let logger = EngineLogger(queue: BoundedLogQueue(store: MemoryLogStore(), capacity: 100, clock: { 1 }))
    EngineLog.install(logger)
    let saved = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios), incoming: ["logLevel": .string("Debug")], reset: false,
      platform: .ios
    ).current
    let store = InMemorySurvivalConfigStore()
    store.loadResult = .loaded(saved)
    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store)
    XCTAssertEqual(logger.level, .off, "the level is Off until the config is restored")
    _ = try await runtime.restore(.appLaunch)
    XCTAssertEqual(logger.level, .debug)
  }

  func testBeforeTheFirstUnlockTheDeferredRestoreIsLogged() async {
    let (store, logger) = install()
    let c = coordinator(
      stopOnTerminate: false, enabled: true, savedBoot: "b1", currentBoot: "b1", background: true, protectedDataAvailable: false, unreadableConfig: true)
    await c.performRestore(entryReason: .appLaunch, isBackgroundLaunch: true, launchedByLocationKey: true)
    logger.flush()
    XCTAssertEqual(
      store.lines.filter { $0.hasPrefix("lifecycle restore") },
      ["lifecycle restore entry=appLaunch background=true locationKey=true outcome=deferredProtectedData"])
  }

  func testAnUnreadableConfigIsLoggedAndDoesNotResetThePersistedLevelToOff() async {
    let file = FileManager.default.temporaryDirectory.appendingPathComponent("wt-level-\(UUID().uuidString)/logger-level.json")
    defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
    LogLevelStore(fileURL: file).save(LogLevelStore.Saved(level: .info, maxDays: 3))
    let store = MemoryLogStore()
    let logger = EngineLogger(
      queue: BoundedLogQueue(store: store, capacity: 100, clock: { 1 }), levelStore: LogLevelStore(fileURL: file))
    EngineLog.install(logger)
    let c = coordinator(
      stopOnTerminate: false, enabled: true, savedBoot: "b1", currentBoot: "b1", background: false, unreadableConfig: true)
    await c.performRestore(entryReason: .appLaunch)
    logger.flush()
    XCTAssertTrue(
      store.lines.contains("lifecycle restore entry=appLaunch background=false locationKey=false outcome=configUnreadable"),
      "got \(store.lines)")
    XCTAssertEqual(logger.level, .info, "a config that cannot be read says nothing about the level")
    XCTAssertEqual(LogLevelStore(fileURL: file).load()?.level, .info)
  }

  func testWillTerminateWritesItsLineAndWaitsForTheWriterBeforeReturning() async {
    let slow = SlowLogStore()
    let logger = EngineLogger(queue: BoundedLogQueue(store: slow, capacity: 100, clock: { 1 }))
    logger.level = .info
    EngineLog.install(logger)
    let c = coordinator(stopOnTerminate: true, enabled: false, savedBoot: "b1", currentBoot: "b1", background: false)
    await c.performRestore(entryReason: .appLaunch)
    logger.flush()  // The lines of the restore, so only the termination's own line is waited for.
    c.willTerminate()
    // No flush here: the process may end right after this call.
    XCTAssertEqual(slow.inner.lines.filter { $0.hasPrefix("lifecycle willTerminate") }, ["lifecycle willTerminate enabled=false stopOnTerminate=true"])
  }

  func testWillTerminateDoesNotWaitLongForAStuckWriter() {
    let gate = GateLogStore()
    let logger = EngineLogger(queue: BoundedLogQueue(store: gate, capacity: 100, clock: { 1 }))
    logger.level = .info
    EngineLog.install(logger)
    logger.log(.info, "t", "stuck")
    XCTAssertEqual(gate.entered.wait(timeout: .now() + 2), .success)
    let c = coordinator(stopOnTerminate: true, enabled: false, savedBoot: "b1", currentBoot: "b1", background: false)
    let started = Date()
    c.willTerminate()
    XCTAssertLessThan(Date().timeIntervalSince(started), 3.0)
    gate.release()
    logger.flush()
  }

  func testALocationAuthorizationChangeIsLogged() {
    let (store, logger) = install()
    let runtime = TrackingRuntimeCore(platform: .ios)
    runtime.setMotionEnvironment(MotionEnvironment(authorization: .whenInUse))
    runtime.setMotionEnvironment(MotionEnvironment(authorization: .whenInUse))
    runtime.setMotionEnvironment(MotionEnvironment(authorization: .denied))
    logger.flush()
    XCTAssertEqual(store.lines.filter { $0.hasPrefix("auth ") }, ["auth location always->whenInUse", "auth location whenInUse->denied"])
  }
}
