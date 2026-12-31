package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HubFreshFixPortTest {
  private val provider = FakeLocationProvider()
  private val hub = LocationHub(provider)
  private val timers = FakeTimerScheduler()
  private val log = FakeGeofenceLog()
  private val results = mutableListOf<TFix?>()

  private fun lf(acc: Double) = LocationFix(latitude = 10.5, longitude = 20.25, accuracy = acc, timestampMs = 5_000L, elapsedRealtimeMs = 9_000L)

  @Test
  fun `the fix is mapped to a TFix`() {
    HubFreshFixPort(hub, timers, log = log).request { results.add(it) }
    hub.deliverLocations(listOf(lf(12.0)))
    assertEquals(listOf<TFix?>(TFix(10.5, 20.25, 12.0, 5_000L)), results)
    assertTrue(log.lines.contains("geofence fresh fix: result=fix"))
  }

  @Test
  fun `each request takes one lease and gives it back`() {
    val port = HubFreshFixPort(hub, timers)
    port.request { results.add(it) }
    assertEquals(1, hub.activeLeaseCount)
    port.request { results.add(it) }
    assertEquals(2, hub.activeLeaseCount)
    hub.deliverLocations(listOf(lf(5.0)))
    assertEquals(0, hub.activeLeaseCount)
    assertEquals(2, results.size)
  }

  @Test
  fun `no fix gives null without a fallback`() {
    HubFreshFixPort(hub, timers, log = log).request { results.add(it) }
    timers.fireAll()
    assertEquals(listOf<TFix?>(null), results)
    assertTrue(log.lines.contains("geofence fresh fix: result=none"))
  }

  @Test
  fun `no fix uses the fallback`() {
    val fallback = TFix(1.0, 2.0, 30.0, 4_000L)
    HubFreshFixPort(hub, timers, fallback = { fallback }, log = log).request { results.add(it) }
    timers.fireAll()
    assertEquals(listOf<TFix?>(fallback), results)
    assertTrue(log.lines.contains("geofence fresh fix: result=fallback"))
  }

  @Test
  fun `a fallback that has nothing gives null`() {
    HubFreshFixPort(hub, timers, fallback = { null }).request { results.add(it) }
    timers.fireAll()
    assertEquals(listOf<TFix?>(null), results)
  }

  @Test
  fun `the fallback is not asked when a fix came`() {
    var asked = false
    HubFreshFixPort(hub, timers, fallback = { asked = true; null }).request { results.add(it) }
    hub.deliverLocations(listOf(lf(8.0)))
    assertFalse(asked)
  }

  @Test
  fun `defaults are 10 seconds and 20 meters under the geofence owner`() {
    HubFreshFixPort(hub, timers).request { results.add(it) }
    assertEquals(10_000L, timers.scheduled.single().delayMs)
    hub.deliverLocations(listOf(lf(21.0)))
    assertTrue(results.isEmpty())
    hub.deliverLocations(listOf(lf(20.0).copy(elapsedRealtimeMs = 10_000L)))
    assertEquals(20.0, results.single()!!.accuracy)
  }

  @Test
  fun `nothing logged carries a coordinate`() {
    HubFreshFixPort(hub, timers, log = log).request { results.add(it) }
    hub.deliverLocations(listOf(lf(8.0)))
    assertTrue(log.lines.none { it.contains("10.5") || it.contains("20.25") })
  }
}
