package wisetracker.core

/** Which geofences-only wake sources are wanted (slice 10.2d design section 1). */
data class GeofenceWake(
  /** A proximity trigger around the last evaluation centre (Android: one Play geofence; iOS: significant changes on). */
  val proximity: Boolean,
  /** Android only: Fused location updates that feed the evaluation (option `geolocation.geofenceModeHighAccuracy`). */
  val highAccuracyUpdates: Boolean,
)

object GeofenceWakePlan {
  fun of(
    enabled: Boolean,
    mode: GeofenceTrackingMode,
    storedCount: Int,
    capacity: Int,
    highAccuracy: Boolean,
    platform: ConfigPlatform,
  ): GeofenceWake {
    val geofencesOnly = enabled && mode == GeofenceTrackingMode.GEOFENCES
    return GeofenceWake(
      proximity = geofencesOnly && storedCount > capacity,
      highAccuracyUpdates = geofencesOnly && highAccuracy && platform == ConfigPlatform.ANDROID,
    )
  }
}

/** Blocking calls on the coordinator worker. */
interface ProximityTriggerPort {
  /** Replaces any previous trigger. [exitIfOutside]: fire an exit at once when the device is already outside (design review fix 8). */
  fun arm(centreLat: Double, centreLon: Double, radiusM: Double, exitIfOutside: Boolean = false)

  /** Idempotent; works in a fresh process. */
  fun disarm()

  companion object {
    val NONE: ProximityTriggerPort =
      object : ProximityTriggerPort {
        override fun arm(centreLat: Double, centreLon: Double, radiusM: Double, exitIfOutside: Boolean) {}

        override fun disarm() {}
      }
  }
}

/** Android high-accuracy updates in geofences-only mode. Called on the runtime queue; `stop` works in a fresh process. */
interface GeofenceHighAccuracyPort {
  fun start(settings: MergedStreamSettings)

  fun stop()
}
