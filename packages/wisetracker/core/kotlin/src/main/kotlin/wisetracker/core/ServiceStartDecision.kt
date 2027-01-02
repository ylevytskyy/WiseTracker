package wisetracker.core

/** What the foreground service does at the end of one `onStartCommand`. */
data class ServiceStartPlan(
  /** Entry reason to restore the runtime with, or null when the start carries its own command. */
  val restoreReason: EntryReason?,
  /** True: return START_STICKY. False: START_NOT_STICKY. Redelivering the intent is never wanted. */
  val sticky: Boolean,
  /** True when nothing needs the service any more: leave the foreground and stop. */
  val stopSelf: Boolean,
)

/** Pure decision for `TrackingService.onStartCommand`, kept here so it is tested on the JVM. */
object ServiceStartDecision {
  /**
   * A null intent means the system restarted a sticky service: restore the runtime as
   * [EntryReason.SERVICE_RESTART]. Only the runtime asks for a sticky service; a journey alone
   * stays not sticky (the next process offers only End).
   */
  /**
   * Whether tracking itself needs the foreground service: while moving (starting, tracking or
   * winding down), and while stationary only when the notification is sticky.
   */
  fun runtimeWantsService(state: MotionState, notificationSticky: Boolean, geofenceHighAccuracy: Boolean = false): Boolean {
    if (!state.enabled) return false
    // Geofences-only mode needs the service only for the Android high-accuracy updates.
    if (state.trackingMode == TrackingMode.GEOFENCES) return geofenceHighAccuracy && state.phase == MotionPhase.GEOFENCES_ONLY
    if (state.trackingMode != TrackingMode.LOCATION) return false
    return when (state.phase) {
      MotionPhase.STARTING,
      MotionPhase.TRACKING,
      MotionPhase.STOP_DELAY,
      MotionPhase.STOP_PENDING -> true
      MotionPhase.SETTLING,
      MotionPhase.STATIONARY,
      MotionPhase.TRIGGER_PENDING -> notificationSticky
      MotionPhase.DISABLED,
      MotionPhase.GEOFENCES_ONLY -> false
    }
  }

  /**
   * Whether a saved launch request still needs the service. While starting, the request must belong to that very
   * transition. Later the service is normally up already; a process that restarted (an app update, a kill) restores its
   * state without it, and then the request brings it back: mid-trip, and while still under a sticky notification.
   */
  fun launchStillNeeded(
    state: MotionState,
    transitionId: Long,
    notificationSticky: Boolean,
    geofenceHighAccuracy: Boolean,
    serviceRunning: Boolean,
  ): Boolean {
    if (!state.enabled) return false
    val wanted = runtimeWantsService(state, notificationSticky, geofenceHighAccuracy)
    // Geofences-only high accuracy asks for the service too (slice 10.2d); the saved request outlives a transition.
    if (state.phase == MotionPhase.GEOFENCES_ONLY) return wanted
    if (state.transitionId != transitionId) return false
    return state.phase == MotionPhase.STARTING || (wanted && !serviceRunning)
  }

  fun decide(
    intentIsNull: Boolean,
    journeyWantsService: Boolean,
    runtimeWantsService: Boolean,
    runtimeRestored: Boolean = true,
  ): ServiceStartPlan =
    ServiceStartPlan(
      // A process that has not restored the runtime yet (a fresh one started by End or the limit
      // alarm) restores it too, so the stop decision rests on the saved state.
      restoreReason = if (intentIsNull || !runtimeRestored) EntryReason.SERVICE_RESTART else null,
      sticky = runtimeWantsService,
      stopSelf = !journeyWantsService && !runtimeWantsService,
    )
}
