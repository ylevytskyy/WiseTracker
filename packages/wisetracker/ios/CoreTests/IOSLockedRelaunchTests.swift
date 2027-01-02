import XCTest

@testable import WiseTrackerCore

/// iOS relaunches the app in the background while the phone is in a pocket: locked, but unlocked at least once since the
/// boot, so the files of the engine (`completeUntilFirstUserAuthentication`) can be read.
@MainActor
final class IOSLockedRelaunchTests: XCTestCase {
  private struct Rig {
    let store: InMemorySurvivalConfigStore
    let locations: FakeLocationStore
    let runtime: TrackingRuntimeCore
    let hub: LocationHub
    let port: FakeIOSLocationSurvivalPort
    let executor: IOSMotionEffectExecutor
    let appState: FakeIOSAppStatePort
    let coordinator: IOSSurvivalCoordinator
  }

  private let oldRegion = MonitoredRegionSnapshot(
    identifier: StationaryRegionId.make(transitionId: 5), latitude: 50.4501, longitude: 30.5234, radiusMeters: 50)

  /// A new process with the saved state of a phone that was sharing and lay still when iOS removed the app.
  private func relaunchLocked(stopOnTerminate: Bool = false) -> Rig {
    let store = InMemorySurvivalConfigStore()
    store.loadResult = .loaded(
      ConfigNormalizer.commit(
        current: ConfigNormalizer.defaults(platform: .ios), incoming: ["stopOnTerminate": .bool(stopOnTerminate)],
        reset: false, platform: .ios
      ).current)
    store.flags = RuntimeFlags(enabled: true, isMoving: false, trackingMode: "location")
    let hub = LocationHub(provider: FakeLocationProviderForMotion())
    let locations = FakeLocationStore()
    let runtime = TrackingRuntimeCore(
      platform: .ios, configStore: store, locationHub: hub, locationStore: locations, bootIdProvider: { "boot-1" })
    let port = FakeIOSLocationSurvivalPort()
    port.monitoredRegions = [oldRegion]
    let executor = IOSMotionEffectExecutor(
      runtime: runtime, locationHub: hub, locationPort: port, activityPort: FakeIOSMotionActivityPort(),
      timerScheduler: ManualMotionTimerScheduler())
    executor.attach()
    let appState = FakeIOSAppStatePort()
    appState.isBackground = true
    appState.isProtectedDataAvailable = false
    let bootStore = FakeIOSBootStorePort()
    bootStore.savedBootId = "boot-1"
    let coordinator = IOSSurvivalCoordinator(
      runtime: runtime, locationPort: port, backgroundTaskPort: FakeIOSBackgroundTaskPort(),
      backgroundFetchPort: FakeIOSBackgroundFetchPort(), appStatePort: appState, bootStore: bootStore,
      bootIdProvider: { "boot-1" })
    coordinator.onReconcileActiveTracking = { executor.reconcile(state: $0) }
    return Rig(
      store: store, locations: locations, runtime: runtime, hub: hub, port: port, executor: executor, appState: appState,
      coordinator: coordinator)
  }

  private func settle() async {
    for _ in 0..<5 { try? await Task.sleep(nanoseconds: 5_000_000) }
  }

  func testWalkingOffWithALockedPhoneAfterTheAppWasRemovedIsTracked() async throws {
    let rig = relaunchLocked()
    await rig.coordinator.didFinishLaunching(isBackground: true, launchedByLocationKey: true).value
    rig.executor.handleStationaryRegionExit(region: oldRegion, lastLocation: nil)
    await settle()
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 10.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    XCTAssertTrue(rig.runtime.currentMotionState.isMoving)
    XCTAssertTrue(rig.executor.isContinuousStreamActive)
    XCTAssertEqual(rig.store.flags?.enabled, true)

    // The later unlock finds tracking as it is.
    rig.appState.isProtectedDataAvailable = true
    rig.coordinator.protectedDataDidBecomeAvailable()
    await settle()
    XCTAssertTrue(rig.runtime.currentMotionState.isMoving)
    XCTAssertEqual(rig.store.flags?.enabled, true)
  }

  /// iOS can deliver the location it relaunched the app for right behind the launch. The saved state has to come first:
  /// a location handled before it finds tracking off and is dropped.
  func testALocationRightBehindTheLaunchWaitsForTheSavedState() async throws {
    for round in 0..<50 {
      let rig = relaunchLocked()
      rig.store.flags = RuntimeFlags(enabled: true, isMoving: true, trackingMode: "location")
      let now = WallFallbackClock().nowMs()
      let launch = rig.coordinator.didFinishLaunching(isBackground: true, launchedByLocationKey: true)
      let delivery = Task { @MainActor in
        rig.executor.handleSignificantLocationUpdate([
          LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 10.0, timestampMs: 900_000, elapsedRealtimeMs: now)
        ])
      }
      await launch.value
      await delivery.value
      await settle()
      XCTAssertEqual(rig.locations.inserted.count, 1, "round \(round)")
    }
  }

  func testStopOnTerminateStillStopsALockedRelaunch() async throws {
    let rig = relaunchLocked(stopOnTerminate: true)
    await rig.coordinator.didFinishLaunching(isBackground: true, launchedByLocationKey: true).value
    XCTAssertFalse(rig.runtime.currentMotionState.enabled)
    XCTAssertEqual(rig.store.flags?.enabled, false)
  }

  func testABackgroundFetchDoesNotStopTheTrackingOfARunningApp() async throws {
    for locked in [true, false] {
      let rig = relaunchLocked(stopOnTerminate: true)
      rig.store.flags = RuntimeFlags(enabled: false, isMoving: false, trackingMode: "location")
      rig.appState.isBackground = false
      rig.appState.isProtectedDataAvailable = true
      await rig.coordinator.didFinishLaunching(isBackground: false, launchedByLocationKey: false).value
      rig.coordinator.didBecomeActive()
      _ = try await rig.runtime.start()
      _ = try await rig.runtime.changePace(isMoving: true)
      rig.appState.isBackground = true
      rig.coordinator.didEnterBackground()
      rig.appState.isProtectedDataAvailable = !locked
      await rig.coordinator.performRestore(entryReason: .backgroundFetch)
      await settle()
      XCTAssertTrue(rig.runtime.currentMotionState.enabled, "locked=\(locked)")
      XCTAssertTrue(rig.runtime.currentMotionState.isMoving, "locked=\(locked)")
      XCTAssertEqual(rig.store.flags?.enabled, true, "locked=\(locked)")
    }
  }

  func testABackgroundFetchStopsARelaunchThatNeverCameToTheFront() async throws {
    for launchedFirst in [true, false] {
      let rig = relaunchLocked(stopOnTerminate: true)
      if launchedFirst {
        await rig.coordinator.didFinishLaunching(isBackground: true, launchedByLocationKey: false).value
      }
      await rig.coordinator.performRestore(entryReason: .backgroundFetch)
      XCTAssertEqual(rig.store.flags?.enabled, false, "launchedFirst=\(launchedFirst)")
    }
  }

  func testRegionExitBeforeTheFirstUnlockKeepsTrackingOnForTheUnlock() async throws {
    let rig = relaunchLocked()
    let saved = rig.store.loadResult
    rig.store.loadResult = .unreadable("locked")
    await rig.coordinator.didFinishLaunching(isBackground: true, launchedByLocationKey: true).value
    XCTAssertTrue(rig.coordinator.deferredForProtectedData)
    rig.executor.handleStationaryRegionExit(region: oldRegion, lastLocation: nil)
    await settle()
    XCTAssertEqual(rig.store.flags?.enabled, true)

    rig.store.loadResult = saved
    rig.appState.isProtectedDataAvailable = true
    rig.coordinator.protectedDataDidBecomeAvailable()
    await settle()
    XCTAssertTrue(rig.runtime.currentMotionState.enabled)
  }

  func testTerminationBeforeTheFirstUnlockLeavesTheWakeSources() async throws {
    let rig = relaunchLocked()
    rig.store.loadResult = .unreadable("locked")
    await rig.coordinator.didFinishLaunching(isBackground: true, launchedByLocationKey: true).value
    rig.coordinator.willTerminate()
    XCTAssertEqual(rig.port.slcStopCount, 0)
    XCTAssertEqual(rig.port.removedRegionIds, [])
  }

  func testTerminationWithAnUnreadableConfigOnAnUnlockedPhoneKeepsTheSavedFlags() async throws {
    let rig = relaunchLocked()
    rig.appState.isProtectedDataAvailable = true
    rig.store.loadResult = .unreadable("no key")
    await rig.coordinator.didFinishLaunching(isBackground: true, launchedByLocationKey: true).value
    rig.coordinator.willTerminate()
    XCTAssertEqual(rig.store.flags?.enabled, true)
    XCTAssertEqual(rig.port.removedRegionIds, [])
  }

  func testAnEventWithAnUnreadableConfigKeepsTheSavedFlagsButACommandReplacesThem() async throws {
    let rig = relaunchLocked()
    rig.store.loadResult = .unreadable("no key")
    _ = try await rig.runtime.restore(.appLaunch)
    _ = try await rig.runtime.submitMotionInput(.stationaryExit(location: nil, isCurrentRegion: true))
    XCTAssertEqual(rig.store.flags?.enabled, true)
    _ = try await rig.runtime.stop()
    XCTAssertEqual(rig.store.flags?.enabled, false)
  }
}
