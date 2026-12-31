package wisetracker.core

sealed interface GeofenceValidationResult

/** A validated geofence. [loiteringDelayMs] is 0 when absent; [extras] is null when none. */
data class GeofenceDefinition(
  val identifier: String,
  val latitude: Double,
  val longitude: Double,
  val radius: Double,
  val notifyOnEntry: Boolean,
  val notifyOnExit: Boolean,
  val notifyOnDwell: Boolean,
  val loiteringDelayMs: Long,
  val extras: Map<String, Any?>?,
) : GeofenceValidationResult

data class GeofenceInvalid(val field: String, val reason: String) : GeofenceValidationResult

/** [entryState]: 0 outside, 1 inside, 2 pending exit. */
data class StoredGeofence(val id: Long, val definition: GeofenceDefinition, val entryState: Int, val hits: Int, val stateUpdatedAt: Long?)

/** Checks a bridge payload map in a fixed order; the first failure wins (slice 10.1a design section 1). */
object GeofenceValidator {
  private const val MAX_DELAY = 9_007_199_254_740_991L

  fun validate(input: Map<String, Any?>): GeofenceValidationResult {
    if (input["vertices"] != null) return GeofenceInvalid("vertices", "polygon geofences not supported yet")
    val identifier = input["identifier"]
    if (identifier !is String || identifier.isEmpty()) return GeofenceInvalid("identifier", "must be a non-empty string")
    val latitude = number(input["latitude"])
    if (latitude == null || !latitude.isFinite() || latitude < -90.0 || latitude > 90.0) return GeofenceInvalid("latitude", "must be a number from -90 to 90")
    val longitude = number(input["longitude"])
    if (longitude == null || !longitude.isFinite() || longitude < -180.0 || longitude > 180.0) {
      return GeofenceInvalid("longitude", "must be a number from -180 to 180")
    }
    val radius = number(input["radius"])
    if (radius == null || !radius.isFinite() || radius <= 0.0) return GeofenceInvalid("radius", "must be a number above 0")
    val flags = mutableListOf<Boolean>()
    for (key in listOf("notifyOnEntry", "notifyOnExit", "notifyOnDwell")) {
      when (val v = input[key]) {
        null -> flags.add(false)
        is Boolean -> flags.add(v)
        else -> return GeofenceInvalid(key, "must be a boolean")
      }
    }
    val delay = delay(input["loiteringDelay"]) ?: return GeofenceInvalid("loiteringDelay", "must be an integer from 0 to 9007199254740991")
    val extras =
      when (val v = input["extras"]) {
        null -> null
        is Map<*, *> -> {
          @Suppress("UNCHECKED_CAST")
          v as Map<String, Any?>
        }
        else -> return GeofenceInvalid("extras", "must be an object")
      }
    return GeofenceDefinition(identifier, latitude, longitude, radius, flags[0], flags[1], flags[2], delay, extras)
  }

  private fun number(v: Any?): Double? = if (v is Number) v.toDouble() else null

  /** Null means invalid. An absent delay is 0. */
  private fun delay(v: Any?): Long? =
    when (v) {
      null -> 0L
      is Long -> v.takeIf { it in 0..MAX_DELAY }
      is Int -> v.toLong().takeIf { it >= 0 }
      is Number -> {
        val d = v.toDouble()
        if (d.isFinite() && d == Math.floor(d) && d >= 0.0 && d <= MAX_DELAY.toDouble()) d.toLong() else null
      }
      else -> null
    }
}
