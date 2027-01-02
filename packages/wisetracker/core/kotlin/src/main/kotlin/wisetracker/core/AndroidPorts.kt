package wisetracker.core

/**
 * Ports the Android effect executor drives. Pure interfaces: the Android module implements them with
 * AlarmManager, SharedPreferences, ActivityRecognitionClient, GeofencingClient and WorkManager, and the
 * JVM tests fake them. None of them carries or stores a coordinate except the geofence anchor handed to
 * [StationaryGeofencePort.arm], which the OS keeps for the registration itself.
 */

/** Activity Recognition Transition API registration (Decision 12). */
interface ActivityRecognitionPort {
  /** The ACTIVITY_RECOGNITION runtime permission is granted. */
  val hasPermission: Boolean

  /**
   * Registers the transition request and returns at once; [callback] reports, on any thread and possibly
   * later, whether the OS accepted it. Never blocks: callers hold the executor lock.
   */
  fun register(callback: (Boolean) -> Unit)

  fun unregister()
}

/** The one 150 m EXIT geofence that wakes the app when the device leaves the stationary place (Decision 13). */
interface StationaryGeofencePort {
  /** Arms (or replaces) the geofence [id]; [callback] reports whether the OS accepted it. */
  fun arm(id: String, anchor: MotionAnchor, radiusMeters: Double, callback: (Boolean) -> Unit)

  fun remove(id: String)

  /** Removes every geofence this library owns (id prefix [StationaryRegionId.PREFIX]). */
  fun removeAllOwned()
}

/** The alarm kinds the executor schedules (Decision 4). Each kind has one stable PendingIntent identity. */
enum class AlarmKind {
  MOTION_TRIGGER_DELAY,
  STOP_TIMEOUT,
  ELAPSED_LIMIT,
  HEARTBEAT,
  MOVING_WATCHDOG,
  DEPARTURE_CHECK,
}

/** One-shot alarms that survive Doze (Decision 3). */
interface AlarmPort {
  /** True when an exact alarm may be scheduled (always on API 29-30). */
  val canScheduleExact: Boolean

  /** Replaces any pending alarm of [kind]. [triggerAtElapsedMs] is on the elapsed-realtime clock. */
  fun schedule(kind: AlarmKind, token: Long, triggerAtElapsedMs: Long)

  fun cancel(kind: AlarmKind)
}

/** What is saved for an alarm: kind, token, deadline and boot id, nothing else (Decision 5). */
data class SavedAlarm(val kind: AlarmKind, val token: Long, val deadlineElapsedMs: Long, val bootId: String)

interface AlarmStore {
  /** Saves [alarm], replacing any saved alarm of the same kind. */
  fun save(alarm: SavedAlarm)

  fun delete(kind: AlarmKind)

  fun all(): List<SavedAlarm>
}

/** The WorkManager stationary watchdog (Decision 15): unique periodic work, 60 minutes. */
interface StationaryWatchdogPort {
  fun enqueue()

  fun cancel()
}

/** The significant-location-change request (Decision 14). */
interface SlcPort {
  fun start()

  fun stop()
}

/** Id of a stationary geofence derived from the transition id (mirrors iOS `StationaryRegionId`). */
object StationaryRegionId {
  const val PREFIX = "wisetracker.stationary."

  fun make(transitionId: Long): String = "$PREFIX$transitionId"

  fun transitionId(identifier: String): Long? =
    if (identifier.startsWith(PREFIX)) identifier.removePrefix(PREFIX).toLongOrNull() else null

  fun isOwned(identifier: String): Boolean = identifier.startsWith(PREFIX)
}
