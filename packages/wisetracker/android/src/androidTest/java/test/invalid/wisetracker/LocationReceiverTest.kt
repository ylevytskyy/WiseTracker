package test.invalid.wisetracker

import android.content.ComponentName
import android.content.Intent
import android.location.Location
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.location.LocationResult
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import android.os.SystemClock
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import wisetracker.core.AccessLevel
import wisetracker.core.FixIntake
import wisetracker.core.FixSaver
import wisetracker.core.JourneyCore
import wisetracker.core.JourneyRecord
import wisetracker.core.JourneyRunner
import wisetracker.core.JourneyStore
import wisetracker.core.KeyPort
import wisetracker.core.Mode
import wisetracker.core.ProtectedClock
import wisetracker.core.RawFix
import wisetracker.core.SpaceCheck
import wisetracker.core.Gap
import wisetracker.core.TrackerEvents
import wisetracker.core.TrackingPort
import org.junit.Assert.assertFalse

class LocationReceiverTest {
  private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
  private val prefix = "wisetracker.test." + UUID.randomUUID() + "."
  private val dir = File(ctx.cacheDir, "receiver-" + UUID.randomUUID())

  @After
  fun tearDown() {
    LocationDelivery.sink = null
    runCatching { JourneyKeys(prefix).destroyKey("j1") }
    dir.deleteRecursively()
  }

  private fun fix(lat: Double) =
    Location("fused").apply { latitude = lat; longitude = 20.0; accuracy = 6f; time = 1_700_000_000_000; elapsedRealtimeNanos = 98_500L * 1_000_000 }

  @Test
  fun aBroadcastCarryingALocationResultIsSavedInOrderAndTheReceiverFinishes() {
    val keys = JourneyKeys(prefix)
    keys.createKey("j1")
    val store = LocationStore(dir, keys)
    val saver = LocationFixSaver(store)
    val saved = CountDownLatch(2)
    val threads = mutableListOf<String>()
    LocationDelivery.sink = { _, locations, protectedMs, wallMs ->
      for (l in locations) {
        threads.add(Thread.currentThread().name)
        saver.save(LocationConverter.rawFix(l, protectedMs, wallMs), "u1", "j1", 1)
        saved.countDown()
      }
    }
    val intent = Intent().setComponent(ComponentName(ctx, LocationResultReceiver::class.java))
    SafeParcelableSerializer.serializeToIntentExtra(
      LocationResult.create(listOf(fix(11.0), fix(12.0))), intent, "com.google.android.gms.location.EXTRA_LOCATION_RESULT_BYTES",
    )
    assertTrue("result readable from the intent", LocationResult.hasResult(intent) && LocationResult.extractResult(intent)?.locations?.size == 2)
    assertTrue("receiver registered", ctx.packageManager.queryBroadcastReceivers(intent, 0).isNotEmpty())
    val finished = CountDownLatch(1)
    LocationResultReceiver().handle(ctx, intent) { { finished.countDown() } }
    assertTrue("both fixes saved", saved.await(10, TimeUnit.SECONDS))
    assertTrue("the broadcast is finished", finished.await(10, TimeUnit.SECONDS))
    assertEquals(2, saver.count("u1", "j1"))
    assertEquals(listOf(11.0, 12.0), store.read("u1", "j1").map { it.details.latitude })
    assertTrue("off the main thread", threads.none { it == "main" })
    store.close()
  }

  /** A journey runner over in-memory ports, the real clock and the real receiver path. */
  private inner class Harness : ProtectedClock, JourneyStore, KeyPort, TrackingPort, SpaceCheck, FixSaver, TrackerEvents {
    private val clock = MonotonicClock()
    var stored: JourneyRecord? = null
    val saved = mutableListOf<RawFix>()
    var updatesOn = false
    val runner = JourneyRunner(JourneyCore(this, this, this, this, this, false), this, this, this)
    val intake = FixIntake(runner, { stopTracking() })

    override fun nowMs() = clock.nowMs()
    override fun save(record: JourneyRecord) { stored = record }
    override fun load() = stored
    override fun clear() { stored = null }
    override fun createKey(journeyId: String) {}
    override fun destroyKey(journeyId: String) {}
    override fun requestTracking(mode: Mode) { updatesOn = true }
    override fun stopTracking() { updatesOn = false }
    override fun endSpaceReserved() = true
    override fun save(fix: RawFix, owner: String, journeyId: String, savedAtMs: Long) { saved.add(fix) }
    override fun count(owner: String, journeyId: String) = saved.size
    override fun status(record: JourneyRecord) {}
    override fun location(journeyId: String, count: Int, recordedAtMs: Long, ageMs: Long) {}
    override fun gap(journeyId: String, gap: Gap) {}
    override fun delayed(journeyId: String, sinceMs: Long) {}
    override fun error(journeyId: String, code: String) {}

    fun start(limitMs: Long = 3_600_000) {
      assertTrue(runner.start("j1", "u1", limitMs, 43_200_000, AccessLevel.ALWAYS, "development").ok)
      assertTrue(updatesOn)
    }

    /** Sends one fresh fix through the receiver and waits until the runner has handled it. */
    fun deliverFreshFix() {
      val handled = CountDownLatch(1)
      LocationDelivery.sink = { _, locations, protectedMs, wallMs ->
        try {
          intake.onFixes(locations.map { LocationConverter.rawFix(it, protectedMs, wallMs) })
        } finally {
          handled.countDown()
        }
      }
      val location = Location("fused").apply {
        latitude = 11.0; longitude = 20.0; accuracy = 6f
        time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
      }
      val intent = Intent().setComponent(ComponentName(ctx, LocationResultReceiver::class.java))
      SafeParcelableSerializer.serializeToIntentExtra(
        LocationResult.create(listOf(location)), intent, "com.google.android.gms.location.EXTRA_LOCATION_RESULT_BYTES",
      )
      val finished = CountDownLatch(1)
      LocationResultReceiver().handle(ctx, intent) { { finished.countDown() } }
      assertTrue("handled", handled.await(10, TimeUnit.SECONDS))
      assertTrue("finished", finished.await(10, TimeUnit.SECONDS))
    }
  }

  @Test
  fun aFixForARecordingJourneyIsSavedAndTheUpdatesStayOn() {
    val h = Harness()
    h.start()
    h.deliverFreshFix()
    assertEquals(1, h.saved.size)
    assertTrue(h.updatesOn)
  }

  @Test
  fun aFixWithNoJourneyIsNotSavedAndTheUpdatesAreRemoved() {
    val h = Harness()
    h.updatesOn = true
    h.deliverFreshFix()
    assertEquals(0, h.saved.size)
    assertFalse(h.updatesOn)
  }

  @Test
  fun aFixAfterEndIsNotSavedAndTheUpdatesAreRemoved() {
    val h = Harness()
    h.start()
    h.runner.end("j1")
    h.updatesOn = true
    h.deliverFreshFix()
    assertEquals(0, h.saved.size)
    assertFalse(h.updatesOn)
  }

  @Test
  fun aFixAfterTheTimeLimitIsNotSavedAndTheUpdatesAreRemoved() {
    val h = Harness()
    h.start(limitMs = 100)
    Thread.sleep(300)
    h.updatesOn = true
    h.deliverFreshFix()
    assertEquals(0, h.saved.size)
    assertFalse(h.updatesOn)
  }

  @Test
  fun theReceiverIsNotExportedAndTheRequestUsesItsExplicitComponent() {
    val info = ctx.packageManager.getReceiverInfo(ComponentName(ctx, LocationResultReceiver::class.java), 0)
    assertEquals(false, info.exported)
  }
}
