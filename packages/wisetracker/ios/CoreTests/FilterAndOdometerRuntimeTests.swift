import XCTest

@testable import WiseTrackerCore

private final class InMemoryOdometerStore: TrackingLocationStorePort, @unchecked Sendable {
  var insertedCount = 0
  var odometerSnapshot: OdometerSnapshot?

  func insertLocation(
    _ input: LocationRecordInput,
    enabled: Bool,
    config: NormalizedConfig,
    nowMs: Int64
  ) throws -> InsertLocationResult {
    insertedCount += 1
    return .inserted(id: Int64(insertedCount), uuid: input.uuid)
  }

  func saveOdometerState(stateJson: String, updatedAtMs: Int64) throws {
    odometerSnapshot = OdometerSnapshot(stateJson: stateJson, updatedAtMs: updatedAtMs)
  }

  func loadOdometerState() throws -> OdometerSnapshot? {
    odometerSnapshot
  }
}

@MainActor
private final class MockOdoProvider: LocationProviderPort {
  var hasForegroundPermission: Bool = true
  var isApproximateOnly: Bool = false
  var startCount = 0

  func startOrUpdateStream(_ settings: MergedStreamSettings) {
    startCount += 1
  }

  func stopStream() {}
}

private final class FixedOdoClock: ProtectedClock, @unchecked Sendable {
  var now: Int64 = 10_000
  func nowMs() -> Int64 { now }
}

@MainActor
final class FilterAndOdometerRuntimeTests: XCTestCase {
  func testSetOdometerWhileStoppedReturnsSyntheticZeroZeroWithoutTurningOnLocationOrAnchoring() async throws {
    let provider = MockOdoProvider()
    let hub = LocationHub(provider: provider)
    let store = InMemoryOdometerStore()
    let clock = FixedOdoClock()
    let runtime = TrackingRuntimeCore(
      platform: .ios,
      locationHub: hub,
      locationStore: store,
      clock: clock,
      bootIdProvider: { "boot-1" }
    )
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1", config: [:])

    let synthetic = try await runtime.setOdometer(250.0)
    XCTAssertEqual(provider.startCount, 0, "setOdometer while stopped must not start location updates")
    let total = try await runtime.getOdometer()
    XCTAssertEqual(total, 250.0, accuracy: 1e-6)
    guard case .object(let dict) = synthetic, case .object(let coords) = dict["coords"] else {
      XCTFail("expected synthetic location object")
      return
    }
    XCTAssertEqual(coords["latitude"], .double(0.0))
    XCTAssertEqual(coords["longitude"], .double(0.0))
    XCTAssertEqual(dict["odometer"], .double(250.0))

    // Start tracking and process first real fix far from (0, 0): must add 0 distance (not distance from 0,0!)
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    _ = try await runtime.processTrackingFix(
      LocationFix(latitude: 37.0, longitude: -122.0, accuracy: 8.0, speed: 5.0, timestampMs: 1_700_000_001_000, elapsedRealtimeMs: 1_000)
    )
    let afterFirstFix = try await runtime.getOdometer()
    XCTAssertEqual(afterFirstFix, 250.0, accuracy: 1e-6)
  }

  func testTrackingFixPipelineFiltersRejectionsAdvancesOdometerPersistsAndRestoresAcrossRestart() async throws {
    let store = InMemoryOdometerStore()
    let clock = FixedOdoClock()
    var events: [TrackingEvent<RuntimePayload>] = []
    let runtime = TrackingRuntimeCore(
      platform: .ios,
      locationStore: store,
      clock: clock,
      bootIdProvider: { "boot-1" }
    )
    runtime.attachBridge(bridgeId: "b1") { events.append($0) }
    _ = try await runtime.ready(
      bridgeId: "b1",
      config: [
        "geolocation": .object([
          "distanceFilter": .int(10),
          "filter": .object([
            "policy": .string("Conservative"),
            "trackingAccuracyThreshold": .int(100),
            "odometerUseKalmanFilter": .bool(false),
          ]),
        ]),
      ]
    )
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)

    // 1. Low-accuracy fix -> rejected, emits locationfilter, does not advance odometer
    let d1 = try await runtime.processTrackingFix(
      LocationFix(latitude: 37.0, longitude: -122.0, accuracy: 150.0, speed: 10.0, timestampMs: 1_700_000_001_000, elapsedRealtimeMs: 1_000)
    )
    if case .reject(_, let reason, _, _) = d1 {
      XCTAssertEqual(reason, .lowAccuracy)
    } else {
      XCTFail("expected low-accuracy rejection")
    }
    XCTAssertEqual(events.filter { $0.name == "locationfilter" }.count, 1)
    let odo0 = try await runtime.getOdometer()
    XCTAssertEqual(odo0, 0.0, accuracy: 1e-6)

    // 2. Two valid fixes 111.19 m apart -> advances odometer and persists snapshot
    _ = try await runtime.processTrackingFix(
      LocationFix(latitude: 37.0, longitude: -122.0, accuracy: 8.0, speed: 10.0, timestampMs: 1_700_000_002_000, elapsedRealtimeMs: 2_000)
    )
    _ = try await runtime.processTrackingFix(
      LocationFix(latitude: 37.001, longitude: -122.0, accuracy: 8.0, speed: 10.0, timestampMs: 1_700_000_012_000, elapsedRealtimeMs: 12_000)
    )
    let odo1 = try await runtime.getOdometer()
    XCTAssertEqual(odo1, 111.19, accuracy: 0.2)
    XCTAssertNotNil(store.odometerSnapshot)

    // 3. New runtime instance restores persisted odometer state and recovers gap across reboot
    let restarted = TrackingRuntimeCore(
      platform: .ios,
      locationStore: store,
      clock: clock,
      bootIdProvider: { "boot-2" }
    )
    restarted.attachBridge(bridgeId: "b2") { _ in }
    _ = try await restarted.restore(.appLaunch)
    _ = try await restarted.ready(
      bridgeId: "b2",
      config: [
        "reset": .bool(true),
        "geolocation": .object([
          "filter": .object(["odometerUseKalmanFilter": .bool(false)]),
        ]),
      ]
    )
    let restoredTotal = try await restarted.getOdometer()
    XCTAssertEqual(restoredTotal, odo1, accuracy: 1e-6)

    // Process a post-reboot fix while started -> recovers straight-line gap from persisted anchor
    _ = try await restarted.start()
    _ = try await restarted.changePace(isMoving: true)
    _ = try await restarted.processTrackingFix(
      LocationFix(latitude: 37.003, longitude: -122.0, accuracy: 8.0, speed: 10.0, timestampMs: 1_700_000_050_000, elapsedRealtimeMs: 500)
    )
    let afterRebootFix = try await restarted.getOdometer()
    XCTAssertEqual(afterRebootFix, 333.58, accuracy: 0.4)

    // Stopped runtime ignores late tracking fixes
    _ = try await restarted.stop()
    let ignored = try await restarted.processTrackingFix(
      LocationFix(latitude: 37.01, longitude: -122.0, accuracy: 8.0, speed: 10.0, timestampMs: 1_700_000_060_000, elapsedRealtimeMs: 10_500)
    )
    XCTAssertEqual(ignored, .ignore(reason: "disabled"))
    let afterStop = try await restarted.getOdometer()
    XCTAssertEqual(afterStop, afterRebootFix, accuracy: 1e-6)
  }

  func testOdometerFromJsonRejectsNegativeAndBooleanTotals() {
    XCTAssertNil(OdometerState.fromJson("{\"total\":-5}"))
    XCTAssertNil(OdometerState.fromJson("{\"total\":true}"))
  }

  func testOdometerPausedInGeofencesOnlyModeAndElasticityResetsOnConfigChange() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios, bootIdProvider: { "boot-1" })
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1", config: ["distanceFilter": .int(30)])
    _ = try await runtime.startGeofences()

    _ = try await runtime.processTrackingFix(
      LocationFix(latitude: 37.0, longitude: -122.0, accuracy: 8.0, speed: 7.7, timestampMs: 1_700_000_001_000, elapsedRealtimeMs: 1_000)
    )
    _ = try await runtime.processTrackingFix(
      LocationFix(latitude: 37.001, longitude: -122.0, accuracy: 8.0, speed: 7.7, timestampMs: 1_700_000_011_000, elapsedRealtimeMs: 11_000)
    )
    // Elasticity updated to 60 m, while odometer stayed 0 in geofences-only mode
    XCTAssertEqual(runtime.activeDistanceFilterMeters, 60.0, accuracy: 1e-6)
    let odo = try await runtime.getOdometer()
    XCTAssertEqual(odo, 0.0, accuracy: 1e-6)

    // Changing distanceFilter resets active elasticity value to new base
    _ = try await runtime.setConfig(["distanceFilter": .int(20)])
    XCTAssertEqual(runtime.activeDistanceFilterMeters, 20.0, accuracy: 1e-6)
  }
}
