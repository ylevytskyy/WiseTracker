package wisetracker.core

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

object GeoMath {
  const val EARTH_RADIUS_M = 6_371_008.8

  fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val dp = p2 - p1
    val dl = Math.toRadians(lon2 - lon1)
    val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
    return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
  }
}

/** A box in degrees. [minLon] <= [maxLon]; a box across the antimeridian is returned as two ranges. */
data class LatLonRange(val minLat: Double, val maxLat: Double, val minLon: Double, val maxLon: Double)

/** Bounding coordinates of a circle (J. Matuschek). Every point within the distance lies in one returned range. */
object GeoBox {
  fun around(lat: Double, lon: Double, distanceM: Double): List<LatLonRange> {
    val half = PI / 2
    val r = distanceM / GeoMath.EARTH_RADIUS_M
    val latRad = Math.toRadians(lat)
    val lonRad = Math.toRadians(lon)
    val minLat = latRad - r
    val maxLat = latRad + r
    if (r < half && minLat > -half && maxLat < half) {
      val s = sin(r) / cos(latRad)
      if (s <= 1.0) {
        val dLon = asin(s)
        val minLon = lonRad - dLon
        val maxLon = lonRad + dLon
        return when {
          minLon < -PI -> listOf(range(minLat, maxLat, minLon + 2 * PI, PI), range(minLat, maxLat, -PI, maxLon))
          maxLon > PI -> listOf(range(minLat, maxLat, minLon, PI), range(minLat, maxLat, -PI, maxLon - 2 * PI))
          else -> listOf(range(minLat, maxLat, minLon, maxLon))
        }
      }
    }
    if (r >= half) return listOf(range(-half, half, -PI, PI))
    return listOf(range(max(minLat, -half), min(maxLat, half), -PI, PI))
  }

  private fun range(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double) =
    LatLonRange(Math.toDegrees(minLat), Math.toDegrees(maxLat), Math.toDegrees(minLon), Math.toDegrees(maxLon))
}
