package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Shared ordered log, so a test can see that a save happened before an event. */
class Log { val lines = mutableListOf<String>() }

class FakeSaver(private val log: Log) : FixSaver {
  var fails = false
  var savedCount = 0

  override fun save(fix: RawFix, owner: String, journeyId: String, savedAtMs: Long) {
    if (fails) {
      log.lines.add("save-failed")
      throw PortFailure()
    }
    savedCount += 1
    log.lines.add("save:$journeyId:$owner")
  }

  override fun count(owner: String, journeyId: String) = savedCount
}

class FakeEvents(private val log: Log) : TrackerEvents {
  override fun status(record: JourneyRecord) { log.lines.add("status:${record.status.wire}") }
  override fun location(journeyId: String, count: Int, recordedAtMs: Long, ageMs: Long) {
    log.lines.add("location:$count:$recordedAtMs:$ageMs")
  }
  override fun gap(journeyId: String, gap: Gap) {
    log.lines.add("gap:${gap.reason.wire}:${gap.fromMs}:${gap.toMs ?: "open"}")
  }
  override fun delayed(journeyId: String, sinceMs: Long) { log.lines.add("delayed:$sinceMs") }
  override fun error(journeyId: String, code: String) { log.lines.add("error:$code") }
}

/** A made-up fix: protected times in ms, wall time fixed. */
fun fix(lat: Double, lon: Double, recorded: Long, received: Long, wall: Long = 1_700_000_000_000) =
  RawFix(lat, lon, 5.0, wall, recorded, received, false)

class RunnerTest {
  private val f = Fakes().also { it.clockMs = 1000 }
  private val log = Log()
  private val saver = FakeSaver(log)
  private fun core(x: Fakes = f) = JourneyCore(x, x, x, x, x, false)
  private val runner = JourneyRunner(core(), f, saver, FakeEvents(log))

  private fun startJourney(limitMs: Long = 3_600_000, access: AccessLevel = AccessLevel.ALWAYS): JourneyResult {
    val r = runner.start("j1", "u1", limitMs, 43_200_000, access, "development")
    log.lines.clear()
    return r
  }

  @Test
  fun anAcceptedFixIsSavedBeforeTheLocationEvent() {
    assertTrue(startJourney().ok)
    f.clockMs = 2000
    runner.onFix(fix(10.0, 20.0, recorded = 1900, received = 2000))
    assertEquals(listOf("save:j1:u1", "location:1:1700000000000:100"), log.lines)
  }

  @Test
  fun aFixTooOldOrTooCloseToTheLastSavedOneIsNotSaved() {
    startJourney()
    f.clockMs = 2000
    runner.onFix(fix(10.0, 20.0, recorded = 1900, received = 2000))
    log.lines.clear()
    f.clockMs = 8000
    runner.onFix(fix(10.0001, 20.0, recorded = 7900, received = 8000, wall = 1_700_000_006_000))
    f.clockMs = 100_000
    runner.onFix(fix(11.0, 20.0, recorded = 10_000, received = 100_000, wall = 1_700_000_010_000))
    assertEquals(emptyList<String>(), log.lines)
  }

  @Test
  fun theTimeLimitStopsTrackingEndsTheJourneyAndNothingLaterIsSaved() {
    startJourney(limitMs = 10_000)
    f.clockMs = 12_000
    val r = runner.tick()
    assertEquals(Status.ENDED, r.state?.status)
    assertEquals(EndReason.TIME_LIMIT, r.state?.endReason)
    assertFalse(f.trackingOn)
    assertTrue(f.keyPresent)
    log.lines.clear()
    runner.onFix(fix(10.0, 20.0, recorded = 11_500, received = 12_100))
    assertEquals(emptyList<String>(), log.lines)
  }

  @Test
  fun aFixThatArrivesJustAfterTheLimitButWasRecordedBeforeItIsStillSaved() {
    startJourney(limitMs = 10_000)
    f.clockMs = 11_050
    runner.onFix(fix(10.0, 20.0, recorded = 10_990, received = 11_050))
    assertEquals("save:j1:u1", log.lines.first())
    assertEquals(Status.ENDED, runner.tick().state?.status)
  }

  @Test
  fun endSavesTheLastSkippedFreshFixBeforeTheJourneyEndsAndTheKeyIsKept() {
    startJourney()
    f.clockMs = 2000
    runner.onFix(fix(10.0, 20.0, recorded = 1900, received = 2000))
    f.clockMs = 8000
    runner.onFix(fix(10.0001, 20.0, recorded = 7900, received = 8000, wall = 1_700_000_006_000))
    log.lines.clear()
    f.clockMs = 9000
    val r = runner.end("j1")
    assertEquals(Status.ENDED, r.state?.status)
    assertEquals(listOf("save:j1:u1", "location:2:1700000006000:1100", "status:ended"), log.lines)
    assertTrue(f.keyPresent)
    assertEquals(2, runner.savedLocationCount)
    log.lines.clear()
    runner.onFix(fix(11.0, 20.0, recorded = 9100, received = 9200))
    assertEquals(emptyList<String>(), log.lines)
  }

  @Test
  fun theSavedCountIsKnownAfterTheEndAndInANewProcess() {
    startJourney()
    f.clockMs = 2000
    runner.onFix(fix(10.0, 20.0, recorded = 1900, received = 2000))
    assertEquals(Status.ENDED, runner.end("j1").state?.status)
    assertEquals(1, runner.savedLocationCount)
    val again = JourneyRunner(core(), f, saver, FakeEvents(log))
    assertEquals(Status.ENDED, again.onLaunch(true).state?.status)
    assertEquals(1, again.savedLocationCount)
  }

  @Test
  fun accessReadAsNoneWhileLocationServicesIsOffIsIgnoredAndTheJourneyContinuesWhenItIsBack() {
    startJourney()
    f.clockMs = 3000
    val off = runner.onSystemState(false, AccessLevel.NONE)
    assertEquals(Status.PAUSED, off.state?.status)
    assertEquals(Reason.LOCATION_SERVICES_OFF, off.state?.pauseReason)
    assertFalse(off.state?.needsResume ?: true)
    assertFalse(f.trackingOn)
    f.clockMs = 5000
    val back = runner.onSystemState(true, AccessLevel.ALWAYS)
    assertEquals(Status.ACTIVE, back.state?.status)
    assertEquals(Mode.FULL, back.state?.mode)
    assertTrue(f.trackingOn)
  }

  @Test
  fun accessThatChangedWhileLocationServicesWasOffNeedsResumeWhenItIsBack() {
    startJourney()
    runner.onSystemState(false, AccessLevel.NONE)
    val back = runner.onSystemState(true, AccessLevel.WHILE_USING)
    assertEquals(Status.PAUSED, back.state?.status)
    assertTrue(back.state?.needsResume ?: false)
    assertFalse(f.trackingOn)
  }

  @Test
  fun whileUsingStartsInLimitedModeAndApproximateOrNoAccessRefusesToStart() {
    assertEquals(Mode.LIMITED, startJourney(access = AccessLevel.WHILE_USING).state?.mode)
    assertTrue(f.trackingOn)
    for (level in listOf(AccessLevel.APPROXIMATE, AccessLevel.NONE)) {
      val f2 = Fakes()
      val r = JourneyRunner(core(f2), f2, saver, FakeEvents(log))
      val res = r.start("j9", "u1", 60_000, 43_200_000, level, "development")
      assertEquals(JourneyError.ACCESS_DENIED, res.error)
      assertFalse(f2.trackingOn)
      assertNull(f2.stored)
    }
  }

  @Test
  fun accessReducedDuringAJourneyPausesItAndNeedsResume() {
    startJourney()
    val r = runner.onSystemState(true, AccessLevel.APPROXIMATE)
    assertEquals(Status.PAUSED, r.state?.status)
    assertTrue(r.state?.needsResume ?: false)
    assertEquals(listOf("end", "resume"), r.state?.offers?.map { it.wire })
    assertFalse(f.trackingOn)
  }

  @Test
  fun aFixWhileLocationServicesIsOffIsNotSaved() {
    startJourney()
    f.clockMs = 3000
    assertEquals(Status.PAUSED, runner.onLocationServices(false).state?.status)
    log.lines.clear()
    runner.onFix(fix(10.0, 20.0, recorded = 3050, received = 3100))
    assertEquals(emptyList<String>(), log.lines)
  }

  @Test
  fun nothingArrivingForTwoMinutesWhileMovingSendsOneDelayedEvent() {
    startJourney()
    f.clockMs = 100_000
    runner.tick()
    assertEquals(emptyList<String>(), log.lines)
    f.clockMs = 121_000
    runner.tick()
    f.clockMs = 130_000
    runner.tick()
    assertEquals(listOf("delayed:1000"), log.lines)
  }

  @Test
  fun afterTheProcessEndsAFixIsDroppedAndTheGapIsReported() {
    startJourney()
    val again = JourneyRunner(core(), f, saver, FakeEvents(log))
    f.clockMs = 5000
    val r = again.onLaunch(true)
    assertEquals(Status.NEEDS_RESUME, r.state?.status)
    assertEquals(listOf("gap:processEnded:1000:open", "status:needsResume"), log.lines)
    log.lines.clear()
    again.onFix(fix(10.0, 20.0, recorded = 5050, received = 5100))
    assertEquals(emptyList<String>(), log.lines)
  }

  @Test
  fun aFailedSaveOpensOneGapSendsNoLocationEventAndKeepsTracking() {
    startJourney()
    saver.fails = true
    f.clockMs = 2000
    runner.onFix(fix(10.0, 20.0, recorded = 1900, received = 2000))
    assertEquals(listOf("save-failed", "gap:saveFailed:2000:open", "status:active", "error:SAVE_FAILED"), log.lines)
    assertTrue(f.trackingOn)
    saver.fails = false
    log.lines.clear()
    f.clockMs = 9000
    runner.onFix(fix(10.001, 20.0, recorded = 8900, received = 9000, wall = 1_700_000_007_000))
    assertEquals(
      listOf("save:j1:u1", "gap:saveFailed:2000:8900", "status:active", "location:1:1700000007000:100"),
      log.lines
    )
  }

  @Test
  fun aTrackingFailureAfterStartPausesWithAGapAnErrorEventAndNeedsResume() {
    startJourney()
    f.clockMs = 4000
    val r = runner.onTrackingFailed()
    assertEquals(Status.PAUSED, r.state?.status)
    assertEquals(Reason.TRACKING_FAILED, r.state?.pauseReason)
    assertTrue(r.state?.needsResume ?: false)
    assertEquals(listOf("end", "resume"), r.state?.offers?.map { it.wire })
    assertFalse(f.trackingOn)
    assertEquals(listOf("gap:trackingFailed:4000:open", "status:paused", "error:TRACKING_FAILED"), log.lines)
  }

  @Test
  fun aTrackingFailureWhenNothingIsActiveIsIgnored() {
    assertEquals(Status.ENDED, run {
      startJourney()
      runner.end("j1")
      log.lines.clear()
      runner.onTrackingFailed().state?.status
    })
    assertEquals(emptyList<String>(), log.lines)
  }

  @Test
  fun aJourneyPausedByATrackingFailureContinuesOnResume() {
    startJourney()
    runner.onTrackingFailed()
    f.clockMs = 5000
    val r = runner.resume("j1")
    assertEquals(Status.ACTIVE, r.state?.status)
    assertTrue(f.trackingOn)
  }
}
