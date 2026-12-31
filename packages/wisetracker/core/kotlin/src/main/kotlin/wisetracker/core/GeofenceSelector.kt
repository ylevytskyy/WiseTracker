package wisetracker.core

import kotlin.math.max

/** [accuracy] in metres; [monotonicMs] is the monotonic time of the fix (0 when unused); [timeMs] is its wall time (0 when unknown). */
data class GeofenceFix(val lat: Double, val lon: Double, val accuracy: Double, val monotonicMs: Long = 0, val timeMs: Long = 0) {
  /** Finite coordinates in range and a finite accuracy above zero. */
  val isUsable: Boolean
    get() = lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0 && accuracy.isFinite() && accuracy > 0.0
}

data class GeofenceLast(val lat: Double, val lon: Double, val monotonicMs: Long)

object GeofenceSelector {
  fun searchRadius(proximityRadius: Double, accuracy: Double): Double = max(1000.0, proximityRadius) + max(0.0, accuracy)

  fun boxDistance(searchRadius: Double, maxStoredRadius: Double): Double = searchRadius + maxStoredRadius

  /** [candidates] are the store's box rows plus every row with a non-zero entry state; duplicates are allowed. */
  fun select(
    location: GeofenceFix,
    candidates: List<StoredGeofence>,
    capacity: Int,
    proximityRadius: Double,
    maxRegisterableRadius: Double?,
  ): List<StoredGeofence> {
    val search = searchRadius(proximityRadius, location.accuracy)
    class Ranked(val row: StoredGeofence, val edge: Double, val centre: Double)
    return candidates
      .distinctBy { it.id }
      .filter { maxRegisterableRadius == null || it.definition.radius <= maxRegisterableRadius }
      .map {
        val centre = GeoMath.haversineMeters(location.lat, location.lon, it.definition.latitude, it.definition.longitude)
        Ranked(it, max(0.0, centre - it.definition.radius), centre)
      }
      .filter { it.row.entryState != 0 || it.edge <= search }
      .sortedWith(compareBy<Ranked>({ it.row.entryState == 0 }, { it.edge }, { it.centre }, { it.row.id }))
      .take(max(0, capacity))
      .map { it.row }
  }

  /** The geofences-mode rule when everything fits: drop too-large rows, keep the rest in id order. */
  fun selectAll(all: List<StoredGeofence>, capacity: Int, maxRegisterableRadius: Double?): List<StoredGeofence> =
    all
      .filter { maxRegisterableRadius == null || it.definition.radius <= maxRegisterableRadius }
      .sortedBy { it.id }
      .take(max(0, capacity))
}

object GeofenceSlots {
  fun ios(foreignRegionCount: Int): Int = max(0, 20 - 1 - foreignRegionCount)

  fun android(lowered: Int?): Int = max(0, minOf(96, lowered ?: 96))

  fun lowerAfterTooMany(currentRegistered: Int): Int = max(0, currentRegistered)
}

object GeofenceTrigger {
  fun shouldEvaluate(last: GeofenceLast?, fix: GeofenceFix, proximityRadius: Double): Boolean {
    if (!fix.accuracy.isFinite() || fix.accuracy <= 0.0) return false
    if (!fix.lat.isFinite() || !fix.lon.isFinite() || fix.lat < -90.0 || fix.lat > 90.0 || fix.lon < -180.0 || fix.lon > 180.0) return false
    if (last == null) return true
    if (max(0L, fix.monotonicMs - last.monotonicMs) >= 60_000L) return true
    return GeoMath.haversineMeters(last.lat, last.lon, fix.lat, fix.lon) >= max(1000.0, proximityRadius) / 2
  }
}

object GeofenceRequestId {
  private const val PREFIX = "wisetracker.geofence."

  fun of(id: Long): String = PREFIX + id

  /** The id of a request id made by [of]; null for anything else. */
  fun parse(requestId: String): Long? {
    if (!requestId.startsWith(PREFIX)) return null
    val digits = requestId.substring(PREFIX.length)
    if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
    return digits.toLongOrNull()?.takeIf { it > 0 }
  }
}
