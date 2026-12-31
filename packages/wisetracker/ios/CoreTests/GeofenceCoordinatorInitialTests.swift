import XCTest

@testable import WiseTrackerCore

private let t0: Int64 = 1_700_000_000_000

private final class CState: GeofenceStateProvider, @unchecked Sendable {
  var enabled: Bool { get async { true } }
  var trackingMode: GeofenceTrackingMode { get async { .geofences } }
  var proximityRadius: Double { get async { 1000 } }
  func capacity() async -> Int { 20 }
  func epoch() async -> String { "e1" }
  func maxRegisterableRadius() async -> Double? { nil }
}

private final class CStore: GeofenceStore, @unchecked Sendable {
  let rows = Cell<[StoredGeofence]>([])
  func count() async throws -> Int { rows.value.count }
  func all() async throws -> [StoredGeofence] { rows.value }
  func maxRadius() async throws -> Double { 100 }
  func candidates(_ boxes: [LatLonRange]) async throws -> [StoredGeofence] { rows.value }
}

final class GeofenceCoordinatorInitialTests: XCTestCase {
  private var geofences: CStore!
  private var transitionStore: FakeTransitionStore!
  private var statePort: FakeInitialStatePort!
  private var fresh: FakeFreshFix!
  private var events: FakeTransitionEvents!
  private var native: FakeNativeGeofences!
  private var coordinator: GeofenceCoordinator!
  private var registry: FakeGeofenceRegistry!
  private var keepAlive: FakeDwellKeepAlive!

  override func setUp() {
    geofences = CStore()
    transitionStore = FakeTransitionStore()
    statePort = FakeInitialStatePort()
    fresh = FakeFreshFix()
    events = FakeTransitionEvents()
    native = FakeNativeGeofences()
    let log = FakeGeofenceLog()
    let ctx = GeofenceRecordContext(
      config: ConfigNormalizer.defaults(platform: .ios), enabled: true, isMoving: false, odometer: 0)
    keepAlive = FakeDwellKeepAlive()
    let service = GeofenceTransitionService(
      store: transitionStore, events: events, freshFix: fresh, contextProvider: { ctx }, dwellMode: .TIMER,
      enabled: { true }, nowMs: { t0 }, onRecordInserted: {}, log: log, initialCheck: .REQUEST_STATE, initialState: statePort,
      keepAlive: keepAlive)
    registry = FakeGeofenceRegistry()
    coordinator = GeofenceCoordinator(
      state: CState(), store: geofences, registry: registry,
      reconciler: GeofenceReconciler(registry: registry, native: native, events: FakeGeofenceEvents(), log: log),
      log: log, transitions: service)
  }

  func testOnRegisteredReceivesExactlyTheIdsRegisteredByEachReconcile() async {
    geofences.rows.value = [sg(1), sg(2)]
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertEqual(statePort.calls, [[GeofenceRequestId.of(1), GeofenceRequestId.of(2)]])

    geofences.rows.value = [sg(1), sg(2), sg(3)]
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertEqual(statePort.calls.last, [GeofenceRequestId.of(3)])
    XCTAssertEqual(statePort.calls.count, 2)

    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertEqual(statePort.calls.count, 2, "nothing new, nothing asked")
  }

  func testAnIdThatFailedToRegisterIsNotReported() async {
    geofences.rows.value = [sg(1), sg(2)]
    native.failAdd = [2]
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertEqual(statePort.calls, [[GeofenceRequestId.of(1)]])
  }

  func testARowReRegisteredUnderANewEpochIsReportedAsRegistered() async {
    registry.seed(1, .active, epoch: "e0")
    geofences.rows.value = [sg(1)]
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertEqual(native.addCalls, [[1]])
    XCTAssertEqual(statePort.calls, [[GeofenceRequestId.of(1)]])
  }

  func testTheKeepAliveFollowsTheRowsThatSurviveAReconcileThatRemovesAGeofence() async {
    geofences.rows.value = [sg(1), sg(2)]
    coordinator.request(nil, force: true)
    await coordinator.drain()
    transitionStore.put(transitionRow(1, state: 1, notifyDwell: true, delayMs: 30_000, dwellDue: t0 + 30_000, initial: false))
    transitionStore.put(transitionRow(2, identifier: "b", state: 1, notifyDwell: true, delayMs: 90_000, dwellDue: t0 + 90_000, initial: false))
    coordinator.checkTransitions()
    await coordinator.drain()
    XCTAssertEqual(keepAlive.updates.last, .some(t0 + 30_000))
    // The earliest geofence is deleted: its registration goes in the next reconcile.
    transitionStore.drop(1)
    geofences.rows.value = [sg(2)]
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertEqual(keepAlive.updates.last, .some(t0 + 90_000))
    transitionStore.drop(2)
    geofences.rows.value = []
    coordinator.request(nil, force: true)
    await coordinator.drain()
    XCTAssertEqual(keepAlive.updates.last, .some(nil), "no pending dwell is left")
  }

  func testRemoveAllReleasesTheKeepAliveOfAPendingDwell() async {
    geofences.rows.value = [sg(1)]
    coordinator.request(nil, force: true)
    await coordinator.drain()
    transitionStore.put(transitionRow(1, state: 1, notifyDwell: true, delayMs: 30_000, dwellDue: t0 + 30_000, initial: false))
    coordinator.checkTransitions()
    await coordinator.drain()
    XCTAssertEqual(keepAlive.updates.last, .some(t0 + 30_000))
    transitionStore.drop(1)
    geofences.rows.value = []
    coordinator.removeAll()
    await coordinator.drain()
    XCTAssertEqual(keepAlive.updates.last, .some(nil))
  }

  func testOnTransitionRunsDoneAfterTheServiceCall() async {
    transitionStore.put(transitionRow())
    let done = Cell(0)
    coordinator.onTransition(
      GeofenceNativeTransition(requestIds: [GeofenceRequestId.of(1)], action: .ENTER, fix: TFix(lat: 0, lon: 0, accuracy: 10, timeMs: t0), receivedAtMs: t0),
      done: { done.mutate { $0 += 1 } })
    await coordinator.drain()
    XCTAssertEqual(done.value, 1)
    XCTAssertEqual(events.order, ["geofence"])
  }

  func testOnTransitionRunsDoneOnlyWhenAParkedTransitionSettles() async {
    transitionStore.put(transitionRow())
    let done = Cell(0)
    coordinator.onTransition(
      GeofenceNativeTransition(requestIds: [GeofenceRequestId.of(1)], action: .ENTER, fix: nil, receivedAtMs: t0),
      done: { done.mutate { $0 += 1 } })
    await coordinator.drain()
    XCTAssertEqual(done.value, 0)
    fresh.complete(TFix(lat: 0, lon: 0, accuracy: 10, timeMs: t0))
    await coordinator.drain()
    XCTAssertEqual(done.value, 1)
  }

  func testAnInitialStateJobReachesTheService() async {
    transitionStore.put(transitionRow())
    geofences.rows.value = [sg(1)]
    coordinator.request(nil, force: true)
    await coordinator.drain()
    coordinator.onInitialState(requestId: GeofenceRequestId.of(1), state: .OUTSIDE)
    await coordinator.drain()
    XCTAssertEqual(transitionStore.commits.count, 1)
    XCTAssertTrue(transitionStore.commits[0].clearInitialCheck)
  }
}
