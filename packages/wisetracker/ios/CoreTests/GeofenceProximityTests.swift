import XCTest

@testable import WiseTrackerCore

private final class FakeProximityPort: ProximityTriggerPort, @unchecked Sendable {
  private let lock = NSLock()
  private var _calls: [String] = []
  var calls: [String] { lock.withLock { _calls } }
  func clear() { lock.withLock { _calls = [] } }
  func arm(centreLat: Double?, centreLon: Double?, radiusM: Double, exitIfOutside: Bool) {
    let centre = (centreLat != nil && centreLon != nil) ? "\(centreLat!),\(centreLon!)" : "nil"
    lock.withLock { _calls.append("arm:\(centre),\(radiusM)\(exitIfOutside ? ",exit" : "")") }
  }
  func disarm() { lock.withLock { _calls.append("disarm") } }
}

final class GeofenceProximityTests: XCTestCase {
  private let state = FakeState()
  private let store = FakeStore()
  private let registry = FakeGeofenceRegistry()
  private let native = FakeNativeGeofences()
  private let events = FakeGeofenceEvents()
  private let log = FakeGeofenceLog()
  private let port = FakeProximityPort()
  private let fresh = FakeFreshFix()
  private let m = 180 / (Double.pi * 6_371_008.8)  // degrees per metre

  private let wallMs = Cell<Int64>(1_000_000)
  private let monotonicMs = Cell<Int64>(500_000)

  private func makeCoordinator(evaluationFix: FreshFixPort? = nil) -> GeofenceCoordinator {
    let wall = wallMs
    let mono = monotonicMs
    return GeofenceCoordinator(
      state: state, store: store, registry: registry,
      reconciler: GeofenceReconciler(registry: registry, native: native, events: events, log: log), log: log,
      proximity: port, evaluationFix: evaluationFix, nowWallMs: { wall.value }, nowMonotonicMs: { mono.value })
  }

  private func fix(_ northM: Double = 0, _ t: Int64 = 0) -> GeofenceFix {
    GeofenceFix(lat: northM * m, lon: 0, accuracy: 10, monotonicMs: t)
  }

  private func overCapacity() {
    state.set(mode: .geofences, cap: 1)
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 0.002)]
  }

  private func arm(_ northM: Double, _ radius: Double) -> String { "arm:\(northM * m),0.0,\(radius)" }

  func testOverCapacityInGeofencesModeArmsAtTheEvaluationCentreWithHalfTheProximityRadius() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0"])
    XCTAssertTrue(log.lines.contains("geofence proximity: armed"))
  }

  func testALargeProximityRadiusArmsAtHalfOfIt() async {
    overCapacity()
    state.set(prox: 6000)
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,3000.0"])
  }

  func testTheSameCentreAndRadiusDoNotArmTwice() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    c.request(fix(), force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0"])
  }

  func testAMovedCentreArmsAgain() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    c.request(fix(5000, 100_000), force: false)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", arm(5000, 500)])
  }

  func testAChangedRadiusArmsAgainAtTheSameCentre() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    state.set(prox: 4000)
    c.request(fix(), force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", "arm:0.0,0.0,2000.0"])
  }

  func testAtCapacityDisarmsOnceEvenWhenNothingWasArmedInThisProcess() async {
    state.set(mode: .geofences, cap: 2)
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 0.002)]
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    c.request(fix(), force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["disarm"])
    XCTAssertTrue(log.lines.contains("geofence proximity: disarmed"))
  }

  func testLocationModeDisarmsOnce() async {
    state.set(mode: .location, cap: 1)
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 0.002)]
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    c.request(fix(), force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["disarm"])
  }

  func testSwitchingFromGeofencesToLocationDisarmsAfterTheArm() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    state.set(mode: .location)
    c.request(nil, force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", "disarm"])
  }

  func testSwitchingBackToGeofencesKeepsTheRegisteredUserGeofencesAndArmsAgain() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    state.set(mode: .location)
    c.request(nil, force: true)
    await c.drain()
    state.set(mode: .geofences)
    c.request(nil, force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", "disarm", "arm:0.0,0.0,500.0"])
    XCTAssertEqual(native.addCalls, [[1]], "geofence 1 stays registered through both switches")
    XCTAssertTrue(native.removeCalls.isEmpty)
  }

  func testStopDisarmsAfterAnArm() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    c.stopAndReset()
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", "disarm"])
  }

  func testStopDisarmsInAFreshProcess() async {
    let c = makeCoordinator()
    c.stopAndReset()
    await c.drain()
    XCTAssertEqual(port.calls, ["disarm"])
  }

  func testAnEvaluationWhileDisabledDisarms() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    state.set(enabled: false)
    c.request(fix(), force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", "disarm"])
  }

  func testNeitherCoordinatesNorIdentifiersAreLogged() async {
    overCapacity()
    state.set(prox: 6000)
    let c = makeCoordinator()
    c.request(fix(1234, 1), force: false)
    await c.drain()
    for line in log.lines where line.hasPrefix("geofence proximity") {
      XCTAssertEqual(line, "geofence proximity: armed")
    }
  }

  // MARK: onProximityExit

  private func waitForFreshFixRequest() async {
    for _ in 0..<500 where fresh.requestCount == 0 { try? await Task.sleep(nanoseconds: 2_000_000) }
  }

  func testAProximityExitTakesOneFreshFixAndRunsAForcedEvaluationWithIt() async {
    state.set(mode: .geofences, cap: 1)
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 0.5)]
    let c = makeCoordinator(evaluationFix: fresh)
    c.request(fix(), force: false)
    await c.drain()
    XCTAssertEqual(native.addCalls, [[1]])
    c.onProximityExit()
    await waitForFreshFixRequest()
    XCTAssertEqual(fresh.requestCount, 1)
    fresh.complete(TFix(lat: 0.5, lon: 0, accuracy: 10, timeMs: 1_000))
    await c.drain()
    XCTAssertEqual(native.addCalls, [[1], [2]])
    XCTAssertTrue(log.lines.contains("geofence proximity exit"))
  }

  func testAProximityExitWithNoFreshFixForcesAnEvaluationWithTheLastFix() async {
    state.set(mode: .geofences, cap: 1)
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 0.5)]
    let c = makeCoordinator(evaluationFix: fresh)
    c.request(fix(), force: false)
    await c.drain()
    log.clear()
    c.onProximityExit()
    await waitForFreshFixRequest()
    fresh.complete(nil)
    await c.drain()
    XCTAssertEqual(log.lines.filter { $0.hasPrefix("geofence reconcile") }.count, 1, "forced although nothing differs")
    XCTAssertEqual(native.addCalls, [[1]])
  }

  func testAProximityExitWhoseFreshFixRequestThrowsFallsBackToTheLastFix() async {
    state.set(mode: .geofences, cap: 1)
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 0.5)]
    fresh.throwOnRequest = true
    let c = makeCoordinator(evaluationFix: fresh)
    c.request(fix(), force: false)
    await c.drain()
    log.clear()
    c.onProximityExit()
    await c.drain()
    XCTAssertEqual(log.lines.filter { $0.hasPrefix("geofence reconcile") }.count, 1)
  }

  func testAProximityExitWithoutAFreshFixPortForcesWithTheLastFix() async {
    state.set(mode: .geofences, cap: 1)
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 0.5)]
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    log.clear()
    c.onProximityExit()
    await c.drain()
    XCTAssertEqual(log.lines.filter { $0.hasPrefix("geofence reconcile") }.count, 1)
  }

  // MARK: review fixes (2026-12-05)

  func testOverCapacityWithNoFixArmsWithoutACentreAndNeverDisarms() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(nil, force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:nil,500.0"], "rule 1: the wake source stays on although there is no fix")
    c.request(nil, force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:nil,500.0"], "no second arm without a centre")
  }

  func testTheFirstFixAfterACentrelessArmArmsAtItsCentre() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(nil, force: true)
    await c.drain()
    c.request(fix(), force: false)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:nil,500.0", "arm:0.0,0.0,500.0"])
  }

  func testAProximityExitWithNoFreshFixMovesTheCentreToTheTriggerFix() async {
    overCapacity()
    let c = makeCoordinator(evaluationFix: fresh)
    c.request(fix(), force: false)
    await c.drain()
    let trigger = TFix(lat: 5000 * m, lon: 0, accuracy: 10, timeMs: 990_000)
    c.onProximityExit(trigger: trigger)
    await waitForFreshFixRequest()
    fresh.complete(nil)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", arm(5000, 500)])
  }

  func testAFreshFixWinsOverTheTriggerFix() async {
    overCapacity()
    let c = makeCoordinator(evaluationFix: fresh)
    c.request(fix(), force: false)
    await c.drain()
    c.onProximityExit(trigger: TFix(lat: 5000 * m, lon: 0, accuracy: 10, timeMs: 990_000))
    await waitForFreshFixRequest()
    fresh.complete(TFix(lat: 9000 * m, lon: 0, accuracy: 10, timeMs: 995_000))
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", arm(9000, 500)])
  }

  // Review fix rule 8: no usable fix, so the old centre is re-added with an initial exit (the device is already outside it).
  func testAProximityExitWithNoFixReArmsAtTheSameCentreWithAnInitialExit() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    c.onProximityExit()
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", "arm:0.0,0.0,500.0,exit"], "the spent exit is re-added")
  }

  func testAProximityExitWithAnUnusableTriggerFixCountsAsNoFix() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    c.onProximityExit(trigger: TFix(lat: 5000 * m, lon: 0, accuracy: 0, timeMs: 990_000))
    await c.drain()
    XCTAssertEqual(port.calls.last, "arm:0.0,0.0,500.0,exit")
  }

  func testTheThirdExitInARowWithoutAFixReArmsPlainlySoNoFixCannotLoop() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    for _ in 0..<3 {
      c.onProximityExit()
      await c.drain()
    }
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", "arm:0.0,0.0,500.0,exit", "arm:0.0,0.0,500.0,exit", "arm:0.0,0.0,500.0"])
    XCTAssertEqual(log.lines.filter { $0 == "geofence proximity: no fix after repeated exits" }.count, 1)
  }

  func testASpentExitReArmedByAnEvaluationWhoseOwnFixIsUnusableStillArmsWithAnInitialExit() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    store.failCandidates = true
    c.onProximityExit()
    await c.drain()
    store.failCandidates = false
    c.request(GeofenceFix(lat: 4000 * m, lon: 0, accuracy: 0, monotonicMs: 1), force: true)
    await c.drain()
    XCTAssertEqual(port.calls.last, "arm:0.0,0.0,500.0,exit")
  }

  func testStopAndResetClearsTheLoopGuard() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    for _ in 0..<2 {
      c.onProximityExit()
      await c.drain()
    }
    c.stopAndReset()
    await c.drain()
    c.request(nil, force: true)
    await c.drain()
    c.onProximityExit()
    await c.drain()
    XCTAssertEqual(port.calls.last, "arm:0.0,0.0,500.0,exit")
  }

  func testAUsableFixBetweenExitsResetsTheLoopGuard() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    for _ in 0..<2 {
      c.onProximityExit()
      await c.drain()
    }
    c.onFix(fix(0, 1))
    await c.drain()
    c.onProximityExit()
    await c.drain()
    XCTAssertEqual(port.calls.last, "arm:0.0,0.0,500.0,exit")
  }

  func testTheExitDoneCallbackRunsAfterTheEvaluationAndTheReArm() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    let seen = Cell<[String]>([])
    let done = XCTestExpectation(description: "done")
    let port = self.port
    c.onProximityExit {
      seen.value = port.calls
      done.fulfill()
    }
    await fulfillment(of: [done], timeout: 5)
    XCTAssertEqual(seen.value, ["arm:0.0,0.0,500.0", "arm:0.0,0.0,500.0,exit"])
  }

  // The stream fix 59 s after the exit fix's monotonic time is inside the 60 s window, 61 s after it is not: the exit fix must sit
  // exactly at now - age, else (no age or the wrong sign) the second stream fix would not evaluate.
  private func exitFixWindowPins(trigger: TFix, monotonicOfExitFix m0: Int64) async {
    state.set(mode: .geofences, cap: 1)
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 0.5)]
    let c = makeCoordinator()
    c.onProximityExit(trigger: trigger)
    await c.drain()
    XCTAssertEqual(native.addCalls, [[1]])
    store.rows = [sg(3, lat: 0.0005), sg(2, lat: 0.5)]
    c.onFix(GeofenceFix(lat: 0, lon: 0, accuracy: 10, monotonicMs: m0 + 59_000, timeMs: 1_059_000))
    await c.drain()
    XCTAssertEqual(native.addCalls, [[1]], "59 s after the exit fix: not due")
    c.onFix(GeofenceFix(lat: 0, lon: 0, accuracy: 10, monotonicMs: m0 + 61_000, timeMs: 1_061_000))
    await c.drain()
    XCTAssertEqual(native.addCalls.count, 2, "61 s after the exit fix: due")
  }

  func testATriggerFixIsPutOnTheMonotonicClockByItsAge() async {
    // 3 s old: monotonic 500_000 - 3_000 = 497_000 (not 0).
    await exitFixWindowPins(trigger: TFix(lat: 0, lon: 0, accuracy: 10, timeMs: 997_000), monotonicOfExitFix: 497_000)
  }

  func testAFutureTriggerFixCountsAsJustNow() async {
    // now - max(0, age) = 500_000.
    await exitFixWindowPins(trigger: TFix(lat: 0, lon: 0, accuracy: 10, timeMs: 1_005_000), monotonicOfExitFix: 500_000)
  }

  func testATriggerFixWithUnknownTimeCountsAsJustNow() async {
    await exitFixWindowPins(trigger: TFix(lat: 0, lon: 0, accuracy: 10, timeMs: 0), monotonicOfExitFix: 500_000)
  }

  func testAProximityExitWhoseEvaluationThrowsStillReArmsAtTheSameCentreOnTheNextEvaluation() async {
    overCapacity()
    let c = makeCoordinator()
    c.request(fix(), force: false)
    await c.drain()
    store.failCandidates = true
    c.onProximityExit()
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0"], "the failed evaluation armed nothing")
    store.failCandidates = false
    c.request(fix(), force: true)
    await c.drain()
    XCTAssertEqual(port.calls, ["arm:0.0,0.0,500.0", "arm:0.0,0.0,500.0"])
  }

  func testPreparingTheGeofencesStartArmsWithoutACentreWhenOverCapacity() async {
    overCapacity()
    state.set(mode: .location)
    let c = makeCoordinator()
    await c.prepareGeofenceWakeSource()
    XCTAssertEqual(port.calls, ["arm:nil,500.0"], "the state still says location: the plan is computed for geofences")
  }

  func testPreparingTheGeofencesStartDoesNothingAtCapacity() async {
    state.set(mode: .location, cap: 5)
    store.rows = [sg(1, lat: 0.001)]
    let c = makeCoordinator()
    await c.prepareGeofenceWakeSource()
    XCTAssertEqual(port.calls, [])
  }
}
