package wisetracker.core

/** Maps the Play services transition type to a core action (slice 10.2c design section 2). */
object GeofenceTransitionType {
  /** 1 ENTER, 2 EXIT, 4 DWELL; anything else is null. */
  fun action(type: Int): TAction? =
    when (type) {
      1 -> TAction.ENTER
      2 -> TAction.EXIT
      4 -> TAction.DWELL
      else -> null
    }

  /**
   * The transition for an OS callback: null for an unknown [type] or when no request id is one of ours. [fix] with no usable accuracy
   * counts as no fix (the service then asks for a fresh one).
   */
  fun transition(type: Int, requestIds: List<String>, fix: LocationFix?, receivedAtMs: Long): GeofenceNativeTransition? {
    val action = action(type) ?: return null
    val ids = requestIds.filter { GeofenceRequestId.parse(it) != null }
    if (ids.isEmpty()) return null
    val tfix = fix?.let { TFix(it.latitude, it.longitude, it.accuracy, it.timestampMs) }?.takeIf { it.isUsable }
    return GeofenceNativeTransition(ids, action, tfix, receivedAtMs)
  }
}

/** One geofence to register: [transitionTypes] is the Play bit set; [loiteringDelayMs] is set only with DWELL. */
data class GeofenceSpec(val row: StoredGeofence, val transitionTypes: Int, val loiteringDelayMs: Int?)

/** One Play request: its initial trigger flags and the geofences in it. */
data class GeofenceGroup(val initialTrigger: Int, val geofences: List<GeofenceSpec>)

/** Splits rows into at most two Play requests by initial trigger (slice 10.2c design section 3). Pure. */
object GeofenceRegistrationPlan {
  const val TRANSITION_ENTER = 1
  const val TRANSITION_EXIT = 2
  const val TRANSITION_DWELL = 4
  const val INITIAL_TRIGGER_ENTER = 1
  const val INITIAL_TRIGGER_DWELL = 4

  fun spec(row: StoredGeofence): GeofenceSpec {
    val d = row.definition
    var types = TRANSITION_ENTER or TRANSITION_EXIT
    var loitering: Int? = null
    if (d.notifyOnDwell) {
      types = types or TRANSITION_DWELL
      loitering = maxOf(1L, d.loiteringDelayMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    return GeofenceSpec(row, types, loitering)
  }

  /** The group with the initial trigger comes first. A row is in the other group only when the option is off and it is pending. */
  fun split(rows: List<StoredGeofence>, pendingInitial: Set<Long>, initialTriggerEntry: Boolean): List<GeofenceGroup> {
    val (without, with) = rows.partition { !initialTriggerEntry && it.id in pendingInitial }
    return listOf(
        GeofenceGroup(INITIAL_TRIGGER_ENTER or INITIAL_TRIGGER_DWELL, with.map(::spec)),
        GeofenceGroup(0, without.map(::spec)),
      )
      .filter { it.geofences.isNotEmpty() }
  }
}
