package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FixIntakeTest {
  private val f = Fakes().also { it.clockMs = 1000 }
  private val log = Log()
  private val saver = FakeSaver(log)
  private val runner = JourneyRunner(JourneyCore(f, f, f, f, f, false), f, saver, FakeEvents(log))
  private var stops = 0
  private val intake = FixIntake(runner, { stops += 1 })

  private fun start(limitMs: Long = 3_600_000) {
    assertTrue(runner.start("j1", "u1", limitMs, 43_200_000, AccessLevel.ALWAYS, "development").ok)
  }

  @Test
  fun aFixWhileRecordingIsSavedAndTrackingKeepsRunning() {
    start()
    f.clockMs = 2000
    intake.onFixes(listOf(fix(10.0, 20.0, recorded = 1900, received = 2000)))
    assertEquals(1, saver.savedCount)
    assertEquals(0, stops)
  }

  @Test
  fun aFixWithNoJourneyAtAllIsNotSavedAndTheUpdatesAreStopped() {
    intake.onFixes(listOf(fix(10.0, 20.0, recorded = 900, received = 1000)))
    assertEquals(0, saver.savedCount)
    assertEquals(1, stops)
  }

  @Test
  fun aFixAfterEndIsNotSavedAndTheUpdatesAreStopped() {
    start()
    runner.end("j1")
    f.clockMs = 2000
    intake.onFixes(listOf(fix(10.0, 20.0, recorded = 1900, received = 2000)))
    assertEquals(0, saver.savedCount)
    assertEquals(1, stops)
  }

  @Test
  fun aFixPastTheTimeLimitIsNotSavedAndTheUpdatesAreStopped() {
    start(limitMs = 10_000)
    f.clockMs = 12_000
    intake.onFixes(listOf(fix(10.0, 20.0, recorded = 11_900, received = 12_000)))
    assertEquals(0, saver.savedCount)
    assertEquals(1, stops)
  }
}
