package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SingleFixRequestTest {
  private val provider = FakeLocationProvider()
  private val hub = LocationHub(provider)
  private val timers = FakeTimerScheduler()
  private val results = mutableListOf<LocationFix?>()
  private var t = 0L

  private fun fix(accuracy: Double, lat: Double = 1.0) =
    LocationFix(latitude = lat, longitude = 2.0, accuracy = accuracy, timestampMs = 1_000L + t, elapsedRealtimeMs = ++t * 1000)

  private fun start(target: Double = 20.0, timeoutMs: Long = 10_000L) =
    SingleFixRequest.start(hub, "owner", SingleFixRequest.HIGH_ONE_SECOND, timers, timeoutMs, target) { results.add(it) }

  @Test
  fun `done at the first fix within the target accuracy, with the lease and timer released`() {
    start()
    assertEquals(1, hub.activeLeaseCount)
    val good = fix(15.0)
    hub.deliverLocations(listOf(fix(40.0), good))
    assertEquals(listOf<LocationFix?>(good), results)
    assertEquals(0, hub.activeLeaseCount)
    assertTrue(timers.scheduled.isEmpty())
  }

  @Test
  fun `the target accuracy itself counts as good enough`() {
    start(target = 20.0)
    val edge = fix(20.0)
    hub.deliverLocations(listOf(edge))
    assertEquals(listOf<LocationFix?>(edge), results)
  }

  @Test
  fun `at the timeout the best fix seen is delivered`() {
    start()
    val best = fix(30.0, lat = 5.0)
    hub.deliverLocations(listOf(fix(50.0), best, fix(35.0)))
    assertTrue(results.isEmpty())
    assertEquals(10_000L, timers.scheduled.single().delayMs)
    timers.fireAll()
    assertEquals(listOf<LocationFix?>(best), results)
    assertEquals(0, hub.activeLeaseCount)
  }

  @Test
  fun `a hub error delivers the best fix seen`() {
    start()
    val best = fix(40.0)
    hub.deliverLocations(listOf(best))
    hub.deliverError(LocationErrorCode.LOCATION_UNKNOWN)
    assertEquals(listOf<LocationFix?>(best), results)
    assertEquals(0, hub.activeLeaseCount)
    assertTrue(timers.scheduled.isEmpty())
  }

  @Test
  fun `nothing seen gives null at the timeout and on error`() {
    start()
    timers.fireAll()
    assertEquals(listOf<LocationFix?>(null), results)
    start()
    hub.deliverError(LocationErrorCode.PERMISSION_DENIED)
    assertEquals(listOf<LocationFix?>(null, null), results)
  }

  @Test
  fun `done runs once even when a fix, the timer and an error all follow`() {
    start()
    val first = fix(10.0)
    hub.deliverLocations(listOf(first))
    hub.deliverLocations(listOf(fix(5.0)))
    hub.deliverError(LocationErrorCode.LOCATION_UNKNOWN)
    timers.fireAll()
    assertEquals(listOf<LocationFix?>(first), results)
  }

  @Test
  fun `cancel releases the lease and the timer and never calls done`() {
    val handle = start()
    hub.deliverLocations(listOf(fix(50.0)))
    handle.cancel()
    assertEquals(0, hub.activeLeaseCount)
    assertTrue(timers.scheduled.isEmpty())
    hub.deliverLocations(listOf(fix(5.0)))
    assertTrue(results.isEmpty())
    handle.cancel()
  }

  @Test
  fun `a timer that fires after cancel never calls done`() {
    val handle = start()
    val fire = timers.scheduled.single().block
    handle.cancel()
    fire()
    assertTrue(results.isEmpty())
  }

  @Test
  fun `a fix the provider delivers while the lease is being taken settles once and releases the timer and lease`() {
    lateinit var reentrantHub: LocationHub
    val good = fix(10.0)
    val provider =
      object : LocationProviderPort {
        override val hasForegroundPermission = true
        override val isApproximateOnly = false
        private var delivered = false

        override fun startOrUpdateStream(settings: MergedStreamSettings) {
          if (delivered) return
          delivered = true
          reentrantHub.deliverLocations(listOf(good))
        }

        override fun stopStream() {}
      }
    reentrantHub = LocationHub(provider)
    SingleFixRequest.start(reentrantHub, "owner", SingleFixRequest.HIGH_ONE_SECOND, timers, 10_000L, 20.0) { results.add(it) }
    assertEquals(listOf<LocationFix?>(good), results)
    assertTrue(timers.scheduled.isEmpty())
    assertEquals(0, reentrantHub.activeLeaseCount)
  }

  @Test
  fun `it asks for high accuracy every second with background updates and keeps identical fixes`() {
    start()
    val s = provider.startCalls.single()
    assertEquals(DesiredAccuracy.HIGH, s.accuracy)
    assertEquals(0.0, s.distanceFilterMeters)
    assertEquals(1_000L, s.intervalMs)
    assertTrue(s.allowsBackgroundUpdates)
  }

  @Test
  fun `a fix with accuracy below zero is ignored`() {
    start()
    hub.deliverLocations(listOf(fix(-1.0)))
    assertTrue(results.isEmpty())
    timers.fireAll()
    assertNull(results.single())
  }
}
