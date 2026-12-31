package test.invalid.wisetracker

import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import wisetracker.core.AccessLevel
import wisetracker.core.EndReason
import wisetracker.core.Gap
import wisetracker.core.JourneyRecord
import wisetracker.core.Mode
import wisetracker.core.PortFailure
import wisetracker.core.Reason
import wisetracker.core.Status

class JourneyStateStoreTest {
  private lateinit var dir: File

  @Before
  fun setUp() {
    val cache = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    dir = File(cache, "state-" + UUID.randomUUID())
  }

  @After
  fun tearDown() {
    dir.deleteRecursively()
  }

  private fun record() =
    JourneyRecord(
      id = "j1", owner = "u1", timeLimitMs = 3_600_000, maxLimitMs = 43_200_000, timeSource = "development",
      access = AccessLevel.WHILE_USING, status = Status.PAUSED, mode = null, pauseReason = Reason.LOCATION_SERVICES_OFF,
      needsResume = true, startedAtMs = 1_234_567, deadlineMs = 4_834_567, lastLocationAtMs = 2_000_000,
      gaps = listOf(Gap(2_100_000, 2_200_000, Reason.SAVE_FAILED), Gap(2_300_000, null, Reason.LOCATION_SERVICES_OFF)),
      endReason = null, stopPending = true, continuePending = true,
    )

  @Test
  fun aSavedRecordLoadsBackWithEveryField() {
    val store = JourneyStateStore(dir)
    store.save(record())
    assertEquals(record(), store.load())
  }

  @Test
  fun anEndedRecordKeepsItsModeAndEndReason() {
    val r = record().copy(status = Status.ENDED, mode = Mode.FULL, endReason = EndReason.TIME_LIMIT, access = AccessLevel.ALWAYS)
    val store = JourneyStateStore(dir)
    store.save(r)
    assertEquals(r, store.load())
  }

  @Test
  fun anEmptyStoreLoadsNullAndClearEmptiesIt() {
    val store = JourneyStateStore(dir)
    assertNull(store.load())
    store.save(record())
    store.clear()
    assertNull(store.load())
  }

  @Test
  fun theRecordSurvivesReopeningTheStoreLikeANewProcess() {
    JourneyStateStore(dir).save(record())
    val got = JourneyStateStore(dir).load()
    assertEquals("j1", got?.id)
    assertEquals(2, got?.gaps?.size)
  }

  @Test
  fun anUnreadableFileFailsToLoadAndIsNeverOverwritten() {
    dir.mkdirs()
    val file = File(dir, "journey.json")
    val junk = "this is not a journey record, keep it".toByteArray()
    file.writeBytes(junk)
    val store = JourneyStateStore(dir)
    try { store.load(); fail("load should fail") } catch (e: PortFailure) {}
    try { store.save(record()); fail("save should fail") } catch (e: PortFailure) {}
    assertTrue(junk.contentEquals(file.readBytes()))
  }

  @Test
  fun aWriteThatWasInterruptedLeavesThePreviousRecord() {
    val store = JourneyStateStore(dir)
    store.save(record())
    // A new write that never finished: the old file is moved aside and a partial one written.
    val atomic = android.util.AtomicFile(File(dir, "journey.json"))
    val out = atomic.startWrite()
    out.write("{\"id\":\"j2\",".toByteArray())
    out.flush()
    // No finishWrite: the process "died" here.
    assertEquals(record(), JourneyStateStore(dir).load())
  }

  @Test
  fun theFilesLiveInAFolderTheSystemNeverBacksUp() {
    val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
    assertEquals(ctx.noBackupFilesDir, LocationStore.defaultDirectory(ctx).parentFile)
  }

  @Test
  fun endSpaceIsReservedInAFileThatSavingTheEndGivesBack() {
    val store = JourneyStateStore(dir)
    assertTrue(store.endSpaceReserved())
    val reserve = File(dir, "end-reserve.bin")
    assertEquals(65_536L, reserve.length())
    store.save(record().copy(status = Status.ENDING))
    assertFalse(reserve.exists())
    assertTrue(store.endSpaceReserved())
    assertTrue(reserve.exists())
  }

  @Test
  fun endSpaceIsNotReservedWhenTheFolderCannotBeUsed() {
    dir.parentFile!!.mkdirs()
    dir.writeText("x")
    assertFalse(JourneyStateStore(dir).endSpaceReserved())
  }
}
