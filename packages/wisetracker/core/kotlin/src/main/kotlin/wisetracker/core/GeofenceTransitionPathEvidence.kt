package wisetracker.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max

/** Finds proof of a missed visit in a short journal of fixes (slice 10.2). */
object PathEvidence {
  const val WINDOW_MS = 1_800_000L
  const val MAX_POINTS = 500
  const val MAX_GAP_MS = 120_000L

  /** Usable points within the window and not in the future, oldest first, at most the newest [MAX_POINTS]. */
  fun prune(points: List<TFix>, nowMs: Long): List<TFix> =
    points.filter { it.isUsable && it.timeMs >= nowMs - WINDOW_MS && it.timeMs <= nowMs }.sortedBy { it.timeMs }.takeLast(MAX_POINTS)

  /** The fix that proves a visit to [g] by [untilMs]: a clearly inside point, or the closest point of a credible segment. */
  fun findVisit(g: TGeofence, points: List<TFix>, untilMs: Long, maxImpliedSpeedMps: Double): TFix? {
    val p = prune(points, untilMs)
    for (i in p.indices.reversed()) {
      if (g.clearlyInside(p[i])) return p[i]
      if (i == 0) continue
      segmentVisit(g, p[i - 1], p[i], maxImpliedSpeedMps)?.let {
        return it
      }
    }
    return null
  }

  private fun segmentVisit(g: TGeofence, a: TFix, b: TFix, maxImpliedSpeedMps: Double): TFix? {
    val gap = b.timeMs - a.timeMs
    if (gap <= 0 || gap > MAX_GAP_MS) return null
    if (maxImpliedSpeedMps > 0 && GeoMath.haversineMeters(a.lat, a.lon, b.lat, b.lon) / (gap / 1000.0) > maxImpliedSpeedMps) return null
    val radius = GeoMath.EARTH_RADIUS_M
    val cosLat = cos(Math.toRadians(g.lat))
    fun x(f: TFix): Double = wrap(Math.toRadians(f.lon - g.lon)) * cosLat * radius
    fun y(f: TFix): Double = Math.toRadians(f.lat - g.lat) * radius
    val ax = x(a)
    val ay = y(a)
    // The step from a to b is wrapped on its own, so the segment is the short way between them (never around the globe).
    val dx = wrap(Math.toRadians(b.lon - a.lon)) * cosLat * radius
    val dy = y(b) - ay
    val len2 = dx * dx + dy * dy
    val t = if (len2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / len2).coerceIn(0.0, 1.0)
    val cx = ax + t * dx
    val cy = ay + t * dy
    val accuracy = max(a.accuracy, b.accuracy)
    if (hypot(cx, cy) >= g.radius - accuracy) return null
    val lat = g.lat + Math.toDegrees(cy / radius)
    val lon = if (abs(cosLat) < 1e-12) g.lon else g.lon + Math.toDegrees(cx / (radius * cosLat))
    return TFix(lat, wrapDegrees(lon), accuracy, b.timeMs)
  }

  /** Radians into [-PI, PI]. */
  private fun wrap(r: Double): Double {
    var v = r
    while (v > PI) v -= 2 * PI
    while (v < -PI) v += 2 * PI
    return v
  }

  private fun wrapDegrees(d: Double): Double = if (d > 180.0) d - 360.0 else if (d < -180.0) d + 360.0 else d
}
