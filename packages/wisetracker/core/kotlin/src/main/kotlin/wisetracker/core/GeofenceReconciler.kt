package wisetracker.core

/**
 * [failed]: an add or a removal failed. [registeredIds]: the ids this call newly registered (confirmed by the OS), in desired order; it
 * matches the geofenceschange on-list. [addedIds]: every id the OS confirmed in this call, in desired order, including a retried ADDING
 * row and a row re-added under a new epoch (the initial check runs for these).
 */
data class ReconcileResult(val failed: Boolean, val registeredIds: List<Long>, val addedIds: List<Long> = registeredIds)

/** Brings the OS registrations to the desired set (slice 10.1a design section 7). Call on the geofence serial executor. */
class GeofenceReconciler(
  private val registry: GeofenceRegistry,
  private val native: NativeGeofencePort,
  private val events: GeofenceEvents,
  private val log: GeofenceLog,
) {
  private fun registered(rows: List<MonitoredGeofence>) = rows.filter { it.state != MonitoredState.ADDING }.map { it.geofenceId }.toSet()

  /** Returns true when an add or a removal failed. */
  fun reconcile(desired: List<StoredGeofence>, epoch: String, capacity: Int, emitEvents: Boolean): Boolean =
    reconcileWithResult(desired, epoch, capacity, emitEvents).failed

  fun reconcileWithResult(desired: List<StoredGeofence>, epoch: String, capacity: Int, emitEvents: Boolean): ReconcileResult {
    var failed = false
    var addedNow = emptySet<Long>()
    val before = registry.load()
    val beforeReg = registered(before)
    val desiredIds = desired.map { it.id }.toSet()

    val remove = before.filter { it.geofenceId !in desiredIds || it.epoch != epoch || it.state == MonitoredState.REMOVING }
    if (remove.isNotEmpty() && !removeRows(remove)) failed = true

    val remaining = registry.load()
    val free = maxOf(0, capacity - remaining.size)
    val existing = remaining.associateBy { it.geofenceId }
    val retry = desired.filter { existing[it.id]?.state == MonitoredState.ADDING }
    val fresh = desired.filter { it.id !in existing }.take(free)
    if (fresh.isNotEmpty()) {
      registry.saveAdding(fresh.map { MonitoredGeofence(it.id, GeofenceRequestId.of(it.id), it.definition.identifier, epoch, MonitoredState.ADDING) })
    }
    val toAdd = retry + fresh
    if (toAdd.isNotEmpty()) {
      val added =
        try {
          native.add(toAdd)
        } catch (e: Exception) {
          if (e is InterruptedException) Thread.currentThread().interrupt()
          null
        }
      if (added == null) {
        // Unknown outcome (timeout, interrupt): the rows stay ADDING, hold their slots and are retried first next time.
        failed = true
        log.line("geofence add outcome unknown: ids=${toAdd.map { it.id }}")
      } else {
        val ok = toAdd.map { it.id }.filter { it in added }
        val bad = toAdd.map { it.id }.filter { it !in added }
        if (ok.isNotEmpty()) registry.markActive(ok)
        addedNow = ok.toSet()
        if (bad.isNotEmpty()) {
          registry.delete(bad)
          failed = true
          log.line("geofence add failed: ids=$bad")
        }
      }
    }

    val afterReg = registered(registry.load())
    val on = desired.filter { it.id in afterReg && it.id !in beforeReg }
    val off = before.filter { it.geofenceId in beforeReg && it.geofenceId !in afterReg }.map { it.identifier }
    log.line("geofence reconcile: desired=${desired.size} registered=${afterReg.size} on=${on.size} off=${off.size} failed=$failed")
    if (emitEvents && (on.isNotEmpty() || off.isNotEmpty())) events.geofencesChange(on, off)
    return ReconcileResult(failed, on.map { it.id }, desired.map { it.id }.filter { it in addedNow })
  }

  /** Removes every registration. With [emitEmpty] exactly one empty change event follows, whatever failed. Returns true when a removal failed. */
  fun clearAll(emitEmpty: Boolean): Boolean {
    val rows = registry.load()
    val ok = rows.isEmpty() || removeRows(rows)
    log.line("geofence clearAll: rows=${rows.size} failed=${!ok}")
    if (emitEmpty) events.geofencesChange(emptyList(), emptyList())
    return !ok
  }

  /** Returns true when every removal was confirmed. */
  private fun removeRows(rows: List<MonitoredGeofence>): Boolean {
    registry.markRemoving(rows.map { it.geofenceId })
    val confirmed =
      try {
        native.remove(rows.map { it.requestId })
      } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        emptySet()
      }
    val done = rows.filter { it.requestId in confirmed }
    if (done.isNotEmpty()) registry.delete(done.map { it.geofenceId })
    if (done.size < rows.size) log.line("geofence removal unconfirmed: ids=${rows.filter { it.requestId !in confirmed }.map { it.geofenceId }}")
    return done.size == rows.size
  }
}
