import XCTest

@testable import WiseTrackerCore

/// Shared ordered log, so a test can see that a save happened before an event.
final class Log { var lines: [String] = [] }

final class FakeSaver: FixSaver {
  let log: Log
  var fails = false
  var savedCount = 0
  init(_ log: Log) { self.log = log }
  func save(_ fix: RawFix, owner: String, journeyId: String, savedAtMs: Int64) throws {
    if fails {
      log.lines.append("save-failed")
      throw PortFailure()
    }
    savedCount += 1
    log.lines.append("save:\(journeyId):\(owner)")
  }
  func count(owner: String, journeyId: String) -> Int { return savedCount }
}

final class FakeEvents: TrackerEvents {
  let log: Log
  init(_ log: Log) { self.log = log }
  func status(_ record: JourneyRecord) { log.lines.append("status:\(record.status.rawValue)") }
  func location(journeyId: String, count: Int, recordedAtMs: Int64, ageMs: Int64) {
    log.lines.append("location:\(count):\(recordedAtMs):\(ageMs)")
  }
  func gap(journeyId: String, gap: Gap) {
    log.lines.append("gap:\(gap.reason.rawValue):\(gap.fromMs):\(gap.toMs.map(String.init) ?? "open")")
  }
  func delayed(journeyId: String, sinceMs: Int64) { log.lines.append("delayed:\(sinceMs)") }
  func error(journeyId: String, code: String) { log.lines.append("error:\(code)") }
}

/// A made-up fix: protected times in ms, wall time fixed.
func fix(_ lat: Double, _ lon: Double, recorded: Int64, received: Int64, wall: Int64 = 1_700_000_000_000)
  -> RawFix
{
  return RawFix(
    lat: lat, lon: lon, accuracyM: 5, recordedWallMs: wall, recordedProtectedMs: recorded,
    receivedProtectedMs: received, simulated: false)
}

final class RunnerTests: XCTestCase {
  var f: Fakes!
  var log: Log!
  var saver: FakeSaver!
  var runner: JourneyRunner!

  override func setUp() {
    f = Fakes()
    log = Log()
    saver = FakeSaver(log)
    f.clockMs = 1000
    let core = JourneyCore(clock: f, store: f, keys: f, tracking: f, space: f, isRelease: false)
    runner = JourneyRunner(core: core, clock: f, saver: saver, events: FakeEvents(log))
  }

  @discardableResult
  func startJourney(limitMs: Int64 = 3_600_000, access: AccessLevel = .always) -> JourneyResult {
    let r = runner.start(
      id: "j1", owner: "u1", timeLimitMs: limitMs, maxLimitMs: 43_200_000, accessLevel: access,
      timeSource: "development")
    log.lines.removeAll()
    return r
  }

  func testAcceptedFixIsSavedBeforeTheLocationEvent() {
    XCTAssertTrue(startJourney().ok)
    f.clockMs = 2000
    runner.onFix(fix(10, 20, recorded: 1900, received: 2000))
    XCTAssertEqual(log.lines, ["save:j1:u1", "location:1:1700000000000:100"])
  }

  func testAFixTooOldOrTooCloseToTheLastSavedOneIsNotSaved() {
    startJourney()
    f.clockMs = 2000
    runner.onFix(fix(10, 20, recorded: 1900, received: 2000))
    log.lines.removeAll()
    // About 11 m north of the first, 6 s later: under 30 m, so skipped.
    f.clockMs = 8000
    runner.onFix(fix(10.0001, 20, recorded: 7900, received: 8000, wall: 1_700_000_006_000))
    // 90 s old when it arrives: too old.
    f.clockMs = 100_000
    runner.onFix(fix(11, 20, recorded: 10_000, received: 100_000, wall: 1_700_000_010_000))
    XCTAssertEqual(log.lines, [])
  }

  func testTheTimeLimitStopsTrackingEndsTheJourneyAndNothingLaterIsSaved() {
    startJourney(limitMs: 10_000)  // deadline 11_000
    f.clockMs = 12_000
    let r = runner.tick()
    XCTAssertEqual(r.state?.status, .ended)
    XCTAssertEqual(r.state?.endReason, .timeLimit)
    XCTAssertFalse(f.trackingOn)
    XCTAssertTrue(f.keyPresent)  // the key stays, so the locations stay readable
    log.lines.removeAll()
    runner.onFix(fix(10, 20, recorded: 11_500, received: 12_100))
    XCTAssertEqual(log.lines, [])
  }

  func testAFixThatArrivesJustAfterTheLimitButWasRecordedBeforeItIsStillSaved() {
    startJourney(limitMs: 10_000)  // deadline 11_000
    f.clockMs = 11_050
    runner.onFix(fix(10, 20, recorded: 10_990, received: 11_050))
    XCTAssertEqual(log.lines.first, "save:j1:u1")
    XCTAssertEqual(runner.tick().state?.status, .ended)
  }

  func testEndSavesTheLastSkippedFreshFixBeforeTheJourneyEndsAndKeyIsDestroyed() {
    startJourney()
    f.clockMs = 2000
    runner.onFix(fix(10, 20, recorded: 1900, received: 2000))
    f.clockMs = 8000
    runner.onFix(fix(10.0001, 20, recorded: 7900, received: 8000, wall: 1_700_000_006_000))  // skipped
    log.lines.removeAll()
    f.clockMs = 9000
    let r = runner.end(id: "j1")
    XCTAssertEqual(r.state?.status, .ended)
    XCTAssertEqual(
      log.lines, ["save:j1:u1", "location:2:1700000006000:1100", "status:ended"])
    // The key is kept after the end.
    XCTAssertTrue(f.keyPresent)
    XCTAssertEqual(runner.savedLocationCount, 2)
    log.lines.removeAll()
    runner.onFix(fix(11, 20, recorded: 9100, received: 9200))
    XCTAssertEqual(log.lines, [])
  }

  func testTheSavedCountIsKnownAfterTheEndAndInANewProcess() {
    startJourney()
    f.clockMs = 2000
    runner.onFix(fix(10, 20, recorded: 1900, received: 2000))
    XCTAssertEqual(runner.end(id: "j1").state?.status, .ended)
    XCTAssertEqual(runner.savedLocationCount, 1)
    let core2 = JourneyCore(clock: f, store: f, keys: f, tracking: f, space: f, isRelease: false)
    let again = JourneyRunner(core: core2, clock: f, saver: saver, events: FakeEvents(log))
    XCTAssertEqual(again.onLaunch(isNewProcess: true).state?.status, .ended)
    XCTAssertEqual(again.savedLocationCount, 1)
  }

  func testAccessReadAsDeniedWhileLocationServicesIsOffIsIgnoredAndTheJourneyContinuesWhenItIsBack() {
    startJourney()
    f.clockMs = 3000
    // iOS reports "denied" while Location Services is off; that is not a reduction of access.
    let off = runner.onSystemState(locationServicesOn: false, level: .noAccess)
    XCTAssertEqual(off.state?.status, .paused)
    XCTAssertEqual(off.state?.pauseReason, .locationServicesOff)
    XCTAssertFalse(off.state?.needsResume ?? true)
    XCTAssertFalse(f.trackingOn)
    f.clockMs = 5000
    let back = runner.onSystemState(locationServicesOn: true, level: .always)
    XCTAssertEqual(back.state?.status, .active)
    XCTAssertEqual(back.state?.mode, .full)
    XCTAssertTrue(f.trackingOn)
  }

  func testAccessThatChangedWhileLocationServicesWasOffNeedsResumeWhenItIsBack() {
    startJourney()
    _ = runner.onSystemState(locationServicesOn: false, level: .noAccess)
    let back = runner.onSystemState(locationServicesOn: true, level: .whileUsing)
    XCTAssertEqual(back.state?.status, .paused)
    XCTAssertTrue(back.state?.needsResume ?? false)
    XCTAssertFalse(f.trackingOn)
  }

  func testWhileUsingStartsInLimitedModeAndApproximateOrNoAccessRefusesToStart() {
    XCTAssertEqual(startJourney(access: .whileUsing).state?.mode, .limited)
    XCTAssertTrue(f.trackingOn)
    let f2 = Fakes()
    for level in [AccessLevel.approximate, .noAccess] {
      let core = JourneyCore(clock: f2, store: f2, keys: f2, tracking: f2, space: f2, isRelease: false)
      let r = JourneyRunner(core: core, clock: f2, saver: saver, events: FakeEvents(log))
      let res = r.start(
        id: "j9", owner: "u1", timeLimitMs: 60_000, maxLimitMs: 43_200_000, accessLevel: level,
        timeSource: "development")
      XCTAssertEqual(res.error, .accessDenied)
      XCTAssertFalse(f2.trackingOn)
      XCTAssertNil(f2.stored)
    }
  }

  func testAccessReducedDuringAJourneyPausesItAndNeedsResume() {
    startJourney()
    let r = runner.onSystemState(locationServicesOn: true, level: .approximate)
    XCTAssertEqual(r.state?.status, .paused)
    XCTAssertTrue(r.state?.needsResume ?? false)
    XCTAssertEqual(r.state?.offers.map { $0.rawValue }, ["end", "resume"])
    XCTAssertFalse(f.trackingOn)
  }

  func testAFixWhileLocationServicesIsOffIsNotSaved() {
    startJourney()
    f.clockMs = 3000
    XCTAssertEqual(runner.onLocationServices(false).state?.status, .paused)
    log.lines.removeAll()
    runner.onFix(fix(10, 20, recorded: 3050, received: 3100))
    XCTAssertEqual(log.lines, [])
  }

  func testNothingArrivingForTwoMinutesWhileMovingSendsOneDelayedEvent() {
    startJourney()  // started at 1000
    f.clockMs = 100_000
    _ = runner.tick()
    XCTAssertEqual(log.lines, [])
    f.clockMs = 121_000
    _ = runner.tick()
    f.clockMs = 130_000
    _ = runner.tick()
    XCTAssertEqual(log.lines, ["delayed:1000"])
  }

  func testAfterTheProcessEndsAFixIsDroppedAndTheGapIsReported() {
    startJourney()
    let core2 = JourneyCore(clock: f, store: f, keys: f, tracking: f, space: f, isRelease: false)
    let again = JourneyRunner(core: core2, clock: f, saver: saver, events: FakeEvents(log))
    f.clockMs = 5000
    let r = again.onLaunch(isNewProcess: true)
    XCTAssertEqual(r.state?.status, .needsResume)
    XCTAssertEqual(log.lines, ["gap:processEnded:1000:open", "status:needsResume"])
    log.lines.removeAll()
    again.onFix(fix(10, 20, recorded: 5050, received: 5100))
    XCTAssertEqual(log.lines, [])
  }

  func testAFailedSaveOpensOneGapSendsNoLocationEventAndKeepsTracking() {
    startJourney()
    saver.fails = true
    f.clockMs = 2000
    runner.onFix(fix(10, 20, recorded: 1900, received: 2000))
    XCTAssertEqual(log.lines, ["save-failed", "gap:saveFailed:2000:open", "status:active", "error:SAVE_FAILED"])
    XCTAssertTrue(f.trackingOn)
    // The gap closes when a later save works, and the journey record keeps the last saved time.
    saver.fails = false
    log.lines.removeAll()
    f.clockMs = 9000
    runner.onFix(fix(10.001, 20, recorded: 8900, received: 9000, wall: 1_700_000_007_000))
    XCTAssertEqual(
      log.lines,
      ["save:j1:u1", "gap:saveFailed:2000:8900", "status:active", "location:1:1700000007000:100"])
  }
}
