import CoreLocation
import Darwin
import XCTest

final class JourneyStateStoreTests: XCTestCase {
  var dir: URL!

  override func setUpWithError() throws {
    dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
  }

  override func tearDownWithError() throws { try? FileManager.default.removeItem(at: dir) }

  func record() -> JourneyRecord {
    var r = JourneyRecord(
      id: "j1", owner: "u1", timeLimitMs: 3_600_000, maxLimitMs: 43_200_000,
      timeSource: "development", access: .whileUsing, status: .paused, mode: nil,
      pauseReason: .locationServicesOff, needsResume: true, startedAtMs: 1_234_567,
      deadlineMs: 4_834_567, lastLocationAtMs: 2_000_000,
      gaps: [
        Gap(fromMs: 2_100_000, toMs: 2_200_000, reason: .saveFailed),
        Gap(fromMs: 2_300_000, toMs: nil, reason: .locationServicesOff),
      ], endReason: nil)
    r.stopPending = true
    r.continuePending = true
    return r
  }

  func testASavedRecordLoadsBackWithEveryField() throws {
    let store = JourneyStateStore(directory: dir)
    try store.save(record())
    let got = try XCTUnwrap(try store.load())
    let want = record()
    XCTAssertEqual(got.id, want.id)
    XCTAssertEqual(got.owner, want.owner)
    XCTAssertEqual(got.timeLimitMs, want.timeLimitMs)
    XCTAssertEqual(got.maxLimitMs, want.maxLimitMs)
    XCTAssertEqual(got.timeSource, want.timeSource)
    XCTAssertEqual(got.access, .whileUsing)
    XCTAssertEqual(got.status, .paused)
    XCTAssertNil(got.mode)
    XCTAssertEqual(got.pauseReason, .locationServicesOff)
    XCTAssertTrue(got.needsResume)
    XCTAssertEqual(got.startedAtMs, 1_234_567)
    XCTAssertEqual(got.deadlineMs, 4_834_567)
    XCTAssertEqual(got.lastLocationAtMs, 2_000_000)
    XCTAssertEqual(got.gaps, want.gaps)
    XCTAssertNil(got.endReason)
    XCTAssertTrue(got.stopPending)
    XCTAssertTrue(got.continuePending)
  }

  func testAnEndedRecordKeepsItsModeAndEndReason() throws {
    var r = record()
    r.status = .ended
    r.mode = .full
    r.endReason = .timeLimit
    r.access = .always
    let store = JourneyStateStore(directory: dir)
    try store.save(r)
    let got = try XCTUnwrap(try store.load())
    XCTAssertEqual(got.mode, .full)
    XCTAssertEqual(got.endReason, .timeLimit)
    XCTAssertEqual(got.access, .always)
  }

  func testAnEmptyStoreLoadsNilAndClearEmptiesIt() throws {
    let store = JourneyStateStore(directory: dir)
    XCTAssertNil(try store.load())
    try store.save(record())
    try store.clear()
    XCTAssertNil(try store.load())
  }

  func testTheRecordSurvivesReopeningTheStoreLikeANewProcess() throws {
    try JourneyStateStore(directory: dir).save(record())
    let got = try JourneyStateStore(directory: dir).load()
    XCTAssertEqual(got?.id, "j1")
    XCTAssertEqual(got?.gaps.count, 2)
  }

  func testAnUnreadableFileFailsToLoadAndIsNeverOverwritten() throws {
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let file = dir.appendingPathComponent("journey.sqlite")
    let junk = Data("this is not a database, keep it".utf8)
    try junk.write(to: file)
    let store = JourneyStateStore(directory: dir)
    XCTAssertThrowsError(try store.load())
    XCTAssertThrowsError(try store.save(record()))
    XCTAssertEqual(try Data(contentsOf: file), junk)
  }

  func testTheFolderAndEveryDatabaseFileAreExcludedFromBackup() throws {
    let store = JourneyStateStore(directory: dir)
    try store.save(record())
    var checked = 0
    for name in ["", "journey.sqlite", "journey.sqlite-wal", "journey.sqlite-shm"] {
      let url = name.isEmpty ? dir! : dir.appendingPathComponent(name)
      guard FileManager.default.fileExists(atPath: url.path) else { continue }
      let v = try url.resourceValues(forKeys: [.isExcludedFromBackupKey])
      XCTAssertEqual(v.isExcludedFromBackup, true, name)
      checked += 1
    }
    XCTAssertGreaterThanOrEqual(checked, 3)
  }

  func testEndSpaceIsReservedInAFileThatSavingTheEndGivesBack() throws {
    let store = JourneyStateStore(directory: dir)
    XCTAssertTrue(store.endSpaceReserved())
    let reserve = dir.appendingPathComponent("end-reserve.bin")
    let size = try FileManager.default.attributesOfItem(atPath: reserve.path)[.size] as? Int
    XCTAssertEqual(size, 65_536)
    let v = try reserve.resourceValues(forKeys: [.isExcludedFromBackupKey])
    XCTAssertEqual(v.isExcludedFromBackup, true)
    // Saving an ending or ended record uses that space first, so the end can be saved on a full disk.
    var r = record()
    r.status = .ending
    try store.save(r)
    XCTAssertFalse(FileManager.default.fileExists(atPath: reserve.path))
    // The next start reserves again.
    XCTAssertTrue(store.endSpaceReserved())
    XCTAssertTrue(FileManager.default.fileExists(atPath: reserve.path))
  }

  func testEndSpaceIsNotReservedWhenTheFolderCannotBeUsed() throws {
    try FileManager.default.createDirectory(
      at: dir.deletingLastPathComponent(), withIntermediateDirectories: true)
    // A plain file where the folder should be.
    try Data("x".utf8).write(to: dir)
    XCTAssertFalse(JourneyStateStore(directory: dir).endSpaceReserved())
  }
}

final class ClockAndMappingTests: XCTestCase {
  func testTheProtectedClockTracksTheSystemContinuousClockWhichIncludesSleep() {
    var tb = mach_timebase_info_data_t()
    mach_timebase_info(&tb)
    let ref = Int64(mach_continuous_time() * UInt64(tb.numer) / UInt64(tb.denom) / 1_000_000)
    let a = MonotonicClock().nowMs()
    XCTAssertLessThan(abs(a - ref), 50)
    Thread.sleep(forTimeInterval: 0.2)
    let b = MonotonicClock().nowMs()
    XCTAssertGreaterThanOrEqual(b - a, 190)
    XCTAssertLessThan(b - a, 400)
  }

  func testAuthorizationAndAccuracyMapToTheCoreAccessLevels() {
    XCTAssertEqual(AccessMapper.level(.authorizedAlways, precise: true), .always)
    XCTAssertEqual(AccessMapper.level(.authorizedWhenInUse, precise: true), .whileUsing)
    XCTAssertEqual(AccessMapper.level(.authorizedAlways, precise: false), .approximate)
    XCTAssertEqual(AccessMapper.level(.authorizedWhenInUse, precise: false), .approximate)
    XCTAssertEqual(AccessMapper.level(.denied, precise: true), .noAccess)
    XCTAssertEqual(AccessMapper.level(.restricted, precise: true), .noAccess)
    XCTAssertEqual(AccessMapper.level(.notDetermined, precise: true), .noAccess)
  }

  func testTheProtectedClockReadsFixTimesFromTheirAge() {
    // Recorded 1500 ms before arrival on a wall clock, arrival at 100000 on the protected clock.
    let fix = FixTiming.recordedProtectedMs(
      receivedProtectedMs: 100_000, receivedWallMs: 1_700_000_100_000, recordedWallMs: 1_700_000_098_500)
    XCTAssertEqual(fix, 98_500)
    // A recording time a little in the future (clock jitter) counts as just received.
    XCTAssertEqual(
      FixTiming.recordedProtectedMs(
        receivedProtectedMs: 100_000, receivedWallMs: 1_700_000_100_000, recordedWallMs: 1_700_000_100_800),
      100_000)
    // Far in the future stays in the future, so the gate rejects it as invalid.
    XCTAssertEqual(
      FixTiming.recordedProtectedMs(
        receivedProtectedMs: 100_000, receivedWallMs: 1_700_000_100_000, recordedWallMs: 1_700_000_160_000),
      160_000)
  }
}

final class FixSaverTests: XCTestCase {
  var dir: URL!
  var keys: JourneyKeys!

  override func setUpWithError() throws {
    dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    keys = JourneyKeys(service: "wisetracker.test." + UUID().uuidString)
  }

  override func tearDownWithError() throws {
    try? keys.destroyKey(journeyId: "j1")
    try? FileManager.default.removeItem(at: dir)
  }

  func fix(_ lat: Double, wall: Int64) -> RawFix {
    RawFix(
      lat: lat, lon: 20.5, accuracyM: 6.25, recordedWallMs: wall, recordedProtectedMs: 500,
      receivedProtectedMs: 600, simulated: false)
  }

  func testASavedFixReadsBackAndIsCounted() throws {
    try keys.createKey(journeyId: "j1")
    let store = try LocationStore(directory: dir, keys: keys)
    let saver = LocationFixSaver(store: store)
    XCTAssertEqual(saver.count(owner: "u1", journeyId: "j1"), 0)
    try saver.save(fix(10.25, wall: 111), owner: "u1", journeyId: "j1", savedAtMs: 700)
    try saver.save(fix(10.75, wall: 222), owner: "u1", journeyId: "j1", savedAtMs: 800)
    XCTAssertEqual(saver.count(owner: "u1", journeyId: "j1"), 2)
    XCTAssertEqual(saver.count(owner: "u2", journeyId: "j1"), 0)
    let got = try store.read(owner: "u1", journeyId: "j1")
    XCTAssertEqual(got.map { $0.details.latitude }, [10.25, 10.75])
    XCTAssertEqual(got[0].details.longitude, 20.5)
    XCTAssertEqual(got[0].details.accuracyM, 6.25)
    XCTAssertEqual(got[0].details.recordedAtMs, 500)
    XCTAssertEqual(got[0].details.wallTimeMs, 111)
  }

  func testSavingWithoutAKeyFailsAndSavesNothing() throws {
    let store = try LocationStore(directory: dir, keys: keys)
    let saver = LocationFixSaver(store: store)
    XCTAssertThrowsError(try saver.save(fix(10, wall: 1), owner: "u1", journeyId: "j1", savedAtMs: 1))
    XCTAssertEqual(saver.count(owner: "u1", journeyId: "j1"), 0)
  }
}

private final class NoTracking: TrackingPort, TrackerEvents {
  func requestTracking(mode: Mode) throws {}
  func stopTracking() throws {}
  func status(_ record: JourneyRecord) {}
  func location(journeyId: String, count: Int, recordedAtMs: Int64, ageMs: Int64) {}
  func gap(journeyId: String, gap: Gap) {}
  func delayed(journeyId: String, sinceMs: Int64) {}
  func error(journeyId: String, code: String) {}
}

final class ReadAfterEndTests: XCTestCase {
  func testTheOwnersLocationsAreStillReadableAfterTheJourneyEnds() throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    let keys = JourneyKeys(service: "wisetracker.test." + UUID().uuidString)
    defer {
      try? keys.destroyKey(journeyId: "j1")
      try? FileManager.default.removeItem(at: dir)
    }
    let clock = MonotonicClock()
    let store = try LocationStore(directory: dir, keys: keys)
    let state = JourneyStateStore(directory: dir)
    let io = NoTracking()
    let core = JourneyCore(clock: clock, store: state, keys: keys, tracking: io, space: state, isRelease: false)
    let runner = JourneyRunner(core: core, clock: clock, saver: LocationFixSaver(store: store), events: io)
    XCTAssertTrue(
      runner.start(
        id: "j1", owner: "u1", timeLimitMs: 600_000, maxLimitMs: 43_200_000, accessLevel: .always,
        timeSource: "development"
      ).ok)
    Thread.sleep(forTimeInterval: 0.2)
    let now = clock.nowMs()
    runner.onFix(
      RawFix(
        lat: 12.5, lon: 34.25, accuracyM: 5, recordedWallMs: 1_700_000_000_000,
        recordedProtectedMs: now - 50, receivedProtectedMs: now, simulated: false))
    XCTAssertEqual(runner.end(id: "j1").state?.status, .ended)
    let got = try store.read(owner: "u1", journeyId: "j1")
    XCTAssertEqual(got.count, 1)
    XCTAssertEqual(got[0].details.latitude, 12.5)
    XCTAssertEqual(got[0].details.longitude, 34.25)
    XCTAssertEqual(runner.savedLocationCount, 1)
  }
}

final class GateAndBootstrapTests: XCTestCase {
  func testWhileUsingTrackingStartsOnlyWhileTheAppIsOpenAndAlwaysTrackingStartsAnywhere() {
    XCTAssertTrue(TrackingGate.allows(mode: .limited, appIsActive: true))
    XCTAssertFalse(TrackingGate.allows(mode: .limited, appIsActive: false))
    XCTAssertTrue(TrackingGate.allows(mode: .full, appIsActive: true))
    XCTAssertTrue(TrackingGate.allows(mode: .full, appIsActive: false))
  }

  struct NoFolder: Error {}

  func testNoStoresAreOpenedWhenTheFolderCannotBeFound() {
    XCTAssertNil(StoreBootstrap.open(directory: { throw NoFolder() }, keys: JourneyKeys()))
  }

  func testNoStoresAreOpenedWhenAFileBlocksTheFolder() throws {
    let blocker = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    try Data("x".utf8).write(to: blocker)
    defer { try? FileManager.default.removeItem(at: blocker) }
    XCTAssertNil(StoreBootstrap.open(directory: { blocker.appendingPathComponent("WiseTracker") }, keys: JourneyKeys()))
  }

  func testStoresOpenInAFolderThatCanBeCreated() throws {
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: dir) }
    let opened = StoreBootstrap.open(directory: { dir }, keys: JourneyKeys(service: "wisetracker.test." + UUID().uuidString))
    XCTAssertNotNil(opened)
    XCTAssertEqual(opened?.locations.directory, dir)
  }
}
