package wisetracker.core

/** What the debug injection needs from the geofence runtime; a fake in tests. */
interface DebugGeofenceTarget {
  /** Hands an OS-style transition to the coordinator; [done] runs on the geofence worker when it settled. */
  fun transition(t: GeofenceNativeTransition, done: () -> Unit)

  /** Feeds a runtime fix to the coordinator. */
  fun fix(fix: GeofenceFix)

  /** Rows saved as pending exit. Called on the geofence worker, inside [transition]'s done. */
  fun pendingCount(): Int
}

/**
 * The debug-build injection of the transition matrix (scripts/geofence-matrix.sh): where the OS cannot produce an input
 * (a poor-accuracy EXIT, an EXIT with no ENTER), the driver injects a transition or a fix placed [distanceM] north of a
 * stored geofence's centre. The coordinates are computed here and never leave native code; the answer is counts only.
 * Platform glue passes `debuggable` (Android: the application's debuggable flag); a release build rejects.
 */
object DebugGeofenceInjection {
  fun run(
    debuggable: Boolean,
    op: String,
    action: String,
    distanceM: Double,
    accuracyM: Double,
    geofence: StoredGeofence?,
    target: DebugGeofenceTarget,
    nowMs: Long,
    monotonicMs: Long,
    done: (Map<String, Any>) -> Unit,
  ) {
    check(debuggable) { "debugGeofence is not available" }
    require(op == "transition" || op == "fix") { "op" }
    require(distanceM.isFinite() && distanceM >= 0.0) { "distance" }
    require(accuracyM.isFinite() && accuracyM > 0.0) { "accuracy" }
    val g = requireNotNull(geofence) { "geofence" }
    val lat = g.definition.latitude + Math.toDegrees(distanceM / GeoMath.EARTH_RADIUS_M)
    val lon = g.definition.longitude
    val answer = { done(mapOf("ok" to true, "pending" to (try { target.pendingCount() } catch (_: Exception) { -1 }))) }
    if (op == "fix") {
      target.fix(GeofenceFix(lat, lon, accuracyM, monotonicMs, nowMs))
      // The worker runs jobs in order: an empty transition settles after the fix was handled.
      target.transition(GeofenceNativeTransition(emptyList(), TAction.ENTER, null, nowMs)) { answer() }
      return
    }
    val a =
      when (action) {
        "ENTER" -> TAction.ENTER
        "EXIT" -> TAction.EXIT
        "DWELL" -> TAction.DWELL
        else -> throw IllegalArgumentException("action")
      }
    target.transition(GeofenceNativeTransition(listOf(GeofenceRequestId.of(g.id)), a, TFix(lat, lon, accuracyM, nowMs), nowMs)) { answer() }
  }
}
