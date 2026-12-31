import XCTest

@testable import StoreTests

@MainActor
private final class PermittedProvider: LocationProviderPort {
  var hasForegroundPermission: Bool { true }
  var isApproximateOnly: Bool { false }
  var starts = 0
  var stops = 0
  func startOrUpdateStream(_ settings: MergedStreamSettings) { starts += 1 }
  func stopStream() { stops += 1 }
}

private final class TimerEntry {
  let delayMs: Int64
  let block: @MainActor () -> Void
  var cancelled = false
  init(delayMs: Int64, block: @escaping @MainActor () -> Void) {
    self.delayMs = delayMs
    self.block = block
  }
}

@MainActor
private final class FakeTimers: LocationTimerScheduler {
  var entries: [TimerEntry] = []
  var live: [TimerEntry] { entries.filter { !$0.cancelled } }
  func schedule(delayMs: Int64, block: @escaping @MainActor () -> Void) -> CancellableTimer {
    let entry = TimerEntry(delayMs: delayMs, block: block)
    entries.append(entry)
    return CancellableTimer { entry.cancelled = true }
  }
}

private final class KeepAliveLog: GeofenceLog, @unchecked Sendable {
  private let lock = NSLock()
  private var _lines: [String] = []
  var lines: [String] { lock.withLock { _lines } }
  func line(_ text: String) { lock.withLock { _lines.append(text) } }
}

private func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000.0) }

@MainActor
final class IOSDwellKeepAliveTests: XCTestCase {
  private let port = PermittedProvider()
  private let timers = FakeTimers()
  private let log = KeepAliveLog()
  private var hub: LocationHub!
  private var keepAlive: IOSDwellKeepAlive!
  private var fixes: [GeofenceFix] = []
  private var dueCalls = 0

  override func setUp() {
    hub = LocationHub(provider: port)
    keepAlive = IOSDwellKeepAlive(
      hub: hub, timer: timers, provider: IOSLocationProvider(),
      config: { ConfigNormalizer.defaults(platform: .ios) }, log: log)
    keepAlive.onFix = { [unowned self] in fixes.append($0) }
    keepAlive.onDue = { [unowned self] in dueCalls += 1 }
  }

  /// `update` hops to the main queue; a block queued after it runs after it.
  private func flush() async {
    await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in DispatchQueue.main.async { k.resume() } }
  }

  private func update(_ due: Int64?) async {
    keepAlive.update(earliestDueAtMs: due)
    await flush()
  }

  func testTheFirstDueTimeTakesOneLeaseAndSchedulesTheTimerAtTheRemainingDelay() async {
    await update(nowMs() + 60_000)
    XCTAssertEqual(hub.activeLeaseCount, 1)
    XCTAssertEqual(port.starts, 1)
    XCTAssertEqual(timers.live.count, 1)
    let delay = timers.live[0].delayMs
    XCTAssertTrue(delay > 50_000 && delay <= 60_000, "delay \(delay)")
    XCTAssertEqual(log.lines, ["geofence dwell keepalive: on"])
  }

  func testADueTimeInThePastSchedulesAtOnce() async {
    await update(nowMs() - 5_000)
    XCTAssertEqual(timers.live.map { $0.delayMs }, [0])
  }

  func testTheSameValueTwiceChangesNothing() async {
    let due = nowMs() + 60_000
    await update(due)
    await update(due)
    XCTAssertEqual(hub.activeLeaseCount, 1)
    XCTAssertEqual(timers.entries.count, 1, "no second timer")
    XCTAssertFalse(timers.entries[0].cancelled)
    XCTAssertEqual(log.lines, ["geofence dwell keepalive: on"])
  }

  func testANewDueTimeKeepsTheLeaseAndMovesTheTimer() async {
    await update(nowMs() + 60_000)
    await update(nowMs() + 20_000)
    XCTAssertEqual(hub.activeLeaseCount, 1)
    XCTAssertEqual(port.starts, 1, "the stream was not restarted")
    XCTAssertEqual(timers.entries.count, 2)
    XCTAssertTrue(timers.entries[0].cancelled)
    XCTAssertEqual(timers.live.count, 1)
    XCTAssertEqual(log.lines, ["geofence dwell keepalive: on"])
  }

  func testNilReleasesTheLeaseAndCancelsTheTimer() async {
    await update(nowMs() + 60_000)
    await update(nil)
    XCTAssertEqual(hub.activeLeaseCount, 0)
    XCTAssertEqual(port.stops, 1)
    XCTAssertTrue(timers.live.isEmpty)
    XCTAssertEqual(log.lines, ["geofence dwell keepalive: on", "geofence dwell keepalive: off"])
  }

  func testNilWithNothingHeldDoesNothing() async {
    await update(nil)
    XCTAssertEqual(hub.activeLeaseCount, 0)
    XCTAssertTrue(timers.entries.isEmpty)
    XCTAssertTrue(log.lines.isEmpty)
  }

  func testAfterAReleaseTheLeaseCanBeTakenAgain() async {
    await update(nowMs() + 60_000)
    await update(nil)
    await update(nowMs() + 30_000)
    XCTAssertEqual(hub.activeLeaseCount, 1)
    XCTAssertEqual(log.lines, ["geofence dwell keepalive: on", "geofence dwell keepalive: off", "geofence dwell keepalive: on"])
  }

  func testConsecutiveUpdatesApplyInCallOrder() async {
    keepAlive.update(earliestDueAtMs: nowMs() + 60_000)
    keepAlive.update(earliestDueAtMs: nil)
    await flush()
    XCTAssertEqual(hub.activeLeaseCount, 0)
    XCTAssertTrue(timers.live.isEmpty)
  }

  func testTheTimerFiringAsksTheCoordinatorToCheckTransitions() async {
    await update(nowMs() + 60_000)
    XCTAssertEqual(dueCalls, 0)
    timers.live[0].block()
    XCTAssertEqual(dueCalls, 1)
  }

  func testALeaseFixGoesToTheCoordinatorAsAGeofenceFix() async {
    await update(nowMs() + 60_000)
    hub.deliverLocations([
      LocationFix(latitude: 50.4501, longitude: 30.5234, accuracy: 8, timestampMs: 1_700_000_000_000, elapsedRealtimeMs: 4_200)
    ])
    XCTAssertEqual(fixes, [GeofenceFix(lat: 50.4501, lon: 30.5234, accuracy: 8, monotonicMs: 4_200, timeMs: 1_700_000_000_000)])
  }

  func testNoFixIsForwardedAfterTheLeaseIsReleased() async {
    await update(nowMs() + 60_000)
    await update(nil)
    hub.deliverLocations([
      LocationFix(latitude: 50.4501, longitude: 30.5234, accuracy: 8, timestampMs: 1_700_000_000_000, elapsedRealtimeMs: 4_200)
    ])
    XCTAssertTrue(fixes.isEmpty)
  }
}
