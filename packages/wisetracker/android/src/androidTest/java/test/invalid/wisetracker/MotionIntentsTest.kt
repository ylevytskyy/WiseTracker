package test.invalid.wisetracker

import android.app.PendingIntent
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import wisetracker.core.AlarmKind

class MotionIntentsTest {
  private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

  @After
  fun tearDown() {
    for (kind in AlarmKind.entries) TrackingIntents.alarm(ctx, kind, null).cancel()
  }

  @Test
  fun eachAlarmKindKeepsOnePendingIntentIdentityWhateverTheToken() {
    for (kind in AlarmKind.entries) {
      assertEquals(TrackingIntents.alarm(ctx, kind, 1L), TrackingIntents.alarm(ctx, kind, 2L))
      assertEquals(TrackingIntents.alarm(ctx, kind, 1L).hashCode(), TrackingIntents.alarm(ctx, kind, null).hashCode())
    }
  }

  @Test
  fun alarmKindsDoNotShareAPendingIntent() {
    val all = AlarmKind.entries.map { TrackingIntents.alarm(ctx, it, 1L) }
    for (i in all.indices) for (j in all.indices) if (i != j) assertNotEquals(all[i], all[j])
  }

  @Test
  fun anExistingAlarmPendingIntentCanBeFoundAgainWithoutCreatingOne() {
    TrackingIntents.alarm(ctx, AlarmKind.HEARTBEAT, 5L)
    assertNotNull(TrackingIntents.findAlarm(ctx, AlarmKind.HEARTBEAT))
    TrackingIntents.alarm(ctx, AlarmKind.HEARTBEAT, 5L).cancel()
    assertEquals(null, TrackingIntents.findAlarm(ctx, AlarmKind.HEARTBEAT))
  }

  @Test
  fun theActivityGeofenceAndSignificantChangePendingIntentsAreStableAndDistinct() {
    assertEquals(TrackingIntents.activity(ctx), TrackingIntents.activity(ctx))
    assertEquals(TrackingIntents.geofence(ctx), TrackingIntents.geofence(ctx))
    assertEquals(TrackingIntents.significantChanges(ctx), TrackingIntents.significantChanges(ctx))
    val three = setOf(TrackingIntents.activity(ctx), TrackingIntents.geofence(ctx), TrackingIntents.significantChanges(ctx))
    assertEquals(3, three.size)
  }

  @Test
  fun theAlarmTokenAndKindTravelAsExtrasOnTheIntent() {
    val intent = TrackingIntents.alarmIntent(ctx, AlarmKind.STOP_TIMEOUT, 77L)
    assertEquals(TrackingAlarmReceiver::class.java.name, intent.component?.className)
    assertEquals(77L, intent.getLongExtra(TrackingIntents.EXTRA_TOKEN, -1L))
    assertEquals("STOP_TIMEOUT", intent.getStringExtra(TrackingIntents.EXTRA_KIND))
  }

  @Test
  fun aWakeCallsFinishExactlyOnceWhenProcessingCompletes() {
    val finished = AtomicInteger()
    val done = CountDownLatch(1)
    SavedCommandRunner.run(
      ctx, ReceivedCommands(emptyList()), { finished.incrementAndGet(); done.countDown() },
      timeoutMs = 5_000L, processor = { _, _ -> },
    )
    assertTrue(done.await(5, TimeUnit.SECONDS))
    Thread.sleep(300)
    assertEquals(1, finished.get())
  }

  @Test
  fun aWakeCallsFinishExactlyOnceAfterTheTimeoutWhenProcessingHangs() {
    val finished = AtomicInteger()
    val done = CountDownLatch(1)
    val release = CountDownLatch(1)
    val started = System.nanoTime()
    SavedCommandRunner.run(
      ctx, ReceivedCommands(emptyList()), { finished.incrementAndGet(); done.countDown() },
      timeoutMs = 300L, processor = { _, _ -> release.await(5, TimeUnit.SECONDS) },
    )
    assertTrue(done.await(3, TimeUnit.SECONDS))
    val tookMs = (System.nanoTime() - started) / 1_000_000
    assertTrue("finished at the timeout, not when processing ended ($tookMs ms)", tookMs in 250..2_500)
    release.countDown()
    Thread.sleep(500)
    assertEquals(1, finished.get())
  }
}
