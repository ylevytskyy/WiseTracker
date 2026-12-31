package test.invalid.wisetracker

import android.location.Location
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wisetracker.core.RawFix

class AdapterTest {
  private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
  private val dirs = mutableListOf<File>()
  private val prefix = "wisetracker.test." + UUID.randomUUID() + "."

  @After
  fun tearDown() {
    runCatching { JourneyKeys(prefix).destroyKey("j1") }
    dirs.forEach { it.deleteRecursively() }
  }

  private fun newDir() = File(ctx.cacheDir, "adapter-" + UUID.randomUUID()).also { dirs.add(it) }

  @Test
  fun theProtectedClockTracksElapsedRealtimeWhichIncludesDeepSleep() {
    val ref = SystemClock.elapsedRealtime()
    val a = MonotonicClock().nowMs()
    assertTrue(Math.abs(a - ref) < 50)
    Thread.sleep(200)
    val b = MonotonicClock().nowMs()
    assertTrue(b - a >= 190)
    assertTrue(b - a < 400)
  }

  @Test
  fun noStoresAreOpenedWhenTheFolderCannotBeFound() {
    assertNull(StoreBootstrap.open({ throw java.io.IOException() }, JourneyKeys(prefix)))
  }

  @Test
  fun noStoresAreOpenedWhenAFileBlocksTheFolder() {
    val blocker = newDir()
    blocker.parentFile!!.mkdirs()
    blocker.writeText("x")
    assertNull(StoreBootstrap.open({ File(blocker, "WiseTracker") }, JourneyKeys(prefix)))
  }

  @Test
  fun storesOpenInAFolderThatCanBeCreated() {
    val dir = newDir()
    val opened = StoreBootstrap.open({ dir }, JourneyKeys(prefix))
    assertNotNull(opened)
    assertEquals(dir, opened!!.locations.directory)
    opened.locations.close()
  }

  @Test
  fun anAcceptedFixIsSavedEncryptedAndReadsBackWithItsTimes() {
    val keys = JourneyKeys(prefix)
    keys.createKey("j1")
    val store = LocationStore(newDir(), keys)
    val saver = LocationFixSaver(store)
    saver.save(RawFix(12.5, -33.25, 7.0, 1_700_000_000_123, 55_000, 55_100, false), "u1", "j1", 56_000)
    assertEquals(1, saver.count("u1", "j1"))
    val got = store.read("u1", "j1").single().details
    assertEquals(12.5, got.latitude, 0.0)
    assertEquals(-33.25, got.longitude, 0.0)
    assertEquals(7.0, got.accuracyM, 0.0)
    assertEquals(55_000L, got.recordedAtMs)
    assertEquals(1_700_000_000_123L, got.wallTimeMs)
    store.close()
  }

  @Test
  fun aFixWithoutAKeyIsNotSaved() {
    val store = LocationStore(newDir(), JourneyKeys(prefix))
    val saver = LocationFixSaver(store)
    try {
      saver.save(RawFix(1.0, 2.0, 3.0, 4, 5, 6, false), "u1", "j1", 7)
      org.junit.Assert.fail("should not save")
    } catch (e: Exception) {}
    assertEquals(0, saver.count("u1", "j1"))
    store.close()
  }

  @Test
  fun aSystemFixIsPutOnTheProtectedClockFromItsElapsedRealtime() {
    val l = Location("fused").apply {
      latitude = 10.0; longitude = 20.0; accuracy = 6f; time = 1_700_000_000_000
      elapsedRealtimeNanos = 98_500L * 1_000_000
    }
    val f = LocationConverter.rawFix(l, receivedProtectedMs = 100_000, receivedWallMs = 1_700_000_001_500)
    assertEquals(98_500L, f.recordedProtectedMs)
    assertEquals(100_000L, f.receivedProtectedMs)
    assertEquals(1_700_000_000_000L, f.recordedWallMs)
    assertEquals(6.0, f.accuracyM, 0.0)
  }

  @Test
  fun aFixWithoutElapsedRealtimeFallsBackToItsAgeOnTheWallClock() {
    val l = Location("fused").apply { latitude = 10.0; longitude = 20.0; accuracy = 6f; time = 1_700_000_098_500; elapsedRealtimeNanos = 0 }
    val f = LocationConverter.rawFix(l, receivedProtectedMs = 100_000, receivedWallMs = 1_700_000_100_000)
    assertEquals(98_500L, f.recordedProtectedMs)
  }

  @Test
  fun aFixWithoutAccuracyIsInvalidForTheGate() {
    val l = Location("fused").apply { latitude = 10.0; longitude = 20.0; time = 1; elapsedRealtimeNanos = 1_000_000 }
    assertTrue(LocationConverter.rawFix(l, 5, 5).accuracyM < 0)
  }

  @Test
  fun theTrackingNotificationSaysSoWhenTheEndCouldNotBeSaved() {
    assertFalse(TrackingNotification.body(wisetracker.core.Status.ACTIVE).contains("could not", ignoreCase = true))
    assertTrue(TrackingNotification.body(wisetracker.core.Status.ENDING).contains("could not save", ignoreCase = true))
  }
}
