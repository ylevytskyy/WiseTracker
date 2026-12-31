package wisetracker.core

enum class MonitoredState { ADDING, ACTIVE, REMOVING }

data class MonitoredGeofence(val geofenceId: Long, val requestId: String, val identifier: String, val epoch: String, val state: MonitoredState)

/** Port methods are blocking and called on the geofence serial executor. */
interface GeofenceStore {
  fun count(): Int

  fun all(): List<StoredGeofence>

  /** 0 when empty. */
  fun maxRadius(): Double

  /** Rows inside any box, plus every row with entry_state != 0. */
  fun candidates(boxes: List<LatLonRange>): List<StoredGeofence>
}

interface GeofenceRegistry {
  fun load(): List<MonitoredGeofence>

  fun saveAdding(rows: List<MonitoredGeofence>)

  fun markRemoving(geofenceIds: List<Long>)

  fun markActive(geofenceIds: List<Long>)

  fun delete(geofenceIds: List<Long>)
}

/** Request ids of the rows that are ADDING or ACTIVE. */
fun GeofenceRegistry.liveRequestIds(): Set<String> = load().filter { it.state != MonitoredState.REMOVING }.map { it.requestId }.toSet()

interface NativeGeofencePort {
  /** Returns the ids that were added. */
  fun add(list: List<StoredGeofence>): Set<Long>

  /** Returns the request ids confirmed removed. */
  fun remove(requestIds: List<String>): Set<String>
}

interface GeofenceEvents {
  fun geofencesChange(on: List<StoredGeofence>, off: List<String>)
}

/** Lines carry ids, request ids and counts only. */
fun interface GeofenceLog {
  fun line(text: String)
}

enum class GeofenceTrackingMode { LOCATION, GEOFENCES }

interface GeofenceStateProvider {
  val enabled: Boolean
  val trackingMode: GeofenceTrackingMode
  val proximityRadius: Double

  fun capacity(): Int

  fun epoch(): String

  fun maxRegisterableRadius(): Double?
}
