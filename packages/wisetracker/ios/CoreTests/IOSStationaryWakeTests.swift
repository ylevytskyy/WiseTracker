import XCTest
@testable import WiseTrackerCore

/// iOS: the engine entered Stationary in the background (default stopTimeout, Always access, stopOnTerminate false as
/// the family child sets it) and the phone then leaves the place: some wake source must start tracking again.
@MainActor
final class IOSStationaryWakeTests: XCTestCase {
  final class StepClock: ProtectedClock, @unchecked Sendable {
    var now: Int64 = 1_000
    func nowMs() -> Int64 { now }
  }

  struct Rig {
    let runtime: TrackingRuntimeCore
    let executor: IOSMotionEffectExecutor
    let hub: LocationHub
    let port: FakeIOSLocationSurvivalPort
    let activity: FakeIOSMotionActivityPort
    let scheduler: ManualMotionTimerScheduler
    let clock: StepClock
  }

  func settle() async { try? await Task.sleep(nanoseconds: 25_000_000) }

  /// Tracks, goes still, waits out the default 5 min stopTimeout and settles with a transition fix of the given accuracy.
  func enterStationary(transitionFixAccuracy: Double, wallClockMs: (() -> Int64)? = nil) async throws -> Rig {
    let clock = StepClock()
    let provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, clock: clock)
    let port = FakeIOSLocationSurvivalPort()
    port.authorizationLevel = .always
    let activity = FakeIOSMotionActivityPort()
    let scheduler = ManualMotionTimerScheduler()
    let executor = IOSMotionEffectExecutor(
      runtime: runtime, locationHub: hub, locationPort: port, activityPort: activity, timerScheduler: scheduler,
      wallClockMs: wallClockMs)
    executor.attach()
    _ = try await runtime.setConfig(["isMoving": .bool(true), "stopOnTerminate": .bool(false)])
    _ = try await runtime.start()
    hub.deliverLocations([
      LocationFix(latitude: 50.4500, longitude: 30.5230, accuracy: 10.0, timestampMs: 500, elapsedRealtimeMs: 500)
    ])
    await settle()
    XCTAssertEqual(runtime.currentMotionState.phase, .tracking)
    activity.emit(MotionActivity(type: .still, confidence: 100, timestampMs: 1_000))
    await settle()
    XCTAssertEqual(runtime.currentMotionState.phase, .stopPending)
    clock.now += 300_000
    scheduler.fireLastActive()
    await settle()
    XCTAssertEqual(runtime.currentMotionState.phase, .settling)
    hub.deliverLocations([
      LocationFix(
        latitude: 50.4501, longitude: 30.5234, accuracy: transitionFixAccuracy, timestampMs: 2_000,
        elapsedRealtimeMs: 2_000)
    ])
    if transitionFixAccuracy > 20 {
      // The fix never reaches the 20 m target: the best one is taken when the transition fix times out.
      scheduler.fireLastActive()
    }
    await settle()
    return Rig(runtime: runtime, executor: executor, hub: hub, port: port, activity: activity, scheduler: scheduler, clock: clock)
  }

  func testRegionExitWithStaleLastLocationInsideTheRegionStillRestartsTracking() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
    let regionId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    // The OS reports the exit; the monitoring manager's own last location is the old one from inside the region.
    let stale = LocationFix(
      latitude: 50.4501, longitude: 30.5234, accuracy: 10.0, timestampMs: 2_000, elapsedRealtimeMs: 2_000)
    rig.executor.handleStationaryRegionExit(identifier: regionId, lastLocation: stale)
    await settle()
    // Departure: a fresh fix far outside arrives for whatever the engine asks for.
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 10.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    XCTAssertTrue(rig.runtime.currentMotionState.isMoving, "the OS said the phone left the region")
    XCTAssertTrue(rig.executor.isContinuousStreamActive)
  }

  // On the phone the exit check got iOS's last known location first (recorded minutes earlier, at the anchor), judged
  // the walker "inside" and re-anchored there: two walks went unnoticed until they were far away or over.
  func testRegionExitCheckIgnoresAnOldLocationAndUsesTheFreshFix() async throws {
    var wallNow: Int64 = 1_000
    let rig = try await enterStationary(transitionFixAccuracy: 10, wallClockMs: { wallNow })
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
    let regionId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    wallNow = 900_000
    rig.executor.handleStationaryRegionExit(identifier: regionId, lastLocation: nil)
    await settle()
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.4501, longitude: 30.5234, accuracy: 10.0, timestampMs: 2_000, elapsedRealtimeMs: 2_000)
    ])
    await settle()
    XCTAssertFalse(rig.runtime.currentMotionState.isMoving)
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 10.0, timestampMs: 900_500, elapsedRealtimeMs: 900_500)
    ])
    await settle()
    XCTAssertTrue(rig.runtime.currentMotionState.isMoving, "the fresh fix 600 m away is a departure")
  }

  func testSignificantChangeFarFromTheStationaryAnchorRestartsTracking() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
    XCTAssertTrue(rig.executor.isSlcActive, "significant changes stay armed while stationary")
    rig.executor.handleSignificantLocationUpdate([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 65.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    XCTAssertTrue(rig.runtime.currentMotionState.isMoving, "a significant change 600 m away is a departure")
    XCTAssertTrue(rig.executor.isContinuousStreamActive)
  }

  func testRegionExitWhoseFreshFixCannotRefuteItDoesNotDepartButArmsARegionAroundThatFix() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    let regionId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    let armedBefore = rig.port.armedRegions.count
    rig.executor.handleStationaryRegionExit(identifier: regionId, lastLocation: nil)
    await settle()
    // The only fix the phone gets is a poor one about 55 m from the anchor: neither inside nor outside the 25 m region.
    // A poor fix is no proof of a departure (it would trip on nearly every wake): stay, with a region that covers the fix.
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.4506, longitude: 30.5234, accuracy: 140.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    rig.scheduler.fireLastActive()
    await settle()
    XCTAssertFalse(rig.runtime.currentMotionState.isMoving)
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
    XCTAssertFalse(rig.executor.isContinuousStreamActive)
    XCTAssertEqual(rig.port.armedRegions.count, armedBefore + 1)
    XCTAssertEqual(rig.port.armedRegions.last?.anchor.latitude, 50.4506)
    XCTAssertEqual(rig.port.armedRegions.last?.radius, 140.0, "the region radius is floored by the fix accuracy")
  }

  func testRearmUsesAFreshRegionIdentifierAndRemovesTheOldRegion() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    let oldId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    rig.executor.handleStationaryRegionExit(identifier: oldId, lastLocation: nil)
    await settle()
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.45012, longitude: 30.52342, accuracy: 8.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    let newId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    XCTAssertNotEqual(newId, oldId)
    XCTAssertTrue(rig.port.removedRegionIds.contains(oldId))
    XCTAssertEqual(rig.port.monitoredRegions.map(\.identifier), [newId])
  }

  func testAFailedRearmDropsTheStaleRegionAndIsRetried() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    let oldId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    let armedBefore = rig.port.armedRegions.count
    rig.executor.handleStationaryRegionExit(identifier: oldId, lastLocation: nil)
    await settle()
    rig.port.armResults = [false]
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.45012, longitude: 30.52342, accuracy: 8.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    XCTAssertEqual(rig.port.armedRegions.count, armedBefore + 2, "the failed re-arm is retried")
    let activeId = try XCTUnwrap(rig.executor.activeStationaryRegionId, "the executor must not keep a region it failed to arm")
    XCTAssertNotEqual(activeId, oldId)
    XCTAssertEqual(rig.port.monitoredRegions.map(\.identifier), [activeId])
    XCTAssertEqual(rig.port.armedRegions.last?.anchor.latitude, 50.45012)
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
  }

  func testRegionExitWhoseFreshFixIsInsideRearmsTheRegionAtThatFix() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    let regionId = try XCTUnwrap(rig.executor.activeStationaryRegionId)
    let armedBefore = rig.port.armedRegions.count
    rig.executor.handleStationaryRegionExit(identifier: regionId, lastLocation: nil)
    await settle()
    rig.hub.deliverLocations([
      LocationFix(latitude: 50.45012, longitude: 30.52342, accuracy: 8.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    XCTAssertFalse(rig.runtime.currentMotionState.isMoving)
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
    // The OS will not report another exit from the old region until the phone re-enters it: arm a new one.
    XCTAssertEqual(rig.port.armedRegions.count, armedBefore + 1)
    XCTAssertEqual(rig.port.armedRegions.last?.anchor.latitude, 50.45012)
  }

  func testSignificantChangeFarFromAPoorAnchorRestartsTracking() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 138)
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
    XCTAssertTrue(rig.executor.isSlcActive)
    rig.executor.handleSignificantLocationUpdate([
      LocationFix(latitude: 50.4600, longitude: 30.5234, accuracy: 65.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    XCTAssertTrue(rig.runtime.currentMotionState.isMoving)
    XCTAssertTrue(rig.executor.isContinuousStreamActive)
  }

  func testAnOldSignificantChangeFixFarAwayDoesNotStartATrip() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    rig.clock.now = 16_600_000
    rig.executor.handleSignificantLocationUpdate([
      LocationFix(latitude: 50.4560, longitude: 30.5234, accuracy: 3.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    XCTAssertFalse(rig.runtime.currentMotionState.isMoving, "where the phone was hours ago is no departure")
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
  }

  func testSignificantChangeInsideTheStationaryRegionKeepsTheEngineStationary() async throws {
    let rig = try await enterStationary(transitionFixAccuracy: 10)
    rig.executor.handleSignificantLocationUpdate([
      LocationFix(latitude: 50.45012, longitude: 30.52342, accuracy: 8.0, timestampMs: 900_000, elapsedRealtimeMs: 900_000)
    ])
    await settle()
    XCTAssertFalse(rig.runtime.currentMotionState.isMoving)
    XCTAssertEqual(rig.runtime.currentMotionState.phase, .stationary)
    XCTAssertFalse(rig.executor.isContinuousStreamActive)
  }
}
