import XCTest

@testable import WiseTrackerCore

private let m = 180 / (Double.pi * 6_371_008.8)  // degrees per metre
private let t0: Int64 = 1_700_000_000_000

/// A fix \`northM\` metres north of the test geofence (centre 0,0; radius 100).
private func tfix(_ northM: Double, acc: Double = 10, t: Int64 = t0) -> TFix {
  TFix(lat: northM * m, lon: 0, accuracy: acc, timeMs: t)
}

/// d = 100 m, accuracy 50: neither clearly inside nor clearly outside.
private func unclear(t: Int64 = t0) -> TFix { tfix(100, acc: 50, t: t) }

private func config(persistMode: String? = nil, extras: [String: RuntimePayload]? = nil) -> NormalizedConfig {
  var incoming: [String: RuntimePayload] = [:]
  if let persistMode { incoming["persistMode"] = .string(persistMode) }
  if let extras { incoming["persistence"] = .object(["extras": .object(extras)]) }
  return ConfigNormalizer.commit(
    current: ConfigNormalizer.defaults(platform: .ios), incoming: incoming, reset: false, platform: .ios
  ).current
}

private final class Harness: @unchecked Sendable {
  let store: FakeTransitionStore
  let events = FakeTransitionEvents()
  let fresh = FakeFreshFix()
  let log = FakeGeofenceLog()
  let now = Cell<Int64>(t0)
  let enabled = Cell(true)
  let inserted = Cell(0)
  let sinkLog = Cell<[(Int, TFix?)]>([])
  let service: GeofenceTransitionService

  init(mode: DwellMode = .TIMER, config cfg: NormalizedConfig? = nil, trace: Cell<[String]> = Cell([])) {
    let store = FakeTransitionStore(trace: trace)
    self.store = store
    let now = self.now
    let enabled = self.enabled
    let inserted = self.inserted
    let ctx = GeofenceRecordContext(config: cfg ?? config(), enabled: true, isMoving: false, odometer: 42.5)
    service = GeofenceTransitionService(
      store: store, events: events, freshFix: fresh, contextProvider: { ctx }, dwellMode: mode,
      enabled: { enabled.value }, nowMs: { now.value }, onRecordInserted: { inserted.mutate { $0 += 1 } }, log: log)
    let sinkLog = self.sinkLog
    service.sink = { gen, fix in sinkLog.mutate { $0.append((gen, fix)) } }
  }

  func transition(
    _ action: TAction, _ fix: TFix?, id: Int64 = 1, received: Int64? = nil, initial: Bool = false
  ) async {
    await service.onTransition(
      GeofenceNativeTransition(
        requestIds: [GeofenceRequestId.of(id)], action: action, fix: fix, receivedAtMs: received ?? now.value,
        initial: initial))
  }

  /// Answers the oldest fresh-fix request and hands the result to the service as the coordinator would.
  func deliverFresh(_ r: TFix?) async {
    fresh.complete(r)
    guard let (gen, fix) = sinkLog.value.last else { return XCTFail("the service never answered through its sink") }
    await service.onFreshFix(gen, fix)
  }

  func runtimeFix(_ f: TFix, monotonic: Int64 = 7) -> GeofenceFix {
    GeofenceFix(lat: f.lat, lon: f.lon, accuracy: f.accuracy, monotonicMs: monotonic, timeMs: f.timeMs)
  }
}

private func lat(_ payload: [String: RuntimePayload]) -> Double? {
  guard case .object(let loc)? = payload["location"], case .object(let coords)? = loc["coords"],
    case .double(let v)? = coords["latitude"]
  else { return nil }
  return v
}

private func action(_ payload: [String: RuntimePayload]) -> String? {
  if case .string(let a)? = payload["action"] { return a }
  return nil
}

final class GeofenceTransitionServiceTests: XCTestCase {
  // MARK: 1-3 commit then event

  func testEnterWhileOutsideCommitsStateHitRecordAndSendsOneGeofenceEvent() async throws {
    let h = Harness()
    h.store.put(transitionRow(extras: ["k": .string("v")]))
    await h.transition(.ENTER, tfix(0))

    XCTAssertEqual(h.store.commits.count, 1)
    let c = h.store.commits[0]
    XCTAssertEqual(c.entryState, 1)
    XCTAssertEqual(c.hitsDelta, 1)
    XCTAssertEqual(c.stateUpdatedAtSec, t0 / 1000)
    XCTAssertEqual(c.records.count, 1)
    XCTAssertTrue(c.clearInitialCheck == false)
    XCTAssertEqual(h.store.rows[1]?.stored.hits, 1)
    XCTAssertEqual(h.inserted.value, 1)

    XCTAssertEqual(h.events.order, ["geofence"])
    let e = h.events.geofence[0]
    XCTAssertEqual(Set(e.keys), ["identifier", "action", "location", "extras", "timestamp"])
    XCTAssertEqual(e["identifier"], .string("home"))
    XCTAssertEqual(e["action"], .string("ENTER"))
    XCTAssertEqual(e["extras"], .object(["k": .string("v")]))
    guard case .object(let loc)? = e["location"], case .string(let uuid)? = loc["uuid"] else { return XCTFail("no location uuid") }
    XCTAssertEqual(uuid, c.records[0].uuid)
    XCTAssertEqual(c.records[0].source, .geofence)
    XCTAssertEqual(c.records[0].event, "geofence")
  }

  func testEnterWithNotifyOnEntryOffChangesStateOnly() async {
    let h = Harness()
    h.store.put(transitionRow(notifyEntry: false))
    await h.transition(.ENTER, tfix(0))
    XCTAssertEqual(h.store.commits.count, 1)
    XCTAssertEqual(h.store.commits[0].entryState, 1)
    XCTAssertEqual(h.store.commits[0].hitsDelta, 0)
    XCTAssertTrue(h.store.commits[0].records.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.store.rows[1]?.stored.hits, 0)
  }

  func testPersistModeLocationSendsTheEventWithoutARecordOrAutoSync() async {
    let h = Harness(config: config(persistMode: "Location"))
    h.store.put(transitionRow())
    await h.transition(.ENTER, tfix(0))
    XCTAssertEqual(h.events.order, ["geofence"])
    XCTAssertEqual(h.store.commits[0].hitsDelta, 1)
    XCTAssertTrue(h.store.commits[0].records.isEmpty)
    XCTAssertEqual(h.inserted.value, 0)
  }

  // MARK: 4 rejections

  func testADuplicateEnterCommitsNothingAndSendsALocationFilterEvent() async {
    let h = Harness()
    h.store.put(transitionRow(state: 1, initial: false))
    await h.transition(.ENTER, tfix(0, acc: 12))
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.geofence.isEmpty)
    XCTAssertEqual(h.events.filter.count, 1)
    let f = h.events.filter[0]
    XCTAssertEqual(f["reason"], .string("geofence-duplicate-enter"))
    XCTAssertEqual(f["trackingAccuracyThreshold"], .double(-1))
    XCTAssertEqual(f["accuracy"], .double(12))
    XCTAssertEqual(f["identifier"], .string("home"))
    XCTAssertEqual(f["action"], .string("ENTER"))
    XCTAssertNotNil(f["location"])
  }

  // MARK: 5-7 pending exit

  func testAnUnclearExitSavesBothPendingValuesAndRequestsOneFreshFix() async {
    let h = Harness()
    h.store.put(transitionRow(state: 1, initial: false))
    await h.transition(.EXIT, unclear())
    XCTAssertEqual(h.store.commits.count, 1)
    let c = h.store.commits[0]
    XCTAssertEqual(c.entryState, 2)
    XCTAssertEqual(c.pendingExitAtMs, t0)
    XCTAssertEqual(GeofencePendingJson.read(c.pendingExitJson), unclear())
    XCTAssertNil(c.stateUpdatedAtSec)
    XCTAssertEqual(h.fresh.requestCount, 1)
    XCTAssertTrue(h.events.order.isEmpty)

    h.now.value = t0 + 60_000
    await h.transition(.EXIT, unclear(t: t0 + 60_000))
    XCTAssertEqual(h.store.commits.count, 1, "a second unclear exit changes nothing")
    XCTAssertEqual(h.store.rows[1]?.pendingExitAtMs, t0, "the original deadline stays")
    XCTAssertEqual(h.fresh.requestCount, 1)
  }

  func testAFreshFixClearlyOutsideCompletesThePendingExitWithThatFix() async {
    let h = Harness()
    h.store.put(transitionRow(state: 1, initial: false))
    await h.transition(.EXIT, unclear())
    await h.deliverFresh(tfix(500, acc: 10, t: t0 + 2000))
    XCTAssertEqual(h.store.rows[1]?.stored.entryState, 0)
    XCTAssertNil(h.store.rows[1]?.pendingExitAtMs)
    XCTAssertNil(h.store.rows[1]?.pendingExitFix)
    XCTAssertEqual(h.events.order, ["geofence"])
    XCTAssertEqual(action(h.events.geofence[0]), "EXIT")
    XCTAssertEqual(try XCTUnwrap(lat(h.events.geofence[0])), 500 * m, accuracy: 1e-12)
  }

  func testAFreshFixClearlyInsideRejectsTheExitAsSpuriousAndClearsThePending() async {
    let h = Harness()
    h.store.put(transitionRow(state: 1, initial: false))
    await h.transition(.EXIT, unclear())
    await h.deliverFresh(tfix(0, acc: 10, t: t0 + 2000))
    XCTAssertEqual(h.store.rows[1]?.stored.entryState, 1)
    XCTAssertNil(h.store.rows[1]?.pendingExitAtMs)
    XCTAssertTrue(h.events.geofence.isEmpty)
    XCTAssertEqual(h.events.filter.count, 1)
    XCTAssertEqual(h.events.filter[0]["reason"], .string("geofence-spurious-exit"))
    XCTAssertEqual(h.events.filter[0]["action"], .string("EXIT"))
  }

  func testAFreshFixThatNeverCameLeavesTheExitPending() async {
    let h = Harness()
    h.store.put(transitionRow(state: 1, initial: false))
    await h.transition(.EXIT, unclear())
    await h.deliverFresh(nil)
    XCTAssertEqual(h.store.rows[1]?.stored.entryState, 2)
    XCTAssertEqual(h.store.commits.count, 1)
    XCTAssertTrue(h.events.order.isEmpty)
  }

  func testCheckCompletesAPendingExitAtExactlyFiveMinutesWithTheSavedFix() async {
    let h = Harness()
    let saved = unclear(t: t0 - 300_000)
    h.store.put(transitionRow(state: 2, pendingAt: t0 - 300_000, pendingFix: saved, initial: false))
    h.now.value = t0 - 1  // 299 999 ms after the deadline start
    await h.service.check()
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)

    h.now.value = t0
    await h.service.check()
    XCTAssertEqual(h.store.rows[1]?.stored.entryState, 0)
    XCTAssertEqual(h.events.order, ["geofence"])
    XCTAssertEqual(action(h.events.geofence[0]), "EXIT")
    XCTAssertEqual(try XCTUnwrap(lat(h.events.geofence[0])), 100 * m, accuracy: 1e-12)
  }

  // MARK: 8 missed visit

  func testAnExitWhileOutsideWithJournalProofCommitsEnterThenExitTogether() async {
    let h = Harness()
    h.store.put(transitionRow(state: 0, initial: false))
    h.store.path = [tfix(0, acc: 5, t: t0 - 60_000)]
    await h.transition(.EXIT, tfix(500, acc: 10, t: t0))
    XCTAssertEqual(h.store.commits.count, 1)
    XCTAssertEqual(h.store.commits[0].hitsDelta, 2)
    XCTAssertEqual(h.store.commits[0].records.count, 2)
    XCTAssertNil(h.store.commits[0].stateUpdatedAtSec)
    XCTAssertEqual(h.store.rows[1]?.stored.hits, 2)
    XCTAssertEqual(h.events.geofence.compactMap(action), ["ENTER", "EXIT"])
    XCTAssertEqual(try XCTUnwrap(lat(h.events.geofence[0])), 0, accuracy: 1e-12)
  }

  func testAnExitWhileOutsideWithoutJournalProofIsRejected() async {
    let h = Harness()
    h.store.put(transitionRow(state: 0, initial: false))
    await h.transition(.EXIT, tfix(500))
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.geofence.isEmpty)
    XCTAssertEqual(h.events.filter.first?["reason"], .string("geofence-no-path-evidence"))
  }

  // MARK: 9 journal

  func testOnFixAppendsUsableFixesToTheJournalAndSkipsUnusableOnes() async {
    let h = Harness()
    await h.service.onFix(h.runtimeFix(tfix(5, acc: 8, t: t0 - 1000), monotonic: 9))
    await h.service.onFix(GeofenceFix(lat: 0, lon: 0, accuracy: 0, monotonicMs: 1, timeMs: t0))
    await h.service.onFix(GeofenceFix(lat: 95, lon: 0, accuracy: 5, monotonicMs: 2, timeMs: t0))
    await h.service.onFix(GeofenceFix(lat: 1, lon: 2, accuracy: 5, monotonicMs: 3))  // no wall time: now
    XCTAssertEqual(
      h.store.appended,
      [
        .init(fix: tfix(5, acc: 8, t: t0 - 1000), monotonicMs: 9),
        .init(fix: TFix(lat: 1, lon: 2, accuracy: 5, timeMs: t0), monotonicMs: 3),
      ])
  }

  func testTheTriggerFixOfATransitionIsNeverAddedToTheJournal() async {
    let h = Harness()
    h.store.put(transitionRow())
    await h.transition(.ENTER, tfix(0))
    XCTAssertTrue(h.store.appended.isEmpty)
  }

  // MARK: 10 dwell

  func testTimerEnterStartsTheDwellAndADueClearlyInsideFixSendsDwellOnce() async {
    let h = Harness(mode: .TIMER)
    h.store.put(transitionRow(notifyDwell: true, delayMs: 60_000))
    await h.transition(.ENTER, tfix(0))
    XCTAssertEqual(h.store.commits[0].dwellDueAtMs, t0 + 60_000)
    XCTAssertEqual(h.events.geofence.compactMap(action), ["ENTER"])

    h.now.value = t0 + 59_999
    await h.service.onFix(h.runtimeFix(tfix(0, acc: 10, t: t0 + 59_999)))
    XCTAssertEqual(h.events.geofence.compactMap(action), ["ENTER"], "not due yet")

    h.now.value = t0 + 60_000
    await h.service.onFix(h.runtimeFix(tfix(0, acc: 10, t: t0 + 60_000)))
    XCTAssertEqual(h.events.geofence.compactMap(action), ["ENTER", "DWELL"])
    XCTAssertNil(h.store.rows[1]?.dwellDueAtMs)
    XCTAssertEqual(h.store.rows[1]?.stored.hits, 2)

    await h.service.onFix(h.runtimeFix(tfix(0, acc: 10, t: t0 + 61_000)))
    XCTAssertEqual(h.events.geofence.compactMap(action), ["ENTER", "DWELL"], "one DWELL per entry")
  }

  func testADueDwellWithAnUnclearFixCancelsTheDwellWithoutAnEvent() async {
    let h = Harness(mode: .TIMER)
    h.store.put(transitionRow(state: 1, notifyDwell: true, delayMs: 60_000, dwellDue: t0 - 1, initial: false))
    await h.service.onFix(h.runtimeFix(unclear()))
    XCTAssertNil(h.store.rows[1]?.dwellDueAtMs)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.store.rows[1]?.stored.hits, 0)
  }

  func testACheckWithADueDwellRequestsAFreshFixAndChangesNothing() async {
    let h = Harness(mode: .TIMER)
    h.store.put(transitionRow(state: 1, notifyDwell: true, delayMs: 60_000, dwellDue: t0 - 1, initial: false))
    await h.service.check()
    XCTAssertEqual(h.fresh.requestCount, 1)
    XCTAssertTrue(h.store.commits.isEmpty)
    await h.deliverFresh(tfix(0, acc: 10, t: t0 + 500))
    XCTAssertEqual(h.events.geofence.compactMap(action), ["DWELL"])
  }

  func testNativeModeNeverWritesADwellDeadline() async {
    let h = Harness(mode: .NATIVE)
    h.store.put(transitionRow(notifyDwell: true, delayMs: 60_000))
    await h.transition(.ENTER, tfix(0))
    XCTAssertNil(h.store.commits[0].dwellDueAtMs)
    XCTAssertEqual(h.events.geofence.compactMap(action), ["ENTER"])
  }

  // MARK: 11 transitions without a fix

  func testATransitionWithoutAFixWaitsForAFreshFixThenReplaysWithTheOriginalDeliveryTime() async {
    let h = Harness()
    h.store.put(transitionRow())
    await h.transition(.ENTER, nil, received: t0 - 5000)
    XCTAssertEqual(h.fresh.requestCount, 1)
    XCTAssertTrue(h.store.commits.isEmpty)

    await h.deliverFresh(tfix(0, acc: 10, t: t0 - 1000))
    XCTAssertEqual(h.store.commits.count, 1)
    XCTAssertEqual(h.store.inserted[0].insertedAtMs, t0 - 5000)
    XCTAssertEqual(h.store.inserted[0].occurredAtMs, t0 - 1000)
    XCTAssertEqual(h.events.geofence.compactMap(action), ["ENTER"])
  }

  func testAFreshFixThatFailsDropsTheParkedTransitionAndLogsItsIdAndAction() async {
    let h = Harness()
    h.store.put(transitionRow())
    await h.transition(.ENTER, nil)
    await h.deliverFresh(nil)
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertTrue(h.log.lines.contains { $0.contains("id=1") && $0.contains("ENTER") }, "\(h.log.lines)")
  }

  func testALateFreshFixAfterOnStoppedIsIgnored() async {
    let h = Harness()
    h.store.put(transitionRow())
    await h.transition(.ENTER, nil)
    await h.service.onStopped()
    await h.deliverFresh(tfix(0))
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertTrue(h.store.appended.isEmpty, "a stale answer must not even reach the journal")
  }

  func testATransitionFlaggedInitialCommitsWithTheInitialCheckCleared() async {
    let h = Harness()
    h.store.put(transitionRow(initial: true))
    await h.transition(.ENTER, tfix(0), initial: true)
    XCTAssertEqual(h.store.commits.count, 1)
    XCTAssertTrue(h.store.commits[0].clearInitialCheck)
    XCTAssertEqual(h.store.rows[1]?.initialCheckPending, false)
  }

  func testAFixCheckInNativeModeKeepsTheStoredDwellDeadline() async {
    let h = Harness(mode: .NATIVE)
    h.store.put(
      transitionRow(state: 2, notifyDwell: true, delayMs: 60_000, pendingAt: t0 - 1000, pendingFix: unclear(), dwellDue: 12_345, initial: false))
    await h.service.onFix(h.runtimeFix(tfix(500, acc: 10, t: t0)))  // clearly outside: the exit completes
    XCTAssertEqual(h.store.commits.count, 1)
    XCTAssertEqual(h.store.commits[0].entryState, 0)
    XCTAssertEqual(h.store.commits[0].dwellDueAtMs, 12_345, "native mode never writes the dwell deadline from a fix check")
  }

  func testMissedVisitEvidenceStopsAtTheTriggerFixTimeNotAtNow() async {
    let h = Harness()
    h.store.put(transitionRow(state: 0, initial: false))
    h.store.path = [tfix(0, acc: 5, t: t0 - 1000)]  // after the trigger fix, before now
    await h.transition(.EXIT, tfix(500, acc: 10, t: t0 - 5000))
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertEqual(h.events.filter.first?["reason"], .string("geofence-no-path-evidence"))
  }

  func testARepairedPendingRowCommitsWithBothPendingColumnsNull() async {
    let h = Harness()
    h.store.put(transitionRow(state: 2, pendingAt: t0 - 1000, pendingFix: nil, initial: false))  // JSON missing
    await h.transition(.ENTER, tfix(0))
    XCTAssertEqual(h.store.commits.count, 1)
    XCTAssertEqual(h.store.commits[0].entryState, 1)
    XCTAssertNil(h.store.commits[0].pendingExitAtMs)
    XCTAssertNil(h.store.commits[0].pendingExitJson)
  }

  func testCheckDoesNothingWhileStopped() async {
    let trace = Cell<[String]>([])
    let h = Harness(trace: trace)
    let saved = unclear(t: t0 - 300_000)
    h.store.put(transitionRow(state: 2, pendingAt: t0 - 300_000, pendingFix: saved, initial: false))
    h.enabled.value = false
    await h.service.check()
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertTrue(trace.value.isEmpty, "no store work while stopped: \(trace.value)")
    XCTAssertEqual(h.fresh.requestCount, 0)
  }

  // MARK: 12 drops and failures

  func testAnUnknownRequestIdAndAMissingRowSendNothing() async {
    let h = Harness()
    h.store.put(transitionRow())
    await h.service.onTransition(
      GeofenceNativeTransition(requestIds: ["not-ours"], action: .ENTER, fix: tfix(0), receivedAtMs: t0))
    await h.transition(.ENTER, tfix(0), id: 99)
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.log.lines.count, 2, "\(h.log.lines)")
  }

  func testAnUnusableTriggerFixIsDropped() async {
    let h = Harness()
    h.store.put(transitionRow())
    await h.transition(.ENTER, TFix(lat: 0, lon: 0, accuracy: 0, timeMs: t0))
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.fresh.requestCount, 0)
  }

  func testATransitionAfterStopIsDroppedAndLogged() async {
    let h = Harness()
    h.store.put(transitionRow())
    h.enabled.value = false
    await h.transition(.ENTER, tfix(0))
    XCTAssertTrue(h.store.commits.isEmpty)
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.log.lines, ["geofence transition dropped: stopped", "geofence stale removed: count=1 kept=0"])
  }

  func testARowThatVanishedBeforeTheCommitSendsNoEvent() async {
    let h = Harness()
    h.store.put(transitionRow())
    h.store.rowGone = true
    await h.transition(.ENTER, tfix(0))
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.inserted.value, 0)
    XCTAssertTrue(h.log.lines.contains("geofence row gone: id=1"), "\(h.log.lines)")
  }

  func testACommitFailureSendsNoEventAndLogsNoIdentifier() async {
    let h = Harness()
    h.store.put(transitionRow(identifier: "home-secret"))
    h.store.failCommit = true
    await h.transition(.ENTER, tfix(0))
    XCTAssertTrue(h.events.order.isEmpty)
    XCTAssertEqual(h.inserted.value, 0)
    XCTAssertTrue(h.log.lines.contains("geofence commit failed: id=1"), "\(h.log.lines)")
    XCTAssertFalse(h.log.lines.contains { $0.contains("home-secret") })
  }

  // MARK: 13 state_updated_at

  func testStateUpdatedAtMovesOnZeroToOneAndOneToZeroButNotOnOneToTwo() async {
    let h = Harness()
    h.store.put(transitionRow(state: 0, initial: false))
    await h.transition(.ENTER, tfix(0))
    XCTAssertEqual(h.store.commits[0].stateUpdatedAtSec, t0 / 1000)

    h.now.value = t0 + 10_000
    await h.transition(.EXIT, unclear(t: t0 + 10_000))  // 1 -> 2
    XCTAssertNil(h.store.commits[1].stateUpdatedAtSec)
    XCTAssertEqual(h.store.rows[1]?.stored.stateUpdatedAt, t0 / 1000)

    h.now.value = t0 + 20_000
    await h.deliverFresh(tfix(500, acc: 10, t: t0 + 20_000))  // 2 -> 0
    XCTAssertEqual(h.store.commits[2].stateUpdatedAtSec, (t0 + 20_000) / 1000)
  }
}
