import XCTest

@testable import WiseTrackerCore

private let m = 180 / (Double.pi * 6_371_008.8)
private let t0: Int64 = 1_700_000_000_000

private final class TState: GeofenceStateProvider, @unchecked Sendable {
  var enabled: Bool { get async { true } }
  var trackingMode: GeofenceTrackingMode { get async { .geofences } }
  var proximityRadius: Double { get async { 1000 } }
  func capacity() async -> Int { 20 }
  func epoch() async -> String { "e1" }
  func maxRegisterableRadius() async -> Double? { nil }
}

private final class TStore: GeofenceStore, @unchecked Sendable {
  let trace: Cell<[String]>
  init(_ trace: Cell<[String]>) { self.trace = trace }
  func count() async throws -> Int {
    trace.mutate { $0.append("count") }
    return 0
  }
  func all() async throws -> [StoredGeofence] { [] }
  func maxRadius() async throws -> Double { 0 }
  func candidates(_ boxes: [LatLonRange]) async throws -> [StoredGeofence] {
    trace.mutate { $0.append("candidates") }
    return []
  }
}

final class GeofenceCoordinatorTransitionTests: XCTestCase {
  private var trace: Cell<[String]>!
  private var transitionStore: FakeTransitionStore!
  private var events: FakeTransitionEvents!
  private var fresh: FakeFreshFix!
  private var log: FakeGeofenceLog!
  private var now: Cell<Int64>!
  private var service: GeofenceTransitionService!
  private var coordinator: GeofenceCoordinator!

  override func setUp() {
    let trace = Cell<[String]>([])
    let now = Cell<Int64>(t0)
    self.trace = trace
    self.now = now
    transitionStore = FakeTransitionStore(trace: trace)
    events = FakeTransitionEvents()
    fresh = FakeFreshFix()
    log = FakeGeofenceLog()
    let ctx = GeofenceRecordContext(
      config: ConfigNormalizer.defaults(platform: .ios), enabled: true, isMoving: false, odometer: 0)
    service = GeofenceTransitionService(
      store: transitionStore, events: events, freshFix: fresh, contextProvider: { ctx }, dwellMode: .TIMER,
      enabled: { true }, nowMs: { now.value }, onRecordInserted: {}, log: log)
    let registry = FakeGeofenceRegistry()
    coordinator = GeofenceCoordinator(
      state: TState(), store: TStore(trace), registry: registry,
      reconciler: GeofenceReconciler(
        registry: registry, native: FakeNativeGeofences(), events: FakeGeofenceEvents(), log: log),
      log: log, transitions: service)
  }

  private func tfix(_ northM: Double, acc: Double = 10, t: Int64 = t0) -> TFix {
    TFix(lat: northM * m, lon: 0, accuracy: acc, timeMs: t)
  }

  private func request(_ fix: TFix?, id: Int64 = 1, action: TAction = .ENTER) -> GeofenceNativeTransition {
    GeofenceNativeTransition(requestIds: [GeofenceRequestId.of(id)], action: action, fix: fix, receivedAtMs: t0)
  }

  func testAFixRunsTheTransitionServiceBeforeTheEvaluation() async {
    coordinator.onFix(GeofenceFix(lat: 1, lon: 1, accuracy: 10, monotonicMs: 1, timeMs: t0))
    await coordinator.drain()
    let calls = trace.value.filter { $0 == "appendPath" || $0 == "activeTransitionRows" || $0 == "count" }
    XCTAssertEqual(calls.first, "appendPath", "\(calls)")
    XCTAssertEqual(calls.last, "count", "\(calls)")
    XCTAssertTrue(trace.value.firstIndex(of: "appendPath")! < trace.value.firstIndex(of: "count")!, "\(trace.value)")
  }

  func testTheSameFixFedTwiceIsJournaledAndCheckedOnce() async {
    let fix = GeofenceFix(lat: 1, lon: 1, accuracy: 10, monotonicMs: 5, timeMs: t0)
    coordinator.onFix(fix)
    coordinator.onFix(fix)
    await coordinator.drain()
    XCTAssertEqual(transitionStore.appended.count, 1)
    XCTAssertEqual(trace.value.filter { $0 == "activeTransitionRows" }.count, 1)
  }

  func testAFixFedByTwoSourcesInterleavedIsStillCountedOnce() async {
    let a = GeofenceFix(lat: 1, lon: 1, accuracy: 10, monotonicMs: 5, timeMs: t0)
    let b = GeofenceFix(lat: 1, lon: 1, accuracy: 10, monotonicMs: 6, timeMs: t0 + 1000)
    for f in [a, b, a, b] { coordinator.onFix(f) }
    await coordinator.drain()
    XCTAssertEqual(transitionStore.appended.count, 2)
  }

  func testDifferentFixesAreAllKept() async {
    for i: Int64 in 0..<3 {
      coordinator.onFix(GeofenceFix(lat: 1, lon: 1, accuracy: 10, monotonicMs: 5 + i, timeMs: t0 + i * 1000))
    }
    await coordinator.drain()
    XCTAssertEqual(transitionStore.appended.count, 3)
  }

  func testAFixWithNoTimestampIsNeverTakenForADuplicate() async {
    let fix = GeofenceFix(lat: 1, lon: 1, accuracy: 10)
    coordinator.onFix(fix)
    coordinator.onFix(fix)
    await coordinator.drain()
    XCTAssertEqual(transitionStore.appended.count, 2)
  }

  func testTheSameFixAfterStopAndResetIsNotDropped() async {
    let fix = GeofenceFix(lat: 1, lon: 1, accuracy: 10, monotonicMs: 5, timeMs: t0)
    coordinator.onFix(fix)
    coordinator.stopAndReset()
    coordinator.onFix(fix)
    await coordinator.drain()
    XCTAssertEqual(transitionStore.appended.count, 2)
  }

  func testATransitionWithAFixRunsOnTheWorker() async {
    transitionStore.put(transitionRow())
    coordinator.onTransition(request(tfix(0)))
    await coordinator.drain()
    XCTAssertEqual(events.order, ["geofence"])
    XCTAssertEqual(transitionStore.rows[1]?.stored.entryState, 1)
  }

  func testAFreshFixAnswerIsPostedBackOntoTheWorkerAndReplaysTheTransition() async {
    transitionStore.put(transitionRow())
    coordinator.onTransition(request(nil))
    await coordinator.drain()
    XCTAssertEqual(fresh.requestCount, 1)
    XCTAssertTrue(events.order.isEmpty)
    fresh.complete(tfix(0))
    await coordinator.drain()
    XCTAssertEqual(events.order, ["geofence"])
  }

  func testStopAndResetRunsOnStoppedAfterBeforeClear() async {
    transitionStore.put(transitionRow())
    coordinator.onTransition(request(nil))
    await coordinator.drain()
    let service = self.service!
    let gen = 0  // the generation the request above was made in
    // beforeClear still sees the parked transition (onStopped has not run yet), so a fresh answer replays it.
    coordinator.stopAndReset(beforeClear: { await service.onFreshFix(gen, TFix(lat: 0, lon: 0, accuracy: 10, timeMs: t0)) })
    await coordinator.drain()
    XCTAssertEqual(events.order, ["geofence"], "beforeClear ran first")

    // After the reset a parked transition and its late answer are gone.
    transitionStore.put(transitionRow(2, identifier: "other"))
    coordinator.onTransition(request(nil, id: 2))
    await coordinator.drain()
    coordinator.stopAndReset()
    await coordinator.drain()
    fresh.complete(tfix(0))
    fresh.complete(tfix(0))
    await coordinator.drain()
    XCTAssertEqual(events.order, ["geofence"], "a late fresh fix after stop is ignored")
  }

  func testOnForceChecksTransitionsBeforeTheEvaluation() async {
    let runtime = GeofenceRuntime(coordinator: coordinator, resetStates: {})
    runtime.onForce()
    await coordinator.drain()
    let calls = trace.value.filter { $0 == "activeTransitionRows" || $0 == "count" }
    XCTAssertEqual(calls, ["activeTransitionRows", "count"])
  }

  func testCheckTransitionsCompletesATimedOutPendingExit() async {
    let saved = tfix(100, acc: 50, t: t0 - 300_000)
    transitionStore.put(transitionRow(state: 2, pendingAt: t0 - 300_000, pendingFix: saved, initial: false))
    coordinator.checkTransitions()
    await coordinator.drain()
    XCTAssertEqual(events.order, ["geofence"])
    XCTAssertEqual(transitionStore.rows[1]?.stored.entryState, 0)
  }
}
