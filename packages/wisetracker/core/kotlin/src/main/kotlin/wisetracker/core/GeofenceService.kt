package wisetracker.core

/** [code] is `INVALID_ARGUMENT` or `NOT_FOUND`. */
class GeofenceError(val code: String, message: String) : Exception(message)

/** What a store write changed, for the hook that re-evaluates registrations (wired in slice 10.1c). */
enum class GeofenceChange { CHANGED, REMOVED_ALL }

/** Write port over the geofence table. Methods are blocking; every multi-row write is one transaction. */
interface GeofenceWriteStore : GeofenceStore {
  fun replace(defs: List<GeofenceDefinition>)

  fun remove(identifiers: List<String>): Int

  fun removeAll(): Int

  fun get(identifier: String): StoredGeofence?

  fun exists(identifier: String): Boolean

  /** One transaction: every entry state and transition column back to its default and the path journal emptied (slice 10.2b). */
  fun resetStates()
}

object GeofencePayload {
  /** The bridge shape: the input fields plus `entryState` (pending exit 2 reads as inside 1), `hits` and `stateUpdatedAt` (epoch seconds or null). */
  fun of(row: StoredGeofence): Map<String, Any?> {
    val d = row.definition
    val out = linkedMapOf<String, Any?>()
    out["identifier"] = d.identifier
    out["latitude"] = d.latitude
    out["longitude"] = d.longitude
    out["radius"] = d.radius
    out["notifyOnEntry"] = d.notifyOnEntry
    out["notifyOnExit"] = d.notifyOnExit
    out["notifyOnDwell"] = d.notifyOnDwell
    out["loiteringDelay"] = d.loiteringDelayMs
    if (d.extras != null) out["extras"] = d.extras
    out["entryState"] = if (row.entryState == 0) 0 else 1
    out["hits"] = row.hits
    out["stateUpdatedAt"] = row.stateUpdatedAt
    return out
  }
}

/**
 * Validates and stores geofences (slice 10.1b design section 2). Methods block and run on the caller's thread; [changed] runs
 * after the write committed, and a throwing callback never undoes it.
 */
class GeofenceService(
  private val store: GeofenceWriteStore,
  private val log: GeofenceLog? = null,
  private val changed: (GeofenceChange) -> Unit,
) {
  fun add(input: Map<String, Any?>) {
    store.replace(listOf(definition(input, "")))
    notify(GeofenceChange.CHANGED)
  }

  fun addAll(inputs: List<Map<String, Any?>>) {
    if (inputs.isEmpty()) return
    val defs = inputs.mapIndexed { i, input -> definition(input, "geofences[$i].") }
    store.replace(defs)
    notify(GeofenceChange.CHANGED)
  }

  fun remove(identifier: String) {
    if (store.remove(listOf(identifier)) == 0) throw GeofenceError("NOT_FOUND", "geofence not found")
    notify(GeofenceChange.CHANGED)
  }

  /** Null removes every geofence; an empty list removes none; otherwise the listed ones that exist, then NOT_FOUND if any was missing. */
  fun removeMany(identifiers: List<String>?) {
    if (identifiers == null) {
      store.removeAll()
      notify(GeofenceChange.REMOVED_ALL)
      return
    }
    if (identifiers.isEmpty()) return
    val distinct = identifiers.distinct()
    val n = store.remove(distinct)
    if (n > 0) notify(GeofenceChange.CHANGED)
    if (n < distinct.size) throw GeofenceError("NOT_FOUND", "deleted $n of ${distinct.size} geofences")
  }

  fun get(identifier: String): StoredGeofence = store.get(identifier) ?: throw GeofenceError("NOT_FOUND", "geofence not found")

  fun list(): List<StoredGeofence> = store.all()

  fun exists(identifier: String): Boolean = store.exists(identifier)

  /** Called by stop() in slice 10.1c. */
  fun resetStates() = store.resetStates()

  private fun definition(input: Map<String, Any?>, prefix: String): GeofenceDefinition =
    when (val r = GeofenceValidator.validate(input)) {
      is GeofenceDefinition -> r
      is GeofenceInvalid -> throw GeofenceError("INVALID_ARGUMENT", "$prefix${r.field}: ${r.reason}")
    }

  private fun notify(change: GeofenceChange) {
    try {
      changed(change)
    } catch (e: Exception) {
      if (e is InterruptedException) Thread.currentThread().interrupt()
      log?.line("geofence change hook failed")
    }
  }
}
