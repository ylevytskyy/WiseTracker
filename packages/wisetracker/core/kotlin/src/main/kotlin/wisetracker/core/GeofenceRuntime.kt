package wisetracker.core

/** What the tracking runtime tells the geofence coordinator (slice 10.1c design section 1). Calls only enqueue; they never block the runtime queue. */
interface GeofenceRuntimeHooks {
  /** A location fix the runtime received. */
  fun onFix(fix: GeofenceFix)

  /** Something that always needs a fresh evaluation: start, mode change, stationary, restore, ready, a store write. */
  fun onForce()

  /** `stop()`: states are reset and every registration removed. */
  fun onStopped()
}

/** The runtime values the coordinator reads, taken from the committed state. */
data class GeofenceSettings(
  val enabled: Boolean,
  val trackingMode: GeofenceTrackingMode,
  val proximityRadius: Double,
  /** `geolocation.geofenceInitialTriggerEntry`: send ENTER for a geofence the device is already inside. */
  val initialTriggerEntry: Boolean = true,
)

/** Connects the runtime hooks and the geofence store's change callback to the [coordinator]. [resetStates] clears every entry state (one statement). */
class GeofenceRuntime(private val coordinator: GeofenceCoordinator, private val resetStates: () -> Unit) : GeofenceRuntimeHooks {
  /** An OS transition; [done] runs once when it has settled (or at once when it is dropped). */
  fun onTransition(t: GeofenceNativeTransition, done: () -> Unit) = coordinator.onTransition(t, done)

  /** The proximity region was left (Android); [trigger] is the exit's own location. Returns at once; [done] runs after the evaluation and re-arm. */
  fun onProximityExit(trigger: TFix? = null, done: () -> Unit = {}) = coordinator.onProximityExit(trigger, done)

  override fun onFix(fix: GeofenceFix) = coordinator.onFix(fix)

  override fun onForce() {
    coordinator.checkTransitions()
    coordinator.request(null, true)
  }

  override fun onStopped() = coordinator.stopAndReset(resetStates)

  fun handle(change: GeofenceChange) {
    when (change) {
      GeofenceChange.CHANGED -> onForce()
      GeofenceChange.REMOVED_ALL -> coordinator.removeAll()
    }
  }
}

/** Emits the transition events as `geofence` and `locationfilter` (slice 10.2b). */
class RuntimeGeofenceTransitionEvents(private val emit: (name: String, payload: Any?) -> Unit) : GeofenceTransitionEvents {
  override fun geofence(payload: Map<String, Any?>) = emit("geofence", payload)

  override fun locationFilter(payload: Map<String, Any?>) = emit("locationfilter", payload)
}

/** Emits the confirmed registration changes as the `geofenceschange` event. */
class RuntimeGeofenceEvents(private val emit: (name: String, payload: Any?) -> Unit) : GeofenceEvents {
  override fun geofencesChange(on: List<StoredGeofence>, off: List<String>) {
    emit("geofenceschange", mapOf("on" to on.map { GeofencePayload.of(it) }, "off" to off))
  }
}
