package wisetracker.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeofenceUnitTest {
  private val base = mapOf<String, Any?>("identifier" to "a", "latitude" to 1.0, "longitude" to 2.0, "radius" to 3.0)

  private fun field(vararg kv: Pair<String, Any?>) = (GeofenceValidator.validate(base + kv) as? GeofenceInvalid)?.field

  @Test
  fun `non-finite numbers are invalid`() {
    assertEquals("latitude", field("latitude" to Double.NaN))
    assertEquals("longitude", field("longitude" to Double.POSITIVE_INFINITY))
    assertEquals("radius", field("radius" to Double.POSITIVE_INFINITY))
    assertEquals("radius", field("radius" to Double.NaN))
    assertEquals("loiteringDelay", field("loiteringDelay" to Double.NaN))
  }

  @Test
  fun `bridge integers (Long and Int) are numbers`() {
    val r = GeofenceValidator.validate(mapOf("identifier" to "a", "latitude" to 1L, "longitude" to 2, "radius" to 3L, "loiteringDelay" to 7L))
    assertEquals(GeofenceDefinition("a", 1.0, 2.0, 3.0, false, false, false, 7L, null), r)
  }

  @Test
  fun `every invalid result has a reason`() {
    val r = GeofenceValidator.validate(base + ("vertices" to listOf<Any>())) as GeofenceInvalid
    assertEquals("polygon geofences not supported yet", r.reason)
  }

  @Test
  fun `request ids are the prefix plus the id and parse back`() {
    assertEquals("wisetracker.geofence.42", GeofenceRequestId.of(42))
    assertEquals(42L, GeofenceRequestId.parse("wisetracker.geofence.42"))
    for (bad in listOf("", "wisetracker.geofence.", "wisetracker.geofence.0", "wisetracker.geofence.-1", "wisetracker.geofence.4x", "wisetracker.geofence.+4", "other.42", "wisetracker.geofence.1.2", " wisetracker.geofence.4", "wisetracker.geofence.99999999999999999999"))
      assertNull(GeofenceRequestId.parse(bad), bad)
  }

  @Test
  fun `slot capacity`() {
    assertEquals(19, GeofenceSlots.ios(0))
    assertEquals(4, GeofenceSlots.ios(15))
    assertEquals(0, GeofenceSlots.ios(19))
    assertEquals(0, GeofenceSlots.ios(40))
    assertEquals(96, GeofenceSlots.android(null))
    assertEquals(50, GeofenceSlots.android(50))
    assertEquals(96, GeofenceSlots.android(500))
    assertEquals(0, GeofenceSlots.android(-4))
    assertEquals(37, GeofenceSlots.lowerAfterTooMany(37))
    assertEquals(0, GeofenceSlots.lowerAfterTooMany(-1))
  }

  @Test
  fun `selectAll drops too-large rows and returns the rest in id order`() {
    val rows = listOf(sg(3, radius = 10.0), sg(1, radius = 900.0), sg(2, radius = 20.0))
    assertEquals(listOf(2L, 3L), GeofenceSelector.selectAll(rows, 10, 500.0).map { it.id })
    assertEquals(listOf(1L, 2L, 3L), GeofenceSelector.selectAll(rows, 10, null).map { it.id })
  }

  @Test
  fun `search radius and box distance`() {
    assertEquals(1050.0, GeofenceSelector.searchRadius(1000.0, 50.0))
    assertEquals(1000.0, GeofenceSelector.searchRadius(10.0, -5.0))
    assertEquals(5100.0, GeofenceSelector.searchRadius(5000.0, 100.0))
    assertEquals(3050.0, GeofenceSelector.boxDistance(1050.0, 2000.0))
  }

  // Property: every point within the distance of the centre lies in one of the returned ranges.
  @Test
  fun `GeoBox contains every point within the distance`() {
    val rnd = Random(20261204)
    val r = 6_371_008.8
    var checked = 0
    repeat(4000) { n ->
      val lat = if (n % 4 == 0) (85 + rnd.nextDouble() * 5) * (if (rnd.nextBoolean()) 1 else -1) else rnd.nextDouble() * 180 - 90
      val lon = if (n % 4 == 1) (179 + rnd.nextDouble()) * (if (rnd.nextBoolean()) 1 else -1) else rnd.nextDouble() * 360 - 180
      val distance = if (n % 7 == 0) rnd.nextDouble() * 12_000_000 else rnd.nextDouble() * 300_000
      val ranges = GeoBox.around(lat, lon, distance)
      repeat(5) {
        val d = rnd.nextDouble() * distance
        val bearing = rnd.nextDouble() * 2 * PI
        val la1 = Math.toRadians(lat)
        val lo1 = Math.toRadians(lon)
        val ang = d / r
        val la2 = asin(sin(la1) * cos(ang) + cos(la1) * sin(ang) * cos(bearing))
        val lo2 = lo1 + atan2(sin(bearing) * sin(ang) * cos(la1), cos(ang) - sin(la1) * sin(la2))
        val pLat = Math.toDegrees(la2)
        var pLon = Math.toDegrees(lo2)
        while (pLon > 180) pLon -= 360
        while (pLon < -180) pLon += 360
        if (GeoMath.haversineMeters(lat, lon, pLat, pLon) <= distance) {
          checked++
          val inside = ranges.any { pLat in (it.minLat - 1e-9)..(it.maxLat + 1e-9) && pLon in (it.minLon - 1e-9)..(it.maxLon + 1e-9) }
          assertTrue(inside, "($pLat,$pLon) outside box of ($lat,$lon,$distance): $ranges")
        }
      }
    }
    assertTrue(checked >= 2000, "only $checked points checked")
  }

  @Test
  fun `haversine is symmetric`() {
    assertTrue(abs(GeoMath.haversineMeters(10.0, 20.0, -5.0, 100.0) - GeoMath.haversineMeters(-5.0, 100.0, 10.0, 20.0)) < 1e-6)
  }
}
