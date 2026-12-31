package wisetracker.core

import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

private class SwitchableProvider : LocationProviderPort {
  val failStart = AtomicBoolean(false)
  val starts = java.util.concurrent.atomic.AtomicInteger(0)
  override val hasForegroundPermission: Boolean = true
  override val isApproximateOnly: Boolean = false

  override fun startOrUpdateStream(settings: MergedStreamSettings) {
    if (failStart.get()) throw SecurityException("location revoked")
    starts.incrementAndGet()
  }

  override fun stopStream() {}
}

private class SwitchableTimer : LocationTimerScheduler {
  val fail = AtomicBoolean(false)

  override fun schedule(delayMs: Long, block: () -> Unit): CancellableTimer {
    if (fail.get()) throw IllegalStateException("timer pool closed")
    return CancellableTimer {}
  }
}

private class StillClock(private val now: Long = 50_000L) : ProtectedClock {
  override fun nowMs(): Long = now
}

/** A throw anywhere inside getCurrentPosition must fail its future; callers such as the RPC worker wait on it. */
class CurrentPositionFailureTest {
  private fun runtime(provider: SwitchableProvider, hub: LocationHub, timer: SwitchableTimer, sink: (TrackingEvent<Any?>) -> Unit = {}) =
    TrackingRuntimeCore(
      platform = ConfigPlatform.ANDROID,
      locationHub = hub,
      clock = StillClock(),
      timerScheduler = timer,
    ).also {
      it.attachBridge("b1", sink)
      it.ready("b1", emptyMap()).get(5, TimeUnit.SECONDS)
    }

  @Test
  fun getCurrentPositionFailsWithTheProviderErrorWhenStartingLocationThrows() {
    val provider = SwitchableProvider()
    val hub = LocationHub(provider)
    val runtime = runtime(provider, hub, SwitchableTimer())
    try {
      provider.failStart.set(true)
      val error = assertFailsWith<ExecutionException> { runtime.getCurrentPosition().get(2, TimeUnit.SECONDS) }
      assertIs<SecurityException>(error.cause)
      assertEquals(0, hub.activeLeaseCount, "the failed request must not keep a location lease")
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aRetryAfterAFailedProviderStartStartsLocationAgain() {
    val provider = SwitchableProvider()
    val hub = LocationHub(provider)
    val runtime = runtime(provider, hub, SwitchableTimer())
    try {
      provider.failStart.set(true)
      assertFailsWith<ExecutionException> { runtime.getCurrentPosition().get(2, TimeUnit.SECONDS) }
      provider.failStart.set(false)

      runtime.getCurrentPosition()
      val deadline = System.nanoTime() + 2_000_000_000L
      while (hub.activeLeaseCount < 1 && System.nanoTime() < deadline) Thread.sleep(5)
      assertEquals(1, provider.starts.get(), "the retry must start the location provider")
    } finally {
      runtime.close()
    }
  }

  @Test
  fun getCurrentPositionFailsAndReleasesItsLeaseWhenSchedulingTheTimeoutThrows() {
    val provider = SwitchableProvider()
    val hub = LocationHub(provider)
    val timer = SwitchableTimer()
    val runtime = runtime(provider, hub, timer)
    try {
      timer.fail.set(true)
      val error = assertFailsWith<ExecutionException> { runtime.getCurrentPosition().get(2, TimeUnit.SECONDS) }
      assertIs<IllegalStateException>(error.cause)
      assertEquals("timer pool closed", error.cause?.message)
      assertEquals(0, hub.activeLeaseCount, "the failed request must not keep a location lease")
    } finally {
      runtime.close()
    }
  }

  @Test
  fun getCurrentPositionFailsWhenFinishingTheLiveFixThrows() {
    val provider = SwitchableProvider()
    val hub = LocationHub(provider)
    val failFinal = AtomicBoolean(false)
    val runtime =
      runtime(provider, hub, SwitchableTimer()) { event ->
        @Suppress("UNCHECKED_CAST")
        val payload = event.payload as? Map<String, Any?>
        if (failFinal.get() && event.name == "location" && payload?.get("sample") == false) {
          throw IllegalStateException("bridge gone")
        }
      }
    try {
      runtime.start().get(5, TimeUnit.SECONDS)
      failFinal.set(true)
      val future = runtime.getCurrentPosition(mapOf("samples" to 1, "persist" to true))
      val deadline = System.nanoTime() + 2_000_000_000L
      while (hub.activeLeaseCount < 1 && System.nanoTime() < deadline) Thread.sleep(5)
      hub.deliverLocations(
        listOf(LocationFix(latitude = 50.0, longitude = 30.0, accuracy = 5.0, timestampMs = 1_700_000_000_000L, elapsedRealtimeMs = 50_100L))
      )
      val error = assertFailsWith<ExecutionException> { future.get(2, TimeUnit.SECONDS) }
      assertEquals("bridge gone", error.cause?.message)
    } finally {
      failFinal.set(false)
      runtime.close()
    }
  }
}
