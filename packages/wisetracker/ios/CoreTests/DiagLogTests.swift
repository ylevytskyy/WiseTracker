import XCTest

@testable import WiseTrackerCore

final class RecordingDiag: DiagSink {
  var lines: [String] = []
  func log(_ line: String) { lines.append(line) }
}

final class DiagLogTests: XCTestCase {
  // Made-up place. Its digits must never reach a log line.
  let placeFix = RawFix(
    lat: 48.858370, lon: 2.294481, accuracyM: 7, recordedWallMs: 1_700_000_000_000,
    recordedProtectedMs: 1_900, receivedProtectedMs: 2_000, simulated: false)

  func every() -> [String] {
    return [
      DiagLine.processStart(pid: 4321),
      DiagLine.journeyStart(id: "j1", timeLimitMs: 60_000, deadlineMs: 61_000, access: .always, mode: .full),
      DiagLine.status(id: "j1", from: .active, to: .paused, reason: "access"),
      DiagLine.delivery(source: "callback", batch: 3),
      DiagLine.fixAccepted(placeFix, save: "moved", movement: .moving, saved: 5),
      DiagLine.fixRejected(placeFix, reason: "tooOld", movement: .still, saved: 5),
      DiagLine.limitAlarm(nowMs: 61_000, deadlineMs: 61_000),
      DiagLine.deadlineCheck(where: "timer", nowMs: 61_000, deadlineMs: 61_000, result: "due"),
      DiagLine.service(state: "start"),
      DiagLine.locationRequest(state: "stop", mode: nil),
      DiagLine.error(journeyId: "j1", code: "TRACKING_FAILED"),
    ]
  }

  func testJourneyStartLineHasIdLimitDeadlineAccessAndMode() {
    XCTAssertEqual(
      DiagLine.journeyStart(id: "j1", timeLimitMs: 60_000, deadlineMs: 61_000, access: .always, mode: .full),
      "event=journeyStart id=j1 timeLimitMs=60000 deadlineMs=61000 access=always mode=full")
  }

  func testStatusLineHasFromToAndReason() {
    XCTAssertEqual(
      DiagLine.status(id: "j1", from: .active, to: .paused, reason: "access"),
      "event=status id=j1 from=active to=paused reason=access")
    XCTAssertEqual(
      DiagLine.status(id: "j1", from: nil, to: .starting, reason: "user"),
      "event=status id=j1 from=none to=starting reason=user")
  }

  func testFixLinesHaveSaveOrReasonAgeAccuracyBucketMovementAndRunningCount() {
    XCTAssertEqual(
      DiagLine.delivery(source: "callback", batch: 3), "event=delivery source=callback batch=3")
    XCTAssertEqual(
      DiagLine.fixAccepted(placeFix, save: "moved", movement: .moving, saved: 5),
      "event=fix result=accepted save=moved ageMs=100 acc=<=10 movement=moving saved=5")
    XCTAssertEqual(
      DiagLine.fixRejected(placeFix, reason: "tooOld", movement: .still, saved: 5),
      "event=fix result=rejected reason=tooOld ageMs=100 acc=<=10 movement=still saved=5")
  }

  func testAccuracyBucketsAreTenFiftyAndMore() {
    func acc(_ m: Double) -> String {
      var f = placeFix
      f.accuracyM = m
      return DiagLine.fixAccepted(f, save: "first", movement: .moving, saved: 1)
    }
    XCTAssertTrue(acc(10).contains("acc=<=10 "))
    XCTAssertTrue(acc(10.1).contains("acc=<=50 "))
    XCTAssertTrue(acc(50).contains("acc=<=50 "))
    XCTAssertTrue(acc(50.1).contains("acc=>50 "))
  }

  func testDeadlineLimitServiceRequestAndErrorLines() {
    XCTAssertEqual(
      DiagLine.limitAlarm(nowMs: 61_000, deadlineMs: 61_000), "event=limitAlarm nowMs=61000 deadlineMs=61000")
    XCTAssertEqual(
      DiagLine.deadlineCheck(where: "timer", nowMs: 61_000, deadlineMs: 61_000, result: "due"),
      "event=deadlineCheck where=timer nowMs=61000 deadlineMs=61000 result=due")
    XCTAssertEqual(DiagLine.service(state: "start"), "event=service state=start")
    XCTAssertEqual(
      DiagLine.locationRequest(state: "start", mode: .limited), "event=locationRequest state=start mode=limited")
    XCTAssertEqual(
      DiagLine.error(journeyId: "j1", code: "TRACKING_FAILED"), "event=error id=j1 code=TRACKING_FAILED")
    XCTAssertEqual(DiagLine.processStart(pid: 4321), "event=processStart pid=4321")
  }

  func testNoLineHasACoordinateOrADecimalDegreeValue() {
    let decimal = try! NSRegularExpression(pattern: "-?\\d{1,3}\\.\\d{3,}")
    for line in every() {
      for digits in ["48.858", "858370", "2.294", "294481", "48.85", "2.29"] {
        XCTAssertFalse(line.contains(digits), "\(digits) in: \(line)")
      }
      XCTAssertNil(decimal.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)), line)
      for token in line.split(separator: " ") {
        let key = token.split(separator: "=").first.map(String.init) ?? ""
        XCTAssertFalse(
          ["lat", "lon", "latitude", "longitude", "altitude", "alt", "distance", "distanceM"].contains(key), line)
      }
    }
  }

  func testTheRunnerLogsStartStatusFixesAndTheLimitWithoutCoordinates() {
    let f = Fakes()
    f.clockMs = 1000
    let diag = RecordingDiag()
    let log = Log()
    let core = JourneyCore(clock: f, store: f, keys: f, tracking: f, space: f, isRelease: false)
    let runner = JourneyRunner(core: core, clock: f, saver: FakeSaver(log), events: FakeEvents(log), diag: diag)
    _ = runner.start(
      id: "j1", owner: "u1", timeLimitMs: 10_000, maxLimitMs: 43_200_000, accessLevel: .always,
      timeSource: "development")
    f.clockMs = 2000
    runner.onFix(fix(48.858370, 2.294481, recorded: 1900, received: 2000))
    f.clockMs = 3000
    runner.onFix(fix(48.858370, 2.294481, recorded: 2900, received: 3000))
    f.clockMs = 12_000
    _ = runner.tick(where: "timer")
    let text = diag.lines.joined(separator: "\n")
    for expected in [
      "event=journeyStart id=j1 timeLimitMs=10000 deadlineMs=11000 access=always mode=full",
      "event=status id=j1 from=none to=active reason=user",
      "event=fix result=accepted save=first ageMs=100 acc=<=10 movement=moving saved=1",
      "event=fix result=rejected reason=duplicate ageMs=100 acc=<=10 movement=moving saved=1",
      "event=status id=j1 from=active to=ended reason=limit",
      "event=deadlineCheck where=timer nowMs=12000 deadlineMs=11000 result=due",
    ] {
      XCTAssertTrue(diag.lines.contains(expected), "\(expected) missing in:\n\(text)")
    }
    XCTAssertFalse(text.contains("858370") || text.contains("294481"), text)
  }
}
