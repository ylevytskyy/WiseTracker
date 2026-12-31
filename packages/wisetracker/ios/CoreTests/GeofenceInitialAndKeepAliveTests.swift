import XCTest

@testable import WiseTrackerCore

private let m = 180 / (Double.pi * 6_371_008.8)
private let t0: Int64 = 1_700_000_000_000

/// A fix `northM` metres north of the test geofence (centre 0,0; radius 100).
private func tfix(_ northM: Double, acc: Double = 10, t: Int64 = t0) -> TFix {
  TFix(lat: northM * m, lon: 0, accuracy: acc, timeMs: t)
}

final class FakeInitialStatePort: InitialStatePort, @unchecked Sendable {
  private let lock = NSLock()
  private var _calls: [[String]] = []
  var calls: [[String]] { lock.withLock { _calls } }
  func request(_ requestIds: [String]) { lock.withLock { _calls.append(requestIds) } }
}

final class FakeDwellKeepAlive: DwellKeepAlive, @unchecked Sendable {
  private let lock = NSLock()
  private var _updates: [Int64?] = []
  var updates: [Int64?] { lock.withLock { _updates } }
  func update(earliestDueAtMs: Int64?) { lock.withLock { _updates.append(earliestDueAtMs) } }
}

private final class Harness: @unchecked Sendable {
  let store = FakeTransitionStore()
  let events = FakeTransitionEvents()
  let fresh = FakeFreshFix()
  let log = FakeGeofenceLog()
  let state = FakeInitialStatePort()
  let keepAlive = FakeDwellKeepAlive()
  let now = Cell<Int64>(t0)
  let enabled = Cell(true)
  let option = Cell(true)
  let stale = Cell<[[String]]>([])
  let sinkLog = Cell<[(Int, TFix?)]>([])
  let service: GeofenceTransitionService

  init(initialCheck: InitialCheckMode = .OS_TRIGGER, mode: DwellMode = .TIMER, registry: GeofenceRegistry? = nil) {
    let now = self.now
    let enabled = self.enabled
    let option = self.option
    let stale = self.stale
    let ctx = GeofenceRecordContext(
      config: ConfigNormalizer.defaults(platform: .ios), enabled: true, isMoving: false, odometer: 0)
    service = GeofenceTransitionService(
      store: store, events: events, freshFix: fresh, contextProvider: { ctx }, dwellMode: mode,
      enabled: { enabled.value }, nowMs: { now.value }, onRecordInserted: {}, log: log, initialCheck: initialCheck,
      initialState: state, initialTriggerEntry: { option.value }, keepAlive: keepAlive,
      removeStale: { ids in stale.mutate { $0.append(ids) } }, registry: registry)
    let sinkLog = self.sinkLog
    service.sink = { gen, fix in sinkLog.mutate { $0.append((gen, fix)) } }
  }

  func deliverFresh(_ r: TFix?) async {
    fresh.complete(r)
    guard let (gen, fix) = sinkLog.value.last else { return XCTFail("the service never answered through its sink") }
    await service.onFreshFix(gen, fix)
  }

  func transition(_ action: TAction, _ fix: TFix?, id: Int64 = 1, settled: @escaping @Sendable () -> Void) async {
    await service.onTransition(
      GeofenceNativeTransition(requestIds: [GeofenceRequestId.of(id)], action: action, fix: fix, receivedAtMs: t0),
      settled: settled)
  }
}

private func req(_ id: Int64 = 1) -> String { GeofenceRequestId.of(id) }

final class GeofenceInitialAndKeepAliveTests: XCTestCase {
  // MARK: OS_TRIGGER

  func testOsTriggerPendingWithOptionTrueCommitsClearInitialOnly() async {
    let h = Harness()
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    XCTAssertEqual(h.store.commits.count, 1)
    let c = h.store.commits[0]
    XCTAssertTrue(c.clearInitialCheck)
    XCTAssertEqual(c.entryState, 0)
    XCTAssertEqual(c.hitsDelta, 0)
    XCTAssertTrue(c.records.isEmpty)
    XCTAssertEqual(h.fresh.requestCount, 0)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.store.rows[1]?.initialCheckPending, false)
  }

  func testOsTriggerPendingWithOptionFalseAsksForAFreshFixAndSavesInsideSilently() async {
    let h = Harness()
    h.option.value = false
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    XCTAssertEqual(h.fresh.requestCount, 1)
    XCTAssertTrue(h.store.commits.isEmpty)
    await h.deliverFresh(tfix(0))
    XCTAssertEqual(h.store.commits.count, 1)
    let c = h.store.commits[0]
    XCTAssertEqual(c.entryState, 1)
    XCTAssertEqual(c.hitsDelta, 0)
    XCTAssertTrue(c.records.isEmpty)
    XCTAssertTrue(c.clearInitialCheck)
    XCTAssertTrue(h.events.order.isEmpty, "no geofence event and no filter event")
    XCTAssertEqual(h.store.rows[1]?.initialCheckPending, false)
    XCTAssertTrue(h.log.lines.contains("geofence initial: request=\(req()) result=silent"), "\(h.log.lines)")
  }

  func testOsTriggerOutsideOrUnclearFreshFixClearsInitialAndKeepsStateOutside() async {
    for fix in [tfix(500), tfix(100, acc: 50)] {
      let h = Harness()
      h.option.value = false
      h.store.put(transitionRow())
      await h.service.onRegistered([1])
      await h.deliverFresh(fix)
      XCTAssertEqual(h.store.commits.count, 1)
      XCTAssertEqual(h.store.commits[0].entryState, 0)
      XCTAssertTrue(h.store.commits[0].clearInitialCheck)
      XCTAssertTrue(h.events.order.isEmpty)
    }
  }

  func testOsTriggerNullFreshFixLeavesTheCheckPending() async {
    let h = Harness()
    h.option.value = false
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    await h.deliverFresh(nil)
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertEqual(h.store.rows[1]?.initialCheckPending, true)
  }

  func testOsTriggerRowNoLongerPendingWhenTheFixArrivesIsLeftAlone() async {
    let h = Harness()
    h.option.value = false
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    h.store.put(transitionRow(initial: false))
    await h.deliverFresh(tfix(0))
    XCTAssertTrue(h.store.commits.isEmpty)
  }

  // MARK: REQUEST_STATE

  func testRequestStateAsksThePortForEveryNewlyRegisteredIdPendingOrNot() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.store.put(transitionRow(1))
    h.store.put(transitionRow(2, identifier: "b", initial: false))
    await h.service.onRegistered([1, 2])
    XCTAssertEqual(h.state.calls, [[req(1), req(2)]])
    XCTAssertTrue(h.store.commits.isEmpty)
  }

  func testAnAnswerForARequestThatWasNeverAskedIsIgnored() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.store.put(transitionRow())
    await h.service.onInitialState(req(), .INSIDE)
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertEqual(h.fresh.requestCount, 0)
    XCTAssertTrue(h.events.order.isEmpty)
  }

  func testAnAnswerIsMatchedOnlyOnce() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    await h.service.onInitialState(req(), .OUTSIDE)
    await h.service.onInitialState(req(), .INSIDE)
    XCTAssertEqual(h.fresh.requestCount, 0)
    XCTAssertEqual(h.store.commits.count, 1)
  }

  func testInsideWithOptionTrueTakesAFreshFixAndSendsEnter() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    await h.service.onInitialState(req(), .INSIDE)
    XCTAssertEqual(h.fresh.requestCount, 1)
    XCTAssertTrue(h.events.order.isEmpty)
    await h.deliverFresh(tfix(0))
    XCTAssertEqual(h.events.order, ["geofence"])
    XCTAssertEqual(h.events.geofence[0]["action"], .string("ENTER"))
    XCTAssertEqual(h.store.commits.last?.entryState, 1)
    XCTAssertEqual(h.store.commits.last?.clearInitialCheck, true)
  }

  func testInsideForANonPendingRowSendsEnterEvenWithOptionFalse() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.option.value = false
    h.store.put(transitionRow(initial: false))
    await h.service.onRegistered([1])
    await h.service.onInitialState(req(), .INSIDE)
    await h.deliverFresh(tfix(0))
    XCTAssertEqual(h.events.order, ["geofence"])
  }

  func testInsideWithOptionFalseAndPendingSavesInsideWithoutAFixOrAnEvent() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.option.value = false
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    await h.service.onInitialState(req(), .INSIDE)
    XCTAssertEqual(h.fresh.requestCount, 0)
    XCTAssertEqual(h.store.commits.count, 1)
    XCTAssertEqual(h.store.commits[0].entryState, 1)
    XCTAssertEqual(h.store.commits[0].hitsDelta, 0)
    XCTAssertTrue(h.store.commits[0].clearInitialCheck)
    XCTAssertTrue(h.events.order.isEmpty)
  }

  func testOutsideClearsTheInitialCheckOnly() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    await h.service.onInitialState(req(), .OUTSIDE)
    XCTAssertEqual(h.store.commits.count, 1)
    XCTAssertEqual(h.store.commits[0].entryState, 0)
    XCTAssertTrue(h.store.commits[0].clearInitialCheck)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.fresh.requestCount, 0)
  }

  func testUnknownKeepsTheCheckPending() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    await h.service.onInitialState(req(), .UNKNOWN)
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertEqual(h.store.rows[1]?.initialCheckPending, true)
    XCTAssertTrue(h.log.lines.contains("geofence initial: request=\(req()) result=unknown"), "\(h.log.lines)")
  }

  func testOnStoppedClearsTheAwaitedAnswers() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    await h.service.onStopped()
    await h.service.onInitialState(req(), .OUTSIDE)
    XCTAssertTrue(h.store.commits.isEmpty)
  }

  // MARK: completion

  func testSettledRunsOnceOnAnImmediatePath() async {
    let h = Harness()
    h.store.put(transitionRow())
    let n = Cell(0)
    await h.transition(.ENTER, tfix(0)) { n.mutate { $0 += 1 } }
    XCTAssertEqual(n.value, 1)
  }

  func testSettledWaitsForTheFreshFixThenRunsOnce() async {
    let h = Harness()
    h.store.put(transitionRow())
    let n = Cell(0)
    await h.transition(.ENTER, nil) { n.mutate { $0 += 1 } }
    XCTAssertEqual(n.value, 0)
    await h.deliverFresh(tfix(0))
    XCTAssertEqual(n.value, 1)
    XCTAssertEqual(h.events.order, ["geofence"], "the event went out before the completion")
  }

  func testSettledRunsOnceWhenTheFreshFixFails() async {
    let h = Harness()
    h.store.put(transitionRow())
    let n = Cell(0)
    await h.transition(.ENTER, nil) { n.mutate { $0 += 1 } }
    await h.deliverFresh(nil)
    XCTAssertEqual(n.value, 1)
  }

  func testSettledRunsOnceWhenStopHitsAParkedTransition() async {
    let h = Harness()
    h.store.put(transitionRow())
    let n = Cell(0)
    await h.transition(.ENTER, nil) { n.mutate { $0 += 1 } }
    await h.service.onStopped()
    XCTAssertEqual(n.value, 1)
    await h.service.onFreshFix(0, tfix(0))
    XCTAssertEqual(n.value, 1)
  }

  func testSettledRunsOnceForAnUnknownRequestId() async {
    let h = Harness()
    let n = Cell(0)
    await h.service.onTransition(
      GeofenceNativeTransition(requestIds: ["not-ours"], action: .ENTER, fix: tfix(0), receivedAtMs: t0),
      settled: { n.mutate { $0 += 1 } })
    XCTAssertEqual(n.value, 1)
  }

  func testSettledRunsOnceForATransitionWithSeveralParkedIds() async {
    let h = Harness()
    h.store.put(transitionRow(1))
    h.store.put(transitionRow(2, identifier: "b"))
    let n = Cell(0)
    await h.service.onTransition(
      GeofenceNativeTransition(requestIds: [req(1), req(2)], action: .ENTER, fix: nil, receivedAtMs: t0),
      settled: { n.mutate { $0 += 1 } })
    XCTAssertEqual(n.value, 0)
    await h.deliverFresh(tfix(0))
    XCTAssertEqual(n.value, 1)
  }

  func testSettledRunsOnceWhileStopped() async {
    let h = Harness()
    h.enabled.value = false
    let n = Cell(0)
    await h.transition(.ENTER, tfix(0)) { n.mutate { $0 += 1 } }
    XCTAssertEqual(n.value, 1)
  }

  // MARK: stopped

  func testATransitionAfterStopRemovesTheRegionAndTouchesNothing() async {
    let h = Harness()
    h.store.put(transitionRow())
    h.enabled.value = false
    await h.transition(.ENTER, tfix(0)) {}
    XCTAssertEqual(h.stale.value, [[req()]])
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertTrue(h.log.lines.contains("geofence transition dropped: stopped"))
  }

  func testAStateAnswerAfterStopRemovesTheRegionAndTouchesNothing() async {
    let h = Harness(initialCheck: .REQUEST_STATE)
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    h.enabled.value = false
    await h.service.onInitialState(req(), .INSIDE)
    XCTAssertEqual(h.stale.value, [[req()]])
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.fresh.requestCount, 0)
  }

  func testStaleRemovalNeverRemovesALiveRegistration() async {
    let registry = FakeGeofenceRegistry()
    registry.seed(1, .active)
    registry.seed(2, .adding)
    registry.seed(3, .removing)
    let h = Harness(registry: registry)
    h.enabled.value = false
    await h.service.onTransition(
      GeofenceNativeTransition(requestIds: [req(1), req(2), req(3), req(4)], action: .ENTER, fix: tfix(0), receivedAtMs: t0))
    XCTAssertEqual(h.stale.value, [[req(3), req(4)]], "only a REMOVING row and an unknown id may go")
    XCTAssertTrue(h.log.lines.contains("geofence stale removed: count=2 kept=2"), "\(h.log.lines)")
  }

  func testStaleRemovalWithOnlyLiveRegistrationsRemovesNothingAndSaysSo() async {
    let registry = FakeGeofenceRegistry()
    registry.seed(1, .active)
    let h = Harness(registry: registry)
    h.enabled.value = false
    await h.transition(.ENTER, tfix(0)) {}
    XCTAssertTrue(h.stale.value.isEmpty)
    XCTAssertTrue(h.log.lines.contains("geofence stale removed: count=0 kept=1"), "\(h.log.lines)")
  }

  func testAStateAnswerWhileStoppedKeepsALiveRegistration() async {
    let registry = FakeGeofenceRegistry()
    registry.seed(1, .active)
    let h = Harness(initialCheck: .REQUEST_STATE, registry: registry)
    h.store.put(transitionRow())
    await h.service.onRegistered([1])
    h.enabled.value = false
    await h.service.onInitialState(req(), .INSIDE)
    XCTAssertTrue(h.stale.value.isEmpty)
    XCTAssertTrue(h.log.lines.contains("geofence stale removed: count=0 kept=1"), "\(h.log.lines)")
  }

  func testAFreshFixAnswerWhileStoppedKeepsALiveRegistration() async {
    let registry = FakeGeofenceRegistry()
    registry.seed(1, .active)
    let h = Harness(registry: registry)
    h.store.put(transitionRow())
    await h.transition(.ENTER, nil) {}
    h.enabled.value = false
    await h.deliverFresh(tfix(0))
    XCTAssertTrue(h.stale.value.isEmpty)
    XCTAssertTrue(h.log.lines.contains("geofence stale removed: count=0 kept=1"), "\(h.log.lines)")
  }

  // MARK: fresh fix request errors

  func testAThrowingFreshFixRequestSettlesTheParkedTransitionAndLeavesTheNextRequestFree() async {
    let h = Harness()
    h.store.put(transitionRow())
    h.fresh.throwOnRequest = true
    let n = Cell(0)
    await h.transition(.ENTER, nil) { n.mutate { $0 += 1 } }
    XCTAssertEqual(n.value, 1, "settled as no fix")
    XCTAssertTrue(h.log.lines.contains("geofence fresh fix: result=error"), "\(h.log.lines)")
    XCTAssertTrue(h.log.lines.contains("geofence transition dropped: no fix id=1 action=ENTER"), "\(h.log.lines)")
    XCTAssertTrue(h.store.commits.isEmpty)
    h.fresh.throwOnRequest = false
    await h.transition(.ENTER, nil) { n.mutate { $0 += 1 } }
    XCTAssertEqual(h.fresh.requestCount, 1, "inFlight was reset, the next request goes out")
    await h.deliverFresh(tfix(0))
    XCTAssertEqual(n.value, 2)
    XCTAssertEqual(h.events.order, ["geofence"])
  }

  func testAThrowingFreshFixRequestForAnInitialCheckLeavesItPending() async {
    let h = Harness()
    h.option.value = false
    h.store.put(transitionRow())
    h.fresh.throwOnRequest = true
    await h.service.onRegistered([1])
    XCTAssertTrue(h.log.lines.contains("geofence fresh fix: result=error"), "\(h.log.lines)")
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertEqual(h.store.rows[1]?.initialCheckPending, true)
    h.fresh.throwOnRequest = false
    await h.service.onRegistered([1])
    XCTAssertEqual(h.fresh.requestCount, 1)
  }

  // MARK: dwell keep-alive

  func testEnterWithADwellUpdatesTheKeepAliveWithTheDueTime() async {
    let h = Harness()
    h.store.put(transitionRow(notifyDwell: true, delayMs: 60_000, initial: false))
    await h.transition(.ENTER, tfix(0)) {}
    XCTAssertEqual(h.keepAlive.updates.last, .some(t0 + 60_000))
  }

  func testTheKeepAliveIsClearedWhenTheDwellFires() async {
    let h = Harness()
    h.store.put(transitionRow(state: 1, notifyDwell: true, delayMs: 60_000, dwellDue: t0 + 60_000, initial: false))
    h.now.value = t0 + 61_000
    let f = tfix(0, t: t0 + 61_000)
    await h.service.onFix(GeofenceFix(lat: f.lat, lon: f.lon, accuracy: f.accuracy, monotonicMs: 1, timeMs: f.timeMs))
    XCTAssertEqual(h.events.geofence.first?["action"], .string("DWELL"))
    XCTAssertEqual(h.keepAlive.updates.last, .some(nil))
  }

  func testTheKeepAliveIsClearedOnAConfirmedExit() async {
    let h = Harness()
    h.store.put(transitionRow(state: 1, notifyDwell: true, delayMs: 60_000, dwellDue: t0 + 60_000, initial: false))
    await h.transition(.EXIT, tfix(500)) {}
    XCTAssertEqual(h.keepAlive.updates.last, .some(nil))
  }

  func testTheKeepAliveIsClearedOnStop() async {
    let h = Harness()
    await h.service.onStopped()
    XCTAssertEqual(h.keepAlive.updates, [nil])
  }

  func testCheckReportsTheEarliestDueTimeAcrossRows() async {
    let h = Harness()
    h.store.put(transitionRow(1, state: 1, notifyDwell: true, delayMs: 90_000, dwellDue: t0 + 90_000, initial: false))
    h.store.put(transitionRow(2, identifier: "b", state: 1, notifyDwell: true, delayMs: 30_000, dwellDue: t0 + 30_000, initial: false))
    await h.service.check()
    XCTAssertEqual(h.keepAlive.updates.last, .some(t0 + 30_000))
  }

  func testNativeDwellModeNeverCallsTheKeepAlive() async {
    let h = Harness(mode: .NATIVE)
    h.store.put(transitionRow(notifyDwell: true, delayMs: 60_000, initial: false))
    await h.transition(.ENTER, tfix(0)) {}
    await h.service.check()
    await h.service.onStopped()
    XCTAssertTrue(h.keepAlive.updates.isEmpty)
  }
}
