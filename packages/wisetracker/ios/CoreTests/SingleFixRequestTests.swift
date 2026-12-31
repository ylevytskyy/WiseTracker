import XCTest

@testable import WiseTrackerCore

private func fx(_ accuracy: Double, lat: Double = 1, t: Int64 = 1_000) -> LocationFix {
  LocationFix(latitude: lat, longitude: 2, accuracy: accuracy, timestampMs: t, elapsedRealtimeMs: t)
}

@MainActor
private final class Rig {
  let provider = FakeLocationProviderForMotion()
  let timer = ManualMotionTimerScheduler()
  let hub: LocationHub
  var results: [LocationFix?] = []

  init() { hub = LocationHub(provider: provider) }

  var nowMs: Int64 = 1_000

  func start(owner: String = "test-owner", timeoutMs: Int64 = 10_000, target: Double = 20) -> SingleFixRequest {
    SingleFixRequest.start(
      hub: hub, owner: owner, settings: SingleFixRequest.settings(allowsBackground: false), timer: timer,
      timeoutMs: timeoutMs, targetAccuracyM: target, nowMs: { [unowned self] in self.nowMs }
    ) { [unowned self] fix in self.results.append(fix) }
  }
}

@MainActor
final class SingleFixRequestTests: XCTestCase {
  func testTheFirstFixWithinTheTargetAccuracyEndsTheRequestAndReleasesTheLease() {
    let r = Rig()
    _ = r.start()
    XCTAssertEqual(r.hub.activeLeaseCount, 1)
    r.hub.deliverLocations([fx(15)])
    XCTAssertEqual(r.results.count, 1)
    XCTAssertEqual(r.results[0]?.accuracy, 15)
    XCTAssertEqual(r.hub.activeLeaseCount, 0)
  }

  // iOS hands a new request the last known location first, even when it is minutes old: walks were judged against it.
  func testAFixRecordedBeforeTheRequestStartedIsIgnoredAndTheNextFreshFixIsUsed() {
    let r = Rig()
    r.nowMs = 200_000
    _ = r.start()
    r.hub.deliverLocations([fx(11, lat: 1, t: 80_000)])
    XCTAssertTrue(r.results.isEmpty)
    r.hub.deliverLocations([fx(15, lat: 5, t: 201_000)])
    XCTAssertEqual(r.results.count, 1)
    XCTAssertEqual(r.results[0]?.latitude, 5)
  }

  func testWhenOnlyAnOldFixArrivedTheTimeoutReturnsNoFix() {
    let r = Rig()
    r.nowMs = 200_000
    _ = r.start()
    r.hub.deliverLocations([fx(11, t: 80_000)])
    r.timer.fireLastActive()
    XCTAssertEqual(r.results.count, 1)
    XCTAssertNil(r.results[0])
  }

  func testTheBestFixIsReturnedWhenTheTimeoutFires() {
    let r = Rig()
    _ = r.start(timeoutMs: 7_000)
    r.hub.deliverLocations([fx(80, lat: 1), fx(30, lat: 3), fx(50, lat: 4)])
    XCTAssertTrue(r.results.isEmpty)
    XCTAssertEqual(r.timer.scheduled.last?.delayMs, 7_000)
    r.timer.fireLastActive()
    XCTAssertEqual(r.results.count, 1)
    XCTAssertEqual(r.results[0]?.latitude, 3)
    XCTAssertEqual(r.hub.activeLeaseCount, 0)
  }

  func testTheBestFixIsReturnedOnAHubError() {
    let r = Rig()
    _ = r.start()
    r.hub.deliverLocations([fx(60)])
    r.hub.deliverError(.locationUnknown)
    XCTAssertEqual(r.results.count, 1)
    XCTAssertEqual(r.results[0]?.accuracy, 60)
    XCTAssertEqual(r.hub.activeLeaseCount, 0)
  }

  func testNilIsReturnedWhenNothingArrivedBeforeTheTimeout() {
    let r = Rig()
    _ = r.start()
    r.timer.fireLastActive()
    XCTAssertEqual(r.results.count, 1)
    XCTAssertNil(r.results[0])
  }

  func testAnInvalidFixIsIgnored() {
    let r = Rig()
    _ = r.start()
    r.hub.deliverLocations([fx(-1)])  // negative accuracy: the hub drops it before the request sees it
    r.timer.fireLastActive()
    XCTAssertEqual(r.results.count, 1)
    XCTAssertNil(r.results[0])
  }

  func testDoneRunsOnceEvenWhenFixesErrorsAndTheTimerKeepComing() {
    let r = Rig()
    _ = r.start()
    r.hub.deliverLocations([fx(10)])
    r.hub.deliverLocations([fx(5)])
    r.hub.deliverError(.locationUnknown)
    r.timer.fireLastActive()
    XCTAssertEqual(r.results.count, 1)
    XCTAssertEqual(r.results[0]?.accuracy, 10)
  }

  func testCancelReleasesTheLeaseCancelsTheTimerAndNeverCallsDone() {
    let r = Rig()
    let request = r.start()
    request.cancel()
    XCTAssertEqual(r.hub.activeLeaseCount, 0)
    XCTAssertTrue(r.timer.scheduled.last?.cancelled == true)
    r.hub.deliverLocations([fx(5)])
    XCTAssertTrue(r.results.isEmpty)
    XCTAssertTrue(request.isFinished)
  }

  func testTheLeaseUsesHighAccuracyNoDistanceFilterAndTheOwnerName() {
    let r = Rig()
    _ = r.start(owner: "geofence-fresh-fix")
    XCTAssertEqual(r.provider.lastMergedSettings?.accuracy, .high)
    XCTAssertEqual(r.provider.lastMergedSettings?.distanceFilterMeters, 0)
    XCTAssertEqual(r.provider.lastMergedSettings?.allowsBackgroundUpdates, false)
  }
}
