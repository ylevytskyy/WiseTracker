import XCTest

@testable import WiseTrackerCore

final class FakeState: GeofenceStateProvider, @unchecked Sendable {
  private let lock = NSLock()
  private var v = (enabled: true, mode: GeofenceTrackingMode.location, prox: 1000.0, cap: 20, epoch: "e1", maxR: Double?.none)
  var enabled: Bool { get async { lock.withLock { v.enabled } } }
  var trackingMode: GeofenceTrackingMode { get async { lock.withLock { v.mode } } }
  var proximityRadius: Double { get async { lock.withLock { v.prox } } }
  func capacity() async -> Int { lock.withLock { v.cap } }
  func epoch() async -> String { lock.withLock { v.epoch } }
  func maxRegisterableRadius() async -> Double? { lock.withLock { v.maxR } }
  func set(enabled: Bool? = nil, mode: GeofenceTrackingMode? = nil, cap: Int? = nil, maxR: Double? = nil, prox: Double? = nil) {
    lock.withLock {
      if let prox { v.prox = prox }
      if let maxR { v.maxR = maxR }
      if let enabled { v.enabled = enabled }
      if let mode { v.mode = mode }
      if let cap { v.cap = cap }
    }
  }
}

final class FakeStore: GeofenceStore, @unchecked Sendable {
  private let lock = NSLock()
  private var _rows: [StoredGeofence] = []
  private var _candidateCalls = 0
  private var _failCandidates = false
  private var _lastBoxes: [LatLonRange] = []
  var rows: [StoredGeofence] { get { lock.withLock { _rows } } set { lock.withLock { _rows = newValue } } }
  var failCandidates: Bool { get { lock.withLock { _failCandidates } } set { lock.withLock { _failCandidates = newValue } } }
  var candidateCalls: Int { lock.withLock { _candidateCalls } }
  var lastBoxes: [LatLonRange] { lock.withLock { _lastBoxes } }

  func count() async throws -> Int { rows.count }
  func all() async throws -> [StoredGeofence] { rows.sorted { $0.id < $1.id } }
  func maxRadius() async throws -> Double { rows.map { $0.definition.radius }.max() ?? 0 }
  func candidates(_ boxes: [LatLonRange]) async throws -> [StoredGeofence] {
    if failCandidates { throw NSError(domain: "FakeStore", code: 1) }
    lock.withLock {
      _candidateCalls += 1
      _lastBoxes = boxes
    }
    return rows.filter { r in
      r.entryState != 0
        || boxes.contains {
          r.definition.latitude >= $0.minLat && r.definition.latitude <= $0.maxLat && r.definition.longitude >= $0.minLon
            && r.definition.longitude <= $0.maxLon
        }
    }
  }
}

/// A one-shot gate a test opens to release a suspended port call.
private final class Gate: @unchecked Sendable {
  private let lock = NSLock()
  private var opened = false
  private var waiters: [CheckedContinuation<Void, Never>] = []
  func wait() async {
    await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in
      let resume = lock.withLock { () -> Bool in
        if opened { return true }
        waiters.append(k)
        return false
      }
      if resume { k.resume() }
    }
  }
  func open() {
    let ws = lock.withLock { () -> [CheckedContinuation<Void, Never>] in
      opened = true
      defer { waiters = [] }
      return waiters
    }
    ws.forEach { $0.resume() }
  }
}

final class GeofenceCoordinatorTests: XCTestCase {
  private let state = FakeState()
  private let store = FakeStore()
  private let registry = FakeGeofenceRegistry()
  private let native = FakeNativeGeofences()
  private let events = FakeGeofenceEvents()
  private let log = FakeGeofenceLog()
  private var coordinator: GeofenceCoordinator!
  private let m = 180 / (Double.pi * 6_371_008.8)  // degrees per metre

  override func setUp() {
    coordinator = GeofenceCoordinator(
      state: state, store: store, registry: registry,
      reconciler: GeofenceReconciler(registry: registry, native: native, events: events, log: log), log: log)
  }

  private func fix(_ northM: Double = 0, _ t: Int64 = 0, acc: Double = 10) -> GeofenceFix {
    GeofenceFix(lat: northM * m, lon: 0, accuracy: acc, monotonicMs: t)
  }

  private func ev(_ on: [Int64], _ off: [String] = []) -> FakeGeofenceEvents.Event { .init(on: on, off: off) }
  private var reconcileLines: Int { log.lines.filter { $0.hasPrefix("geofence reconcile") }.count }

  func testARequestReturnsWithoutWaitingForTheEvaluation() async {
    store.rows = [sg(1, lat: 0.001)]
    let gate = Gate()
    native.beforeAdd = { await gate.wait() }
    coordinator.request(fix(), force: false)  // returns although the native add will suspend
    gate.open()
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
  }

  func testARequestDoesNotBlockWhileAPortCallIsSuspended() async {
    store.rows = [sg(1, lat: 0.001)]
    let gate = Gate()
    native.beforeAdd = { await gate.wait() }
    coordinator.request(fix(), force: false)
    coordinator.onFix(fix(5000, 100_000))
    coordinator.removeAll()
    coordinator.stopAndReset()
    // The add may be suspended; nothing above waited, and nothing has been removed yet.
    XCTAssertTrue(native.removeCalls.isEmpty)
    gate.open()
    await coordinator.drain()
    XCTAssertFalse(native.removeCalls.isEmpty)
  }

  func testDisabledDoesASilentCleanup() async {
    registry.seed(1, .active)
    state.set(enabled: false)
    coordinator.request(fix(), force: true)
    await coordinator.drain()
    XCTAssertTrue(registry.rowList.isEmpty)
    XCTAssertTrue(events.events.isEmpty)
  }

  func testNoFixAndNotUseAllDoesNotReconcileAndKeepsRegistrations() async {
    registry.seed(1, .active)
    store.rows = [sg(2)]
    state.set(cap: 5)
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertTrue(native.addCalls.isEmpty)
    XCTAssertTrue(native.removeCalls.isEmpty)
    XCTAssertEqual(registry.state(1), .active)
  }

  func testAForcedRequestSkippedForNoFixForcesTheEvaluationOfTheNextFix() async {
    // Relaunch: rows already match what the fix selects, but the launch evaluation was forced (decision 8).
    store.rows = [sg(1, lat: 0.001)]
    registry.seed(1, .active)
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertEqual(reconcileLines, 0)
    coordinator.onFix(fix(0, 1_000))
    await coordinator.drain()
    XCTAssertEqual(reconcileLines, 1)
    log.clear()
    coordinator.onFix(fix(0, 70_000))  // the deferred force is spent: a later matching evaluation stays quiet
    await coordinator.drain()
    XCTAssertEqual(reconcileLines, 0)
  }

  func testGeofencesModeWithCountWithinCapacityRegistersAllWithoutAFix() async {
    state.set(mode: .geofences)
    store.rows = [sg(2, lat: 40), sg(1, lat: -40)]
    coordinator.request(nil, force: false)
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1, 2]])
    XCTAssertEqual(store.candidateCalls, 0)
    XCTAssertEqual(events.events, [ev([1, 2])])
  }

  func testGeofencesModeWithCountAboveCapacitySelectsNearTheFix() async {
    state.set(mode: .geofences, cap: 1)
    store.rows = [sg(1, lat: 40), sg(2, lat: 0.001)]
    coordinator.request(fix(), force: false)
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[2]])
  }

  func testRegistrationsAreKeptWhenNothingChangedAndForceIsFalse() async {
    store.rows = [sg(1, lat: 0.001)]
    coordinator.request(fix(), force: false)
    await coordinator.drain()
    native.clearCalls()
    events.clear()
    log.clear()
    coordinator.request(fix(), force: false)
    await coordinator.drain()
    XCTAssertEqual(reconcileLines, 0)
    XCTAssertTrue(events.events.isEmpty)
  }

  func testForceReconcilesEvenWhenTheSetsMatch() async {
    store.rows = [sg(1, lat: 0.001)]
    coordinator.request(fix(), force: false)
    await coordinator.drain()
    log.clear()
    coordinator.request(fix(), force: true)
    await coordinator.drain()
    XCTAssertEqual(reconcileLines, 1)
  }

  func testRequestsCoalesceKeepingTheNewestFixAndTheOrOfForce() async {
    store.rows = [sg(1, lat: 0.001)]
    let gate = Gate()
    native.beforeAdd = { await gate.wait() }
    coordinator.request(fix(), force: false)  // runs first and suspends inside the native add
    for _ in 0..<200 where native.addCalls.isEmpty { try? await Task.sleep(nanoseconds: 10_000_000) }
    XCTAssertEqual(native.addCalls, [[1]])
    native.beforeAdd = nil
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 1.0)]
    log.clear()
    coordinator.request(fix(0, 1), force: true)
    coordinator.request(fix(111_195, 2), force: false)  // about 1 degree north, near geofence 2
    gate.open()
    await coordinator.drain()
    // One merged evaluation at the newest fix (geofence 2 replaces 1); a forced one that did not merge would also run at fix 1.
    XCTAssertEqual(native.addCalls, [[1], [2]])
    XCTAssertEqual(store.candidateCalls, 2)
    XCTAssertEqual(reconcileLines, 2)  // the first (suspended) evaluation's, then the one merged evaluation
    XCTAssertEqual(registry.ids, [2])
  }

  func testARequestArrivingWhileOneRunsIsEvaluatedAfterwards() async {
    store.rows = [sg(1, lat: 0.001)]
    coordinator.request(fix(), force: false)
    await coordinator.drain()
    store.rows = [sg(1, lat: 0.001), sg(3, lat: 0.002)]
    coordinator.request(fix(), force: false)
    coordinator.request(fix(), force: false)
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1], [3]])
  }

  func testOnFixOf1800MetresIn30SecondsTriggersAnEvaluation() async {
    store.rows = [sg(1, lat: 0), sg(2, lat: 0.0162, radius: 50)]
    coordinator.onFix(fix(0, 1_000))
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
    native.clearCalls()
    store.rows = store.rows + [sg(3, lat: 0.0162)]
    coordinator.onFix(fix(1800, 31_000))
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[2, 3]])
  }

  func testOnFix59SecondsAndAShortMoveDoesNotTrigger() async {
    store.rows = [sg(1, lat: 0)]
    coordinator.onFix(fix(0, 1_000))
    await coordinator.drain()
    native.clearCalls()
    store.rows = store.rows + [sg(2, lat: 0)]
    coordinator.onFix(fix(10, 60_000))
    await coordinator.drain()
    XCTAssertTrue(native.addCalls.isEmpty)
  }

  func testStopAndResetClearsWithOneEmptyEventAndMakesTheNextFixEvaluate() async {
    store.rows = [sg(1, lat: 0)]
    coordinator.onFix(fix(0, 1_000))
    await coordinator.drain()
    events.clear()
    coordinator.stopAndReset()
    await coordinator.drain()
    XCTAssertTrue(registry.rowList.isEmpty)
    XCTAssertEqual(events.events, [ev([])])
    native.clearCalls()
    coordinator.onFix(fix(0, 2_000))  // no movement and under 60 s, but the last evaluation was reset
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
  }

  func testRemoveAllClearsWithOneEmptyEvent() async {
    registry.seed(1, .active)
    coordinator.removeAll()
    await coordinator.drain()
    XCTAssertTrue(registry.rowList.isEmpty)
    XCTAssertEqual(events.events, [ev([])])
  }

  func testTheBoxQueryUsesSearchRadiusPlusTheLargestStoredRadius() async {
    store.rows = [sg(1, lat: 0, radius: 4000)]
    coordinator.request(fix(acc: 100), force: false)
    await coordinator.drain()
    let box = store.lastBoxes.first
    XCTAssertEqual(store.lastBoxes.count, 1)
    XCTAssertEqual(box?.maxLat ?? -1, (1000 + 100 + 4000) * m, accuracy: 1e-6)
  }

  func testAnUnusableFixIsNotRememberedAsTheLastFix() async {
    store.rows = [sg(1, lat: 0.001)]
    coordinator.onFix(GeofenceFix(lat: 0, lon: 0, accuracy: 0, monotonicMs: 1_000))  // accuracy 0: unusable
    coordinator.onFix(GeofenceFix(lat: 95, lon: 0, accuracy: 10, monotonicMs: 2_000))  // latitude out of range
    coordinator.onFix(GeofenceFix(lat: .nan, lon: 0, accuracy: 10, monotonicMs: 3_000))
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertTrue(native.addCalls.isEmpty, "no usable fix yet, so nothing is evaluated")

    coordinator.onFix(fix(0, 4_000))  // a usable fix is stored (and evaluates)
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
    native.clearCalls()
    coordinator.onFix(GeofenceFix(lat: 0, lon: 0, accuracy: -1, monotonicMs: 5_000))  // unusable: must not replace it
    store.rows = [sg(1, lat: 0.001), sg(2, lat: 0.002)]
    coordinator.request(nil, force: false)
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[2]], "the earlier usable fix is still used")
  }

  func testAPortThatThrowsDoesNotStopTheNextJob() async {
    store.rows = [sg(1, lat: 0.001)]
    native.throwOnAdd = true
    coordinator.request(fix(), force: false)
    await coordinator.drain()
    native.throwOnAdd = false
    coordinator.request(fix(), force: false)
    await coordinator.drain()
    XCTAssertEqual(registry.state(1), .active)
  }

  func testCoalescingOrsForceSoALaterNonForcedRequestStillReconcilesMatchingSets() async {
    store.rows = [sg(1, lat: 0.001)]
    let gate = Gate()
    native.beforeAdd = { await gate.wait() }
    coordinator.request(fix(), force: false)  // runs first and suspends inside the native add
    for _ in 0..<200 where native.addCalls.isEmpty { try? await Task.sleep(nanoseconds: 10_000_000) }
    XCTAssertEqual(native.addCalls, [[1]])
    native.beforeAdd = nil
    log.clear()
    coordinator.request(fix(0, 1), force: true)
    coordinator.request(fix(0, 2), force: false)
    gate.open()
    await coordinator.drain()
    // Registry already matches desired after the first evaluation, so only the merged force can cause the second reconcile.
    XCTAssertEqual(reconcileLines, 2)
  }

  func testAStopAndResetQueuedAfterOnFixRunsAfterItsEvaluation() async {
    store.rows = [sg(1, lat: 0.001)]
    coordinator.onFix(fix(0, 1_000))
    coordinator.stopAndReset()
    await coordinator.drain()
    XCTAssertEqual(events.events, [ev([1]), ev([])])
    XCTAssertTrue(registry.rowList.isEmpty)
  }

  // MARK: slice 10.1c

  func testStopAndResetRunsBeforeClearFirstAndThenClears() async {
    registry.seed(1, .active)
    let removedWhenBeforeClearRan = Locked<Bool?>(nil)
    coordinator.stopAndReset(beforeClear: { [native] in
      removedWhenBeforeClearRan.set(!native.removeCalls.isEmpty)
    })
    await coordinator.drain()
    XCTAssertEqual(removedWhenBeforeClearRan.get(), false, "beforeClear must run before any native removal")
    XCTAssertTrue(registry.rowList.isEmpty)
    XCTAssertEqual(events.events, [ev([])])
  }

  func testAThrowingBeforeClearIsLoggedAndTheClearStillRuns() async {
    registry.seed(1, .active)
    coordinator.stopAndReset(beforeClear: { throw FakeBoom() })
    await coordinator.drain()
    XCTAssertTrue(registry.rowList.isEmpty)
    XCTAssertEqual(events.events, [ev([])])
    XCTAssertTrue(log.lines.contains { $0.hasPrefix("geofence task failed") })
  }

  func testStopAndResetWithBeforeClearStillForgetsTheLastEvaluation() async {
    store.rows = [sg(1, lat: 0)]
    coordinator.onFix(fix(0, 1_000))
    await coordinator.drain()
    coordinator.stopAndReset(beforeClear: {})
    await coordinator.drain()
    native.clearCalls()
    coordinator.onFix(fix(0, 2_000))
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
  }

  func testAGeofenceLargerThanTheMaxRegisterableRadiusIsNeverRegisteredAndLoggedOncePerId() async {
    state.set(maxR: 500)
    store.rows = [sg(1, lat: 0.001, radius: 100), sg(5, lat: 0.001, radius: 1_000), sg(6, lat: 0.001, radius: 2_000)]
    coordinator.request(fix(), force: true)
    await coordinator.drain()
    coordinator.request(fix(0, 1), force: true)
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
    let tooLarge = log.lines.filter { $0.contains("too large") }
    XCTAssertEqual(tooLarge.count, 2)
    XCTAssertTrue(tooLarge.contains { $0.contains("id=5") })
    XCTAssertTrue(tooLarge.contains { $0.contains("id=6") })
  }

  func testTheTooLargeLogAlsoCoversTheAllFitPathInGeofencesMode() async {
    state.set(mode: .geofences, maxR: 500)
    store.rows = [sg(1, radius: 100), sg(5, radius: 1_000)]
    coordinator.request(nil, force: true)
    await coordinator.drain()
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
    XCTAssertEqual(log.lines.filter { $0.contains("too large") && $0.contains("id=5") }.count, 1)
  }

  func testNothingIsLoggedTooLargeWithoutAMaxRegisterableRadius() async {
    store.rows = [sg(5, lat: 0.001, radius: 50_000)]
    coordinator.request(fix(), force: true)
    await coordinator.drain()
    XCTAssertFalse(log.lines.contains { $0.contains("too large") })
    XCTAssertEqual(native.addCalls, [[5]])
  }
}

private final class Locked<T>: @unchecked Sendable {
  private let lock = NSLock()
  private var value: T
  init(_ value: T) { self.value = value }
  func get() -> T { lock.withLock { value } }
  func set(_ v: T) { lock.withLock { value = v } }
}

final class GeofenceRuntimeTests: XCTestCase {
  private let state = FakeState()
  private let store = FakeStore()
  private let registry = FakeGeofenceRegistry()
  private let native = FakeNativeGeofences()
  private let events = FakeGeofenceEvents()
  private let log = FakeGeofenceLog()
  private let order = Locked<[String]>([])
  private var coordinator: GeofenceCoordinator!
  private var runtime: GeofenceRuntime!

  override func setUp() {
    coordinator = GeofenceCoordinator(
      state: state, store: store, registry: registry,
      reconciler: GeofenceReconciler(registry: registry, native: native, events: events, log: log), log: log)
    runtime = GeofenceRuntime(
      coordinator: coordinator,
      resetStates: { [order, native] in
        order.set(order.get() + ["reset:removeCallsSoFar=\(native.removeCalls.count)"])
      })
  }

  private func ev(_ on: [Int64], _ off: [String] = []) -> FakeGeofenceEvents.Event { .init(on: on, off: off) }

  func testAChangedWriteForcesAnEvaluationWithoutAFix() async {
    state.set(mode: .geofences)
    store.rows = [sg(1)]
    runtime.handle(.changed)
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
    XCTAssertEqual(events.events, [ev([1])])
  }

  func testOnForceForcesAnEvaluationEvenWhenTheRegistrationsAlreadyMatch() async {
    state.set(mode: .geofences)
    store.rows = [sg(1)]
    runtime.onForce()
    await coordinator.drain()
    log.clear()
    runtime.onForce()
    await coordinator.drain()
    XCTAssertEqual(log.lines.filter { $0.hasPrefix("geofence reconcile") }.count, 1)
  }

  func testRemovedAllClearsEveryRegistrationWithOneEmptyEvent() async {
    registry.seed(1, .active)
    runtime.handle(.removedAll)
    await coordinator.drain()
    XCTAssertTrue(registry.rowList.isEmpty)
    XCTAssertEqual(native.removeCalls, [[GeofenceRequestId.of(1)]])
    XCTAssertEqual(events.events, [ev([])])
  }

  func testOnFixFeedsTheCoordinatorsTrigger() async {
    store.rows = [sg(1, lat: 0.001)]
    runtime.onFix(GeofenceFix(lat: 0, lon: 0, accuracy: 10, monotonicMs: 1_000))
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
  }

  func testOnStoppedResetsStatesThenClearsEverythingWithOneEmptyEvent() async {
    registry.seed(1, .active)
    runtime.onStopped()
    await coordinator.drain()
    XCTAssertEqual(order.get(), ["reset:removeCallsSoFar=0"])
    XCTAssertTrue(registry.rowList.isEmpty)
    XCTAssertEqual(events.events, [ev([])])
  }

  func testTheChangeEventPayloadHasFullObjectsForOnAndIdentifiersForOff() {
    let row = sg(7, lat: 1.5, radius: 80, identifier: "home")
    let payload = GeofenceChangeEvent.payload(on: [row], off: ["old-a", "old-b"])
    XCTAssertEqual(GeofenceChangeEvent.name, "geofenceschange")
    XCTAssertEqual(
      payload,
      .object([
        "on": .array([.object(GeofencePayload.of(row))]),
        "off": .array([.string("old-a"), .string("old-b")]),
      ]))
    guard case .object(let o) = payload, case .array(let on) = o["on"], case .object(let first) = on[0] else {
      return XCTFail("shape")
    }
    XCTAssertEqual(first["identifier"], .string("home"))
    XCTAssertEqual(first["radius"], .double(80))
  }

  func testAnEmptyChangeEventPayloadHasEmptyArrays() {
    XCTAssertEqual(GeofenceChangeEvent.payload(on: [], off: []), .object(["on": .array([]), "off": .array([])]))
  }

  func testAnEvaluationQueuedAfterStopSeesDisabledAndReconcilesToEmptySilently() async {
    registry.seed(1, .active)
    state.set(enabled: false)
    runtime.onStopped()
    runtime.onForce()
    await coordinator.drain()
    XCTAssertEqual(events.events, [ev([])])
    XCTAssertTrue(registry.rowList.isEmpty)
  }
}
