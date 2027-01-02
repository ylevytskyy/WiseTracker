package test.invalid.wisetracker

import android.content.ComponentName
import android.content.Intent
import android.location.Location
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.common.internal.safeparcel.SafeParcelableSerializer
import com.google.android.gms.location.LocationResult
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tracking fixes arrive as broadcasts, which reach a frozen app; a callback does not. */
class TrackingLocationReceiverTest {
  private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

  @After
  fun tearDown() {
    TrackingLocationDelivery.sink = null
  }

  private fun intent(vararg lats: Double) =
    Intent().setComponent(ComponentName(ctx, TrackingLocationReceiver::class.java)).also { intent ->
      SafeParcelableSerializer.serializeToIntentExtra(
        LocationResult.create(lats.map { lat -> Location("fused").apply { latitude = lat; longitude = 20.0; accuracy = 6f; time = 1_700_000_000_000 } }),
        intent, "com.google.android.gms.location.EXTRA_LOCATION_RESULT_BYTES",
      )
    }

  @Test
  fun broadcastsAreHandledInOrderOffTheMainThreadAndEachFinishesOnce() {
    val seen = CopyOnWriteArrayList<Double>()
    val threads = CopyOnWriteArrayList<String>()
    TrackingLocationDelivery.sink = { _, result ->
      threads.add(Thread.currentThread().name)
      // The first is slow: a pool would let the later ones overtake it.
      if (seen.isEmpty()) Thread.sleep(300)
      seen.addAll(result.locations.map { it.latitude })
    }
    val finishes = AtomicInteger()
    val done = CountDownLatch(3)
    val receiver = TrackingLocationReceiver()
    for (i in listOf(intent(1.0, 2.0), intent(3.0), intent(4.0))) receiver.handle(ctx, i) { { finishes.incrementAndGet(); done.countDown() } }
    assertTrue(done.await(10, TimeUnit.SECONDS))
    Thread.sleep(200)
    assertEquals(listOf(1.0, 2.0, 3.0, 4.0), seen.toList())
    assertEquals(3, finishes.get())
    assertTrue(threads.none { it == "main" })
  }

  @Test
  fun aFailureOrAHangStillFinishesTheBroadcast() {
    TrackingLocationDelivery.sink = { _, _ -> throw IllegalStateException("no") }
    val failed = CountDownLatch(1)
    TrackingLocationReceiver().handle(ctx, intent(1.0)) { { failed.countDown() } }
    assertTrue(failed.await(5, TimeUnit.SECONDS))

    val release = CountDownLatch(1)
    TrackingLocationDelivery.sink = { _, _ -> release.await(10, TimeUnit.SECONDS) }
    val hung = CountDownLatch(1)
    TrackingLocationReceiver().handle(ctx, intent(1.0), timeoutMs = 300L) { { hung.countDown() } }
    assertTrue("finished at the timeout", hung.await(3, TimeUnit.SECONDS))
    release.countDown()
  }

  @Test
  fun anIntentWithoutALocationIsIgnored() {
    val begun = AtomicInteger()
    TrackingLocationReceiver().handle(ctx, Intent()) { begun.incrementAndGet(); {} }
    assertEquals(0, begun.get())
  }

  @Test
  fun theReceiverIsPrivateAndItsPendingIntentIsStableAndItsOwn() {
    assertFalse(ctx.packageManager.getReceiverInfo(ComponentName(ctx, TrackingLocationReceiver::class.java), 0).exported)
    assertEquals(TrackingIntents.trackingLocation(ctx), TrackingIntents.trackingLocation(ctx))
    for (other in listOf(TrackingIntents.significantChanges(ctx), TrackingIntents.geofenceLocation(ctx), TrackingIntents.activity(ctx))) {
      assertNotEquals(other, TrackingIntents.trackingLocation(ctx))
    }
  }
}
