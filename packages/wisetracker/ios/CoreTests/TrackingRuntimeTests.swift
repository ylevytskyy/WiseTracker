import XCTest

@testable import WiseTrackerCore

@MainActor
final class TrackingRuntimeTests: XCTestCase {
  func testReadyFlushesBufferedEventsAndUpdatesState() async throws {
    let runtime = TrackingRuntimeCore()
    var delivered: [TrackingEvent<RuntimePayload>] = []

    runtime.attachBridge(bridgeId: "b1") { delivered.append($0) }
    runtime.emitEvent(name: "heartbeat", payload: .object(["seq": .int(1)]))
    XCTAssertTrue(delivered.isEmpty)

    let state = try await runtime.ready(bridgeId: "b1", config: ["distanceFilter": .int(25)])
    XCTAssertTrue(state.ready)
    XCTAssertFalse(state.enabled)
    XCTAssertEqual(state.trackingMode, "location")
    XCTAssertEqual(delivered.count, 1)
    XCTAssertEqual(delivered.first?.name, "heartbeat")
  }

  func testStartStopAndChangePaceUpdateStateAndEmitOrderedMotionTransition() async throws {
    let runtime = TrackingRuntimeCore()
    var delivered: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { delivered.append($0) }
    _ = try await runtime.ready(bridgeId: "b1", config: [:])

    let started = try await runtime.start()
    XCTAssertTrue(started.enabled)
    XCTAssertEqual(started.trackingMode, "location")

    let moving = try await runtime.changePace(isMoving: true)
    XCTAssertTrue(moving.isMoving)

    let names = delivered.map(\.name)
    guard let locIdx = names.firstIndex(of: "location"),
      let mcIdx = names.firstIndex(of: "motionchange")
    else {
      return XCTFail("Expected location and motionchange events, got \(names)")
    }
    XCTAssertLessThan(locIdx, mcIdx)

    let stopped = try await runtime.stop()
    XCTAssertFalse(stopped.enabled)
    XCTAssertFalse(stopped.isMoving)
  }

  func testBridgeDetachCleansBridgeWatchesWithoutStoppingNativeTracking() async throws {
    let runtime = TrackingRuntimeCore()
    var b1Events: [String] = []
    var b2Events: [String] = []

    runtime.attachBridge(bridgeId: "b1") { b1Events.append($0.name) }
    _ = try await runtime.ready(bridgeId: "b1", config: [:])
    _ = try await runtime.start()
    try await runtime.watchPosition(bridgeId: "b1", watchId: "w-1", options: [:])
    XCTAssertEqual(runtime.activeWatchIds, ["w-1"])

    // Simulate JS reload: bridge b1 detaches
    runtime.detachBridge(bridgeId: "b1")

    // Native tracking must NOT stop, but bridge-owned watch IS cleaned up
    let stateAfterDetach = try await runtime.getState()
    XCTAssertTrue(stateAfterDetach.enabled)
    XCTAssertTrue(runtime.activeWatchIds.isEmpty)

    // Events emitted while detached buffer until new bridge b2 calls ready()
    runtime.emitEvent(name: "heartbeat", payload: .object(["afterReload": .bool(true)]))
    XCTAssertTrue(b1Events.filter { $0 == "heartbeat" }.isEmpty)

    runtime.attachBridge(bridgeId: "b2") { b2Events.append($0.name) }
    _ = try await runtime.ready(bridgeId: "b2", config: ["reset": .bool(false)])
    XCTAssertEqual(b2Events, ["heartbeat"])
  }

  func testRuntimePayloadPreservesZeroAndOneNsNumbersWithoutCoercingToBool() {
    XCTAssertEqual(RuntimePayload.fromAny(NSNumber(value: 0)), .int(0))
    XCTAssertEqual(RuntimePayload.fromAny(NSNumber(value: 1)), .int(1))
    XCTAssertEqual(RuntimePayload.fromAny(NSNumber(value: true)), .bool(true))
    XCTAssertEqual(RuntimePayload.fromAny(NSNumber(value: false)), .bool(false))
    XCTAssertEqual(RuntimePayload.fromAny(NSNumber(value: Double.infinity)), .double(.infinity))
  }

  func testStaleReadyAndDetachedBridgeWatchAreIgnoredAndStateReadyTracksDetach() async throws {
    let runtime = TrackingRuntimeCore()
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1", config: ["distanceFilter": .int(20)])

    runtime.detachBridge(bridgeId: "b1")
    let detachedState = try await runtime.getState()
    XCTAssertFalse(detachedState.ready)

    // Watch from detached bridge is ignored
    try await runtime.watchPosition(bridgeId: "b1", watchId: "orphan", options: [:])
    XCTAssertTrue(runtime.activeWatchIds.isEmpty)

    // Stale ready from b1 does not overwrite config after b2 attaches
    runtime.attachBridge(bridgeId: "b2") { _ in }
    let stale = try await runtime.ready(bridgeId: "b1", config: ["distanceFilter": .int(999)])
    XCTAssertFalse(stale.ready)
    XCTAssertEqual(stale.config["distanceFilter"], .int(20))
  }

  func testAtomicConfigCommitPersistsAndNotifiesDiffsWithoutResettingRuntimeFlags() async throws {
    let store = InMemoryConfigStore()
    var diffs: [Set<String>] = []
    let runtime = TrackingRuntimeCore(
      platform: .ios,
      configStore: store,
      onConfigChanged: { result in diffs.append(result.changedKeys) }
    )

    runtime.attachBridge(bridgeId: "b1") { _ in }
    let readyState = try await runtime.ready(
      bridgeId: "b1",
      config: [
        "geolocation": .object(["distanceFilter": .int(35)]),
        "http": .object(["url": .string("https://example.invalid/a")]),
      ])
    XCTAssertFalse(readyState.isFirstBoot)
    XCTAssertEqual(readyState.normalizedConfig.value(at: "geolocation.distanceFilter"), .int(35))
    XCTAssertEqual(store.savedConfig?.value(at: "geolocation.distanceFilter"), .int(35))
    XCTAssertTrue(diffs.last?.contains("geolocation.distanceFilter") == true)

    _ = try await runtime.start()
    XCTAssertEqual(store.savedFlags, RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location"))

    // Atomic reset replaces config overrides with defaults + new values, but preserves runtime flags
    let afterReset = try await runtime.reset(["http": .object(["url": .string("https://example.invalid/b")])])
    XCTAssertTrue(afterReset.enabled)
    XCTAssertEqual(afterReset.trackingMode, "location")
    XCTAssertEqual(afterReset.normalizedConfig.value(at: "geolocation.distanceFilter"), .int(10))
    XCTAssertEqual(afterReset.normalizedConfig.value(at: "http.url"), .string("https://example.invalid/b"))
    XCTAssertEqual(diffs.last, ["geolocation.distanceFilter", "http.url"])
  }

  func testUnreadableConfigStartsStoppedOnDefaultsWithoutTouchingStoreAndRecoversOnReady() async throws {
    let store = InMemoryConfigStore()
    store.forcedLoadResult = .unreadable("keychain locked before first unlock")
    store.savedFlags = RuntimeFlags(enabled: true, isMoving: true, trackingMode: "location")

    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store)
    let restored = try await runtime.restore(.appLaunch)
    XCTAssertFalse(restored.enabled)
    XCTAssertFalse(restored.isMoving)
    XCTAssertTrue(restored.isFirstBoot)
    XCTAssertEqual(restored.normalizedConfig, ConfigNormalizer.defaults(platform: .ios))
    // Must not overwrite or clear stored config or flags on unreadable fallback
    XCTAssertEqual(store.saveConfigCalls, 0)
    XCTAssertEqual(store.saveFlagsCalls, 0)

    // Next ready() recovers cleanly
    store.forcedLoadResult = nil
    runtime.attachBridge(bridgeId: "b1") { _ in }
    let recovered = try await runtime.ready(
      bridgeId: "b1",
      config: ["persistence": .object(["maxRecordsToPersist": .int(50)])])
    XCTAssertFalse(recovered.isFirstBoot)
    XCTAssertEqual(recovered.normalizedConfig.value(at: "persistence.maxRecordsToPersist"), .int(50))
    XCTAssertEqual(store.saveConfigCalls, 1)
  }

  func testRestoreLoadsSavedConfigAndPlaintextRuntimeFlags() async throws {
    let store = InMemoryConfigStore()
    let saved = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["http": .object(["url": .string("https://persisted.invalid")])],
      reset: true,
      platform: .ios
    ).current
    store.savedConfig = saved
    store.savedFlags = RuntimeFlags(enabled: true, isMoving: true, trackingMode: "location")

    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store)
    let restored = try await runtime.restore(.appLaunch)
    XCTAssertFalse(restored.isFirstBoot)
    XCTAssertTrue(restored.enabled)
    XCTAssertTrue(restored.isMoving)
    XCTAssertEqual(restored.normalizedConfig.value(at: "http.url"), .string("https://persisted.invalid"))
  }

  func testReadyResetFalseBeforeRestoreDoesNotOverwritePersistedConfig() async throws {
    let store = InMemoryConfigStore()
    store.savedConfig = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["http": .object(["url": .string("https://persisted.invalid/keep")])],
      reset: true,
      platform: .ios
    ).current
    store.savedFlags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")

    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    // Called BEFORE restore(.appLaunch)
    let state = try await runtime.ready(bridgeId: "b1", config: ["reset": .bool(false)])
    XCTAssertFalse(state.isFirstBoot)
    XCTAssertTrue(state.enabled)
    XCTAssertEqual(state.normalizedConfig.value(at: "http.url"), .string("https://persisted.invalid/keep"))
    XCTAssertEqual(store.saveConfigCalls, 0)
  }

  func testDisablingPreventSuspendRevertsHeartbeatIntervalAndIntMaxDoubleDoesNotTrap() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    let enabledSuspend = try await runtime.ready(
      bridgeId: "b1", config: ["app": .object(["preventSuspend": .bool(true)])])
    XCTAssertEqual(enabledSuspend.normalizedConfig.value(at: "app.heartbeatInterval"), .int(60))

    let disabledSuspend = try await runtime.setConfig(["app": .object(["preventSuspend": .bool(false)])])
    XCTAssertEqual(disabledSuspend.normalizedConfig.value(at: "app.heartbeatInterval"), .int(-1))

    // Boundary Double(Int.max) must not trap in RuntimePayload or ConfigNormalizer
    let boundary = RuntimePayload.fromAny(NSNumber(value: Double(Int.max)))
    let commit = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["persistence": .object(["maxDaysToPersist": boundary])],
      reset: true,
      platform: .ios
    )
    XCTAssertEqual(commit.current.value(at: "persistence.maxDaysToPersist"), .int(1))
  }
}

private final class InMemoryConfigStore: ConfigStorePort, @unchecked Sendable {
  var savedConfig: NormalizedConfig?
  var savedFlags: RuntimeFlags?
  var forcedLoadResult: ConfigLoadResult?
  var saveConfigCalls = 0
  var saveFlagsCalls = 0

  func loadConfig() -> ConfigLoadResult {
    if let forced = forcedLoadResult { return forced }
    if let saved = savedConfig { return .loaded(saved) }
    return .notFound
  }

  func saveConfig(_ config: NormalizedConfig) throws {
    saveConfigCalls += 1
    savedConfig = config
  }

  func loadRuntimeFlags() -> RuntimeFlags? {
    savedFlags
  }

  func saveRuntimeFlags(_ flags: RuntimeFlags) throws {
    saveFlagsCalls += 1
    savedFlags = flags
  }
}
