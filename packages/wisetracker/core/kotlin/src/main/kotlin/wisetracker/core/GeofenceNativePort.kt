package wisetracker.core

enum class OsAddResult { OK, TOO_MANY, FAILED }

/**
 * The OS geofence API, one blocking call per method. A call that cannot say what happened (timeout, interrupt) throws, which
 * the reconciler treats as an unknown outcome.
 */
interface GeofenceOsClient {
  /** Adds [geofences] in one request; all or none. */
  fun add(geofences: List<StoredGeofence>): OsAddResult

  /** True when the OS removed [requestIds]. */
  fun remove(requestIds: List<String>): Boolean
}

/**
 * [NativeGeofencePort] over [GeofenceOsClient]: one batch call, and when it fails one call per geofence so one bad geofence cannot
 * block the rest. [onTooMany] runs at most once per [add]; the geofences after the refused one are left for the next evaluation.
 */
class ClientBackedGeofencePort(
  private val client: GeofenceOsClient,
  private val onTooMany: () -> Unit,
  private val log: GeofenceLog,
) : NativeGeofencePort {
  override fun add(list: List<StoredGeofence>): Set<Long> {
    if (list.isEmpty()) return emptySet()
    val batch = client.add(list)
    if (batch == OsAddResult.OK) return list.map { it.id }.toSet()
    if (list.size == 1) {
      if (batch == OsAddResult.TOO_MANY) tooMany(list[0].id)
      return emptySet()
    }
    log.line("geofence batch add failed: count=${list.size} result=$batch")
    val added = linkedSetOf<Long>()
    for (row in list) {
      when (client.add(listOf(row))) {
        OsAddResult.OK -> added.add(row.id)
        OsAddResult.FAILED -> Unit
        OsAddResult.TOO_MANY -> {
          tooMany(row.id)
          return added
        }
      }
    }
    return added
  }

  override fun remove(requestIds: List<String>): Set<String> {
    if (requestIds.isEmpty()) return emptySet()
    if (client.remove(requestIds)) return requestIds.toSet()
    if (requestIds.size == 1) return emptySet()
    log.line("geofence batch remove failed: count=${requestIds.size}")
    return requestIds.filter { client.remove(listOf(it)) }.toSet()
  }

  private fun tooMany(id: Long) {
    log.line("geofence add refused, too many: id=$id")
    onTooMany()
  }
}

/** The Android capacity, lowered in memory after the OS says there are too many; a new process starts at 96 again. */
class LoweredCapacity(private val registry: GeofenceRegistry, private val log: GeofenceLog) {
  @Volatile private var lowered: Int? = null

  fun capacity(): Int = GeofenceSlots.android(lowered)

  /** Call on the geofence worker: reads the registry. */
  fun lowerAfterTooMany() {
    val registered = registry.load().count { it.state != MonitoredState.ADDING }
    val now = GeofenceSlots.lowerAfterTooMany(registered)
    lowered = now
    log.line("geofence capacity lowered: $now")
  }
}
