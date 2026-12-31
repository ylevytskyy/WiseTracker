package wisetracker.core

fun sg(id: Long, state: Int = 0, lat: Double = 0.0, lon: Double = 0.0, radius: Double = 100.0, identifier: String = "g$id") =
  StoredGeofence(id, GeofenceDefinition(identifier, lat, lon, radius, true, true, false, 0L, null), state, 0, null)

class FakeGeofenceRegistry : GeofenceRegistry {
  val rows = linkedMapOf<Long, MonitoredGeofence>()
  val calls = mutableListOf<String>()

  override fun load(): List<MonitoredGeofence> = rows.values.toList()

  override fun saveAdding(rows: List<MonitoredGeofence>) {
    calls.add("saveAdding:" + rows.map { it.geofenceId })
    rows.forEach { this.rows[it.geofenceId] = it.copy(state = MonitoredState.ADDING) }
  }

  override fun markRemoving(geofenceIds: List<Long>) {
    calls.add("markRemoving:$geofenceIds")
    geofenceIds.forEach { id -> rows[id]?.let { rows[id] = it.copy(state = MonitoredState.REMOVING) } }
  }

  override fun markActive(geofenceIds: List<Long>) {
    calls.add("markActive:$geofenceIds")
    geofenceIds.forEach { id -> rows[id]?.let { rows[id] = it.copy(state = MonitoredState.ACTIVE) } }
  }

  override fun delete(geofenceIds: List<Long>) {
    calls.add("delete:$geofenceIds")
    geofenceIds.forEach { rows.remove(it) }
  }

  fun seed(id: Long, state: MonitoredState, epoch: String = "e1", identifier: String = "g$id") {
    rows[id] = MonitoredGeofence(id, GeofenceRequestId.of(id), identifier, epoch, state)
  }

  fun state(id: Long): MonitoredState? = rows[id]?.state
}

class FakeNativeGeofences : NativeGeofencePort {
  val addCalls = mutableListOf<List<Long>>()
  val removeCalls = mutableListOf<List<String>>()
  val failAdd = mutableSetOf<Long>()
  val failRemove = mutableSetOf<Long>()
  var throwOnAdd = false
  var throwOnRemove = false
  var addThrows: Throwable? = null
  var removeThrows: Throwable? = null

  override fun add(list: List<StoredGeofence>): Set<Long> {
    addCalls.add(list.map { it.id })
    addThrows?.let { throw it }
    if (throwOnAdd) throw IllegalStateException("add")
    return list.map { it.id }.filter { it !in failAdd }.toSet()
  }

  override fun remove(requestIds: List<String>): Set<String> {
    removeCalls.add(requestIds)
    removeThrows?.let { throw it }
    if (throwOnRemove) throw IllegalStateException("remove")
    return requestIds.filter { r -> GeofenceRequestId.parse(r) !in failRemove }.toSet()
  }
}

class FakeGeofenceEvents : GeofenceEvents {
  val events = mutableListOf<Pair<List<Long>, List<String>>>()

  override fun geofencesChange(on: List<StoredGeofence>, off: List<String>) {
    events.add(on.map { it.id } to off)
  }
}

class FakeGeofenceLog : GeofenceLog {
  val lines = mutableListOf<String>()

  override fun line(text: String) {
    lines.add(text)
  }
}


fun trow(
  id: Long,
  state: Int = 0,
  lat: Double = 0.0,
  lon: Double = 0.0,
  radius: Double = 100.0,
  identifier: String = "home$id",
  entry: Boolean = true,
  exit: Boolean = true,
  dwell: Boolean = false,
  delayMs: Long = 0,
  extras: Map<String, Any?>? = null,
  pendingAt: Long? = null,
  pendingFix: TFix? = null,
  dwellDue: Long? = null,
  hits: Int = 0,
  stateUpdatedAt: Long? = null,
  initial: Boolean = true,
) =
  GeofenceTransitionRow(
    StoredGeofence(id, GeofenceDefinition(identifier, lat, lon, radius, entry, exit, dwell, delayMs, extras), state, hits, stateUpdatedAt),
    pendingAt,
    pendingFix,
    dwellDue,
    initial,
  )

/** An in-memory transition store: applies a commit the way the SQLite stores do (all or nothing). */
class FakeTransitionStore : GeofenceTransitionStore {
  val rows = linkedMapOf<Long, GeofenceTransitionRow>()
  val records = mutableListOf<LocationRecordInput>()
  val commits = mutableListOf<GeofenceTransitionCommit>()
  val path = mutableListOf<TFix>()
  val calls = mutableListOf<String>()
  var gone = false
  var throwOnCommit = false
  var throwOnAppend = false

  override fun transitionRows(ids: List<Long>): List<GeofenceTransitionRow> = ids.mapNotNull { rows[it] }

  override fun activeTransitionRows(): List<GeofenceTransitionRow> = rows.values.filter { it.stored.entryState == 2 || it.dwellDueAtMs != null }

  override fun commitTransition(c: GeofenceTransitionCommit, config: NormalizedConfig, enabled: Boolean, nowMs: Long): GeofenceCommitResult {
    commits.add(c)
    if (throwOnCommit) throw IllegalStateException("boom")
    val old = rows[c.id]
    if (gone || old == null) return GeofenceCommitResult(false, 0)
    val s = old.stored
    rows[c.id] =
      GeofenceTransitionRow(
        s.copy(entryState = c.entryState, hits = s.hits + c.hitsDelta, stateUpdatedAt = c.stateUpdatedAtSec ?: s.stateUpdatedAt),
        c.pendingExitAtMs,
        GeofencePendingJson.read(c.pendingExitJson),
        c.dwellDueAtMs,
        if (c.clearInitialCheck) false else old.initialCheckPending,
      )
    records.addAll(c.records)
    return GeofenceCommitResult(true, c.records.size)
  }

  override fun appendPath(fix: TFix, monotonicMs: Long, nowMs: Long) {
    calls.add("appendPath")
    if (throwOnAppend) throw IllegalStateException("disk")
    path.add(fix)
  }

  override fun pathPoints(): List<TFix> = path.toList()
}

/** Holds the callbacks so a test answers when it wants to. */
class FakeFreshFixPort : FreshFixPort {
  val waiting = mutableListOf<(TFix?) -> Unit>()
  val requests: Int
    get() = total
  private var total = 0

  override fun request(done: (TFix?) -> Unit) {
    total++
    waiting.add(done)
  }

  fun answer(index: Int, fix: TFix?) = waiting[index](fix)
}

class RecordingTransitionEvents : GeofenceTransitionEvents {
  val geofence = mutableListOf<Map<String, Any?>>()
  val filter = mutableListOf<Map<String, Any?>>()

  override fun geofence(payload: Map<String, Any?>) {
    geofence.add(payload)
  }

  override fun locationFilter(payload: Map<String, Any?>) {
    filter.add(payload)
  }
}
