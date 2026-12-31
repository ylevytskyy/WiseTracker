import XCTest

@testable import WiseTrackerCore

private let now: Int64 = 1_700_000_000_000

private func fx(_ accuracy: Double, t: Int64 = now) -> LocationFix {
  LocationFix(latitude: 10, longitude: 20, accuracy: accuracy, timestampMs: t, elapsedRealtimeMs: 5)
}

@MainActor
private final class Rig {
  let provider = FakeLocationProviderForMotion()
  let timer = ManualMotionTimerScheduler()
  let hub: LocationHub
  let log = FakeGeofenceLog()
  let results = Cell<[TFix?]>([])

  init() { hub = LocationHub(provider: provider) }

  func port(fallback: (@MainActor () -> TFix?)? = nil) -> HubFreshFixPort {
    HubFreshFixPort(hub: hub, timer: timer, allowsBackground: { false }, nowMs: { now }, fallback: fallback, log: log)
  }

  func request(_ port: HubFreshFixPort) async {
    let results = self.results
    port.request { fix in results.mutate { $0.append(fix) } }
    for _ in 0..<200 where hub.activeLeaseCount == 0 { await Task.yield() }
  }
}

@MainActor
final class HubFreshFixPortTests: XCTestCase {
  func testAFixIsMappedToATFixAndTheLeaseIsReleased() async {
    let r = Rig()
    await r.request(r.port())
    XCTAssertEqual(r.hub.activeLeaseCount, 1)
    r.hub.deliverLocations([fx(12)])
    XCTAssertEqual(r.results.value, [TFix(lat: 10, lon: 20, accuracy: 12, timeMs: now)])
    XCTAssertEqual(r.hub.activeLeaseCount, 0)
    XCTAssertEqual(r.log.lines, ["geofence fresh fix: result=fix"])
  }

  func testOneRequestTakesExactlyOneLeaseUnderTheDefaultOwner() async {
    let r = Rig()
    await r.request(r.port())
    XCTAssertEqual(r.hub.activeLeaseCount, 1)
    XCTAssertEqual(r.timer.scheduled.last?.delayMs, 10_000)
    r.timer.fireLastActive()
    XCTAssertEqual(r.hub.activeLeaseCount, 0)
  }

  func testNoFixAndNoFallbackAnswersNil() async {
    let r = Rig()
    await r.request(r.port())
    r.timer.fireLastActive()
    XCTAssertEqual(r.results.value.count, 1)
    XCTAssertNil(r.results.value[0])
    XCTAssertEqual(r.log.lines, ["geofence fresh fix: result=none"])
  }

  func testNoFixUsesAFallbackThatIsAtMostTwoMinutesOld() async {
    let r = Rig()
    let cached = TFix(lat: 1, lon: 2, accuracy: 30, timeMs: now - 120_000)
    await r.request(r.port(fallback: { cached }))
    r.timer.fireLastActive()
    XCTAssertEqual(r.results.value, [cached])
    XCTAssertEqual(r.log.lines, ["geofence fresh fix: result=fallback"])
  }

  func testAFallbackOlderThanTwoMinutesIsRejected() async {
    let r = Rig()
    await r.request(r.port(fallback: { TFix(lat: 1, lon: 2, accuracy: 30, timeMs: now - 120_001) }))
    r.timer.fireLastActive()
    XCTAssertEqual(r.results.value.count, 1)
    XCTAssertNil(r.results.value[0])
  }

  func testAnInvalidFallbackIsRejected() async {
    let r = Rig()
    await r.request(r.port(fallback: { TFix(lat: 1, lon: 2, accuracy: -1, timeMs: now) }))
    r.timer.fireLastActive()
    XCTAssertNil(r.results.value[0])
  }

  func testTheFallbackIsNotReadWhenAFixArrived() async {
    let r = Rig()
    let asked = Cell(0)
    await r.request(r.port(fallback: { asked.mutate { $0 += 1 }; return nil }))
    r.hub.deliverLocations([fx(8)])
    XCTAssertEqual(asked.value, 0)
    XCTAssertEqual(r.results.value.count, 1)
  }
}
