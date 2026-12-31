package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecordingDiag : DiagSink {
  val lines = mutableListOf<String>()
  override fun log(line: String) { lines.add(line) }
}

class DiagLogTest {
  // Made-up place. Its digits must never reach a log line.
  private val placeFix = RawFix(48.858370, 2.294481, 7.0, 1_700_000_000_000, 1_900, 2_000, false)

  private fun every(): List<String> =
    listOf(
      DiagLine.processStart(4321),
      DiagLine.journeyStart("j1", 60_000, 61_000, AccessLevel.ALWAYS, Mode.FULL),
      DiagLine.status("j1", Status.ACTIVE, Status.PAUSED, "access"),
      DiagLine.delivery("receiver", 3),
      DiagLine.fixAccepted(placeFix, "moved", Movement.MOVING, 5),
      DiagLine.fixRejected(placeFix, "tooOld", Movement.STILL, 5),
      DiagLine.limitAlarm(61_000, 61_000),
      DiagLine.deadlineCheck("timer", 61_000, 61_000, "ended"),
      DiagLine.service("start"),
      DiagLine.locationRequest("stop", null),
      DiagLine.error("j1", "TRACKING_FAILED"),
      DiagLine.movingWatchdogRestart(),
      DiagLine.activityRecognitionPermissionMissing(),
      DiagLine.inboxDrop(1, 64),
    )

  @Test
  fun slice72LinesAreFixedTextWithNoPlaceInThem() {
    assertEquals("event=movingWatchdog action=restartStream", DiagLine.movingWatchdogRestart())
    assertEquals("event=activityRecognition state=permissionMissing", DiagLine.activityRecognitionPermissionMissing())
    assertEquals("event=inboxDrop dropped=2 max=64", DiagLine.inboxDrop(2, 64))
  }

  @Test
  fun journeyStartLineHasIdLimitDeadlineAccessAndMode() {
    assertEquals(
      "event=journeyStart id=j1 timeLimitMs=60000 deadlineMs=61000 access=always mode=full",
      DiagLine.journeyStart("j1", 60_000, 61_000, AccessLevel.ALWAYS, Mode.FULL),
    )
  }

  @Test
  fun statusLineHasFromToAndReason() {
    assertEquals(
      "event=status id=j1 from=active to=paused reason=access",
      DiagLine.status("j1", Status.ACTIVE, Status.PAUSED, "access"),
    )
    assertEquals("event=status id=j1 from=none to=starting reason=user", DiagLine.status("j1", null, Status.STARTING, "user"))
  }

  @Test
  fun deliveryLineHasWakeSourceAndBatchSize() {
    assertEquals("event=delivery source=receiver batch=3", DiagLine.delivery("receiver", 3))
  }

  @Test
  fun acceptedFixLineHasSaveAgeAccuracyBucketMovementAndRunningCount() {
    assertEquals(
      "event=fix result=accepted save=moved ageMs=100 acc=<=10 movement=moving saved=5",
      DiagLine.fixAccepted(placeFix, "moved", Movement.MOVING, 5),
    )
  }

  @Test
  fun rejectedFixLineHasTheReason() {
    assertEquals(
      "event=fix result=rejected reason=tooOld ageMs=100 acc=<=10 movement=still saved=5",
      DiagLine.fixRejected(placeFix, "tooOld", Movement.STILL, 5),
    )
  }

  @Test
  fun accuracyBucketsAreTenFiftyAndMore() {
    fun acc(m: Double) = DiagLine.fixAccepted(placeFix.copy(accuracyM = m), "first", Movement.MOVING, 1)
    assertTrue(acc(10.0).contains("acc=<=10 "))
    assertTrue(acc(10.1).contains("acc=<=50 "))
    assertTrue(acc(50.0).contains("acc=<=50 "))
    assertTrue(acc(50.1).contains("acc=>50 "))
  }

  @Test
  fun deadlineLimitServiceRequestAndErrorLines() {
    assertEquals("event=limitAlarm nowMs=61000 deadlineMs=61000", DiagLine.limitAlarm(61_000, 61_000))
    assertEquals("event=deadlineCheck where=timer nowMs=61000 deadlineMs=61000 result=ended", DiagLine.deadlineCheck("timer", 61_000, 61_000, "ended"))
    assertEquals("event=service state=start", DiagLine.service("start"))
    assertEquals("event=locationRequest state=start mode=limited", DiagLine.locationRequest("start", Mode.LIMITED))
    assertEquals("event=error id=j1 code=TRACKING_FAILED", DiagLine.error("j1", "TRACKING_FAILED"))
    assertEquals("event=processStart pid=4321", DiagLine.processStart(4321))
  }

  @Test
  fun noLineHasACoordinateOrADecimalDegreeValue() {
    for (line in every()) {
      for (digits in listOf("48.858", "858370", "2.294", "294481", "48.85", "2.29")) {
        assertFalse(line.contains(digits), "$digits in: $line")
      }
      assertFalse(Regex("-?\\d{1,3}\\.\\d{3,}").containsMatchIn(line), line)
      for (token in line.split(' ')) {
        val key = token.substringBefore('=')
        assertFalse(key in setOf("lat", "lon", "latitude", "longitude", "altitude", "alt", "distance", "distanceM"), line)
      }
    }
  }

  @Test
  fun theRunnerLogsStartStatusFixesAndTheLimitWithoutCoordinates() {
    val f = Fakes().also { it.clockMs = 1000 }
    val diag = RecordingDiag()
    val runner = JourneyRunner(JourneyCore(f, f, f, f, f, false), f, FakeSaver(Log()), FakeEvents(Log()), diag)
    runner.start("j1", "u1", 10_000, 43_200_000, AccessLevel.ALWAYS, "development")
    f.clockMs = 2000
    runner.onFix(RawFix(48.858370, 2.294481, 7.0, 1_700_000_000_000, 1900, 2000, false))
    f.clockMs = 3000
    runner.onFix(RawFix(48.858370, 2.294481, 7.0, 1_700_000_000_000, 2900, 3000, false))
    f.clockMs = 12_000
    runner.tick("timer")
    val text = diag.lines.joinToString("\n")
    assertTrue(diag.lines.contains("event=journeyStart id=j1 timeLimitMs=10000 deadlineMs=11000 access=always mode=full"), text)
    assertTrue(diag.lines.contains("event=status id=j1 from=none to=active reason=user"), text)
    assertTrue(diag.lines.contains("event=fix result=accepted save=first ageMs=100 acc=<=10 movement=moving saved=1"), text)
    assertTrue(diag.lines.contains("event=fix result=rejected reason=duplicate ageMs=100 acc=<=10 movement=moving saved=1"), text)
    assertTrue(diag.lines.contains("event=status id=j1 from=active to=ended reason=limit"), text)
    assertTrue(diag.lines.contains("event=deadlineCheck where=timer nowMs=12000 deadlineMs=11000 result=due"), text)
    assertFalse(text.contains("858370") || text.contains("294481"), text)
  }
}
