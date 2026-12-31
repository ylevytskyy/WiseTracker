import CoreLocation
import XCTest

@testable import StoreTests

private final class SpyMonitoringManager: CLLocationManager {
  var started: [CLCircularRegion] = []
  var stopped: [String] = []
  var stopThreadWasMain: [Bool] = []
  var stateRequested: [String] = []
  override func requestState(for region: CLRegion) { stateRequested.append(region.identifier) }
  var regions: Set<CLRegion> = []
  var maxDistance: CLLocationDistance = 0
  override func startMonitoring(for region: CLRegion) {
    if let circular = region as? CLCircularRegion { started.append(circular) }
  }
  override func stopMonitoring(for region: CLRegion) {
    stopped.append(region.identifier)
    stopThreadWasMain.append(Thread.isMainThread)
  }
  override var monitoredRegions: Set<CLRegion> { regions }
  override var maximumRegionMonitoringDistance: CLLocationDistance { maxDistance }
}

private final class LineLog: GeofenceLog, @unchecked Sendable {
  private let lock = NSLock()
  private var _lines: [String] = []
  var lines: [String] { lock.withLock { _lines } }
  func line(_ text: String) { lock.withLock { _lines.append(text) } }
}

private func region(_ id: String, radius: Double = 100) -> CLCircularRegion {
  CLCircularRegion(center: CLLocationCoordinate2D(latitude: 10, longitude: 20), radius: radius, identifier: id)
}

@MainActor
final class IOSGeofenceProviderTests: XCTestCase {
  private let manager = SpyMonitoringManager()
  private var provider: IOSLocationProvider!
  private var results: [String: Bool] = [:]
  private let log = LineLog()
  private let g1 = GeofenceRequestId.of(1)
  private let g2 = GeofenceRequestId.of(2)

  override func setUp() {
    provider = IOSLocationProvider(monitoringManager: manager)
    provider.geofenceLog = log
  }

  private func start(_ id: String, radius: Double = 100) {
    provider.startMonitoringGeofence(identifier: id, latitude: 10, longitude: 20, radius: radius) { [self] ok in
      results[id] = ok
    }
  }

  private func settle() async {
    for _ in 0..<5 { await Task.yield() }
    try? await Task.sleep(nanoseconds: 50_000_000)
  }

  func testStartMonitoringGeofenceRegistersACircularRegionNotifyingOnEntryAndExit() {
    start(g1, radius: 250)
    XCTAssertEqual(manager.started.count, 1)
    XCTAssertEqual(manager.started.first?.identifier, g1)
    XCTAssertEqual(manager.started.first?.radius, 250)
    XCTAssertEqual(manager.started.first?.center.latitude, 10)
    XCTAssertEqual(manager.started.first?.notifyOnEntry, true)
    XCTAssertEqual(manager.started.first?.notifyOnExit, true)
  }

  func testDidStartMonitoringCompletesTheRightIdWithTrueAndLeavesTheOtherPending() async {
    start(g1)
    start(g2)
    provider.locationManager(manager, didStartMonitoringFor: region(g1))
    await settle()
    XCTAssertEqual(results, [g1: true])
  }

  func testMonitoringDidFailForARegionCompletesThatIdWithFalse() async {
    start(g1)
    start(g2)
    provider.locationManager(manager, monitoringDidFailFor: region(g2), withError: NSError(domain: kCLErrorDomain, code: 5))
    await settle()
    XCTAssertEqual(results, [g2: false])
  }

  func testAMonitoringFailureWithoutARegionFailsEveryPendingGeofenceIdButNotAStationaryOne() async {
    start(g1)
    start(g2)
    let stationaryId = StationaryRegionId.make(transitionId: 7)
    var stationaryResult: Bool?
    // `armStationaryRegion` answers false at once where region monitoring is unavailable (the simulator); a start
    // with a stationary id parks its completion in the same pending table, which is what this test needs.
    provider.startMonitoringGeofence(identifier: stationaryId, latitude: 1, longitude: 2, radius: 100) {
      stationaryResult = $0
    }
    provider.locationManager(manager, monitoringDidFailFor: nil, withError: NSError(domain: kCLErrorDomain, code: 5))
    await settle()
    XCTAssertEqual(results, [g1: false, g2: false])
    XCTAssertNil(stationaryResult, "the stationary arm must still be pending")
    provider.locationManager(manager, didStartMonitoringFor: region(stationaryId))
    await settle()
    XCTAssertEqual(stationaryResult, true)
  }

  func testAGeofenceExitGoesToTheGeofenceCallbackAndNeverReachesTheStationaryCallback() async {
    var stationaryExits: [String] = []
    var transitions: [String] = []
    provider.onDidExitStationaryRegion = { snapshot, _ in stationaryExits.append(snapshot.identifier) }
    provider.onGeofenceTransition = { id, action, _ in transitions.append("\(id)|\(action.rawValue)") }
    provider.locationManager(manager, didExitRegion: region(g1))
    await settle()
    XCTAssertTrue(stationaryExits.isEmpty)
    XCTAssertEqual(transitions, ["\(g1)|EXIT"])
  }

  func testAGeofenceEntryGoesToTheGeofenceCallbackAndNeverReachesTheStationaryCallback() async {
    var stationaryExits: [String] = []
    var transitions: [String] = []
    provider.onDidExitStationaryRegion = { snapshot, _ in stationaryExits.append(snapshot.identifier) }
    provider.onGeofenceTransition = { id, action, _ in transitions.append("\(id)|\(action.rawValue)") }
    provider.locationManager(manager, didEnterRegion: region(g1))
    await settle()
    XCTAssertTrue(stationaryExits.isEmpty)
    XCTAssertEqual(transitions, ["\(g1)|ENTER"])
  }

  func testTransitionsBeforeTheCallbackIsSetAreBufferedAndDeliveredInOrder() async {
    provider.locationManager(manager, didEnterRegion: region(g1))
    provider.locationManager(manager, didExitRegion: region(g2))
    await settle()
    var transitions: [String] = []
    provider.onGeofenceTransition = { id, action, _ in transitions.append("\(id)|\(action.rawValue)") }
    XCTAssertEqual(transitions, ["\(g1)|ENTER", "\(g2)|EXIT"])
  }

  func testADeterminedStateForAGeofenceReachesTheStateCallbackOnly() async {
    var answers: [String] = []
    provider.onGeofenceState = { id, state in answers.append("\(id)|\(state.rawValue)") }
    provider.locationManager(manager, didDetermineState: .inside, for: region(g1))
    provider.locationManager(manager, didDetermineState: .outside, for: region(g2))
    provider.locationManager(manager, didDetermineState: .unknown, for: region(g1))
    provider.locationManager(manager, didDetermineState: .inside, for: region(StationaryRegionId.make(transitionId: 3)))
    await settle()
    XCTAssertEqual(answers, ["\(g1)|INSIDE", "\(g2)|OUTSIDE", "\(g1)|UNKNOWN"])
  }

  func testRequestGeofenceStateAsksCoreLocationForAStartedRegion() async {
    start(g1)
    provider.requestGeofenceState(g1)
    XCTAssertEqual(manager.stateRequested, [g1])
  }

  func testRequestGeofenceStateForAnUnknownRegionAnswersUnknown() async {
    var answers: [String] = []
    provider.onGeofenceState = { id, state in answers.append("\(id)|\(state.rawValue)") }
    provider.requestGeofenceState(g2)
    for _ in 0..<100 where answers.isEmpty { try? await Task.sleep(nanoseconds: 20_000_000) }
    XCTAssertEqual(answers, ["\(g2)|UNKNOWN"])
    XCTAssertTrue(manager.stateRequested.isEmpty)
  }

  func testAStationaryExitStillReachesTheStationaryCallbackAndIsNotLogged() async {
    var stationaryExits: [String] = []
    provider.onDidExitStationaryRegion = { snapshot, _ in stationaryExits.append(snapshot.identifier) }
    let id = StationaryRegionId.make(transitionId: 9)
    provider.locationManager(manager, didExitRegion: region(id))
    await settle()
    XCTAssertEqual(stationaryExits, [id])
    XCTAssertTrue(log.lines.isEmpty)
  }

  func testAnEntryIntoANonGeofenceRegionIsIgnored() async {
    provider.locationManager(manager, didEnterRegion: region(StationaryRegionId.make(transitionId: 9)))
    await settle()
    XCTAssertTrue(log.lines.isEmpty)
  }

  func testStopMonitoringRegionsStopsOnlyTheMonitoredRequestedIdsOnTheMainThreadThenCompletes() async {
    let r1 = region(g1)
    let r2 = region(g2)
    let other = region("wisetracker.stationary.4")
    manager.regions = [r1, r2, other]
    let done = expectation(description: "stop completed")
    provider.stopMonitoringRegions(identifiers: [g1, "wisetracker.geofence.99"]) {
      XCTAssertTrue(Thread.isMainThread)
      done.fulfill()
    }
    await fulfillment(of: [done], timeout: 5)
    XCTAssertEqual(manager.stopped, [g1])
    XCTAssertEqual(manager.stopThreadWasMain, [true])
  }

  func testStopMonitoringRegionsWithNothingMonitoredStillCompletes() async {
    let done = expectation(description: "stop completed")
    provider.stopMonitoringRegions(identifiers: [g1]) { done.fulfill() }
    await fulfillment(of: [done], timeout: 5)
    XCTAssertTrue(manager.stopped.isEmpty)
  }

  func testMaxRegionMonitoringDistanceIsNilWhenCoreLocationReportsNone() {
    manager.maxDistance = 0
    XCTAssertNil(provider.maxRegionMonitoringDistance)
    manager.maxDistance = -1
    XCTAssertNil(provider.maxRegionMonitoringDistance)
    manager.maxDistance = 120_000
    XCTAssertEqual(provider.maxRegionMonitoringDistance, 120_000)
  }
}
