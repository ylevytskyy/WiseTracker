package wisetracker.core

/** A fix for the transition core. [timeMs] is wall time. Usable: finite coordinates in range and a finite accuracy above zero. */
data class TFix(val lat: Double, val lon: Double, val accuracy: Double, val timeMs: Long) {
  val isUsable: Boolean
    get() = lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0 && accuracy.isFinite() && accuracy > 0.0
}

/** A geofence with its saved transition state. [entryState]: 0 OUTSIDE, 1 INSIDE, 2 PENDING_EXIT. */
data class TGeofence(
  val lat: Double,
  val lon: Double,
  val radius: Double,
  val notifyOnEntry: Boolean,
  val notifyOnExit: Boolean,
  val notifyOnDwell: Boolean,
  val loiteringDelayMs: Long,
  val entryState: Int,
  val pendingExitAtMs: Long?,
  val pendingExitFix: TFix?,
  val dwellDueAtMs: Long?,
) {
  /** [fix] is certainly inside: `d + accuracy < radius`. */
  fun clearlyInside(fix: TFix): Boolean = GeoMath.haversineMeters(lat, lon, fix.lat, fix.lon) + fix.accuracy < radius

  /** [fix] is certainly outside: `d - accuracy > radius`. */
  fun clearlyOutside(fix: TFix): Boolean = GeoMath.haversineMeters(lat, lon, fix.lat, fix.lon) - fix.accuracy > radius
}

/** ENTER_SILENT is the initial check with `geofenceInitialTriggerEntry = false`. */
enum class TAction { ENTER, EXIT, DWELL, ENTER_SILENT }

/** NATIVE: the OS sends DWELL (Android). TIMER: the core keeps `dwell_due_at` (iOS). */
enum class DwellMode { NATIVE, TIMER }

enum class EmitAction { ENTER, EXIT, DWELL }

data class Emit(val action: EmitAction, val fix: TFix)

enum class PendingChange { KEEP, CLEAR, SET }

enum class DwellChange { KEEP, CANCEL, START }

/** [state] is the new entry state; [emits] only holds actions the geofence asked for, in send order. */
data class TDecision(
  val state: Int,
  val emits: List<Emit> = emptyList(),
  val reject: String? = null,
  val pending: PendingChange = PendingChange.KEEP,
  val freshFix: Boolean = false,
  val dwell: DwellChange = DwellChange.KEEP,
  val dwellDueAtMs: Long? = null,
)

object GeofenceTransitionMachine {
  const val REJECT_DUPLICATE_ENTER = "geofence-duplicate-enter"
  const val REJECT_SPURIOUS_EXIT = "geofence-spurious-exit"
  const val REJECT_NO_PATH_EVIDENCE = "geofence-no-path-evidence"

  /** [visit] is `PathEvidence.findVisit(...)`, passed by the caller only for EXIT while OUTSIDE. */
  fun decide(g: TGeofence, action: TAction, fix: TFix, nowMs: Long, dwellMode: DwellMode, visit: TFix?): TDecision {
    val d = raw(g, action, fix, nowMs, dwellMode, visit)
    return if (dwellMode == DwellMode.NATIVE) d.copy(dwell = DwellChange.KEEP, dwellDueAtMs = null) else d
  }

  private fun raw(g: TGeofence, action: TAction, fix: TFix, nowMs: Long, dwellMode: DwellMode, visit: TFix?): TDecision {
    val same = TDecision(g.entryState)
    return when (action) {
      TAction.ENTER ->
        when (g.entryState) {
          0 -> enterDwell(g, fix, nowMs, dwellMode, TDecision(1, if (g.notifyOnEntry) listOf(Emit(EmitAction.ENTER, fix)) else emptyList()))
          1 -> same.copy(reject = REJECT_DUPLICATE_ENTER)
          else -> TDecision(1, pending = PendingChange.CLEAR)
        }
      TAction.ENTER_SILENT -> if (g.entryState == 0) TDecision(1) else same
      TAction.EXIT ->
        when {
          g.entryState == 0 ->
            if (visit == null) same.copy(reject = REJECT_NO_PATH_EVIDENCE)
            else
              TDecision(
                0,
                listOfNotNull(
                  if (g.notifyOnEntry) Emit(EmitAction.ENTER, visit) else null,
                  if (g.notifyOnExit) Emit(EmitAction.EXIT, fix) else null,
                ),
                dwell = DwellChange.CANCEL,
              )
          g.clearlyOutside(fix) ->
            TDecision(
              0,
              if (g.notifyOnExit) listOf(Emit(EmitAction.EXIT, fix)) else emptyList(),
              pending = PendingChange.CLEAR,
              dwell = DwellChange.CANCEL,
            )
          g.clearlyInside(fix) -> TDecision(1, reject = REJECT_SPURIOUS_EXIT, pending = PendingChange.CLEAR)
          g.entryState == 1 -> TDecision(2, pending = PendingChange.SET, freshFix = true)
          else -> same
        }
      TAction.DWELL -> {
        val emits = if (g.notifyOnDwell) listOf(Emit(EmitAction.DWELL, fix)) else emptyList()
        when (g.entryState) {
          1 -> TDecision(1, emits)
          0 -> if (g.clearlyInside(fix)) TDecision(1, emits) else same
          else -> if (g.clearlyInside(fix)) TDecision(1, emits, pending = PendingChange.CLEAR) else same
        }
      }
    }
  }

  /** After a committed ENTER in TIMER mode: delay 0 emits DWELL now, a longer delay starts the timer. */
  private fun enterDwell(g: TGeofence, fix: TFix, nowMs: Long, dwellMode: DwellMode, d: TDecision): TDecision {
    if (dwellMode != DwellMode.TIMER || !g.notifyOnDwell) return d
    return if (g.loiteringDelayMs <= 0) d.copy(emits = d.emits + Emit(EmitAction.DWELL, fix))
    else d.copy(dwell = DwellChange.START, dwellDueAtMs = nowMs + g.loiteringDelayMs)
  }
}

object PendingExitRules {
  const val TIMEOUT_MS = 300_000L

  /** For a geofence in state 2. [fix] null is the launch / tick check. Any other state: no change. */
  fun check(g: TGeofence, fix: TFix?, nowMs: Long): TDecision {
    if (g.entryState != 2) return TDecision(g.entryState)
    if (fix != null && fix.isUsable) {
      if (g.clearlyOutside(fix)) return exit(g, fix)
      if (g.clearlyInside(fix))
        return TDecision(1, reject = GeofenceTransitionMachine.REJECT_SPURIOUS_EXIT, pending = PendingChange.CLEAR)
    }
    val at = g.pendingExitAtMs
    if (at != null && nowMs - at >= TIMEOUT_MS) return exit(g, g.pendingExitFix)
    return TDecision(2)
  }

  private fun exit(g: TGeofence, fix: TFix?): TDecision =
    TDecision(
      0,
      if (g.notifyOnExit && fix != null) listOf(Emit(EmitAction.EXIT, fix)) else emptyList(),
      pending = PendingChange.CLEAR,
      dwell = DwellChange.CANCEL,
    )
}

object DwellRules {
  /** A pending exit pauses the dwell; once it resolves to INSIDE a passed deadline is due at the next check. */
  fun isDue(g: TGeofence, nowMs: Long): Boolean = g.dwellDueAtMs != null && nowMs >= g.dwellDueAtMs && g.entryState == 1

  /** DWELL for a due dwell; the dwell is cancelled (one DWELL per entry). */
  /** One DWELL per entry, and only when the due-time fix is clearly inside (slice 10.2 decision 9); otherwise nothing, timer cancelled. */
  fun decideDue(g: TGeofence, fix: TFix, nowMs: Long): TDecision =
    if (!g.clearlyInside(fix)) TDecision(g.entryState, dwell = DwellChange.CANCEL)
    else GeofenceTransitionMachine.decide(g, TAction.DWELL, fix, nowMs, DwellMode.TIMER, null).copy(dwell = DwellChange.CANCEL)

  /** The iOS host keeps location updates on while true. */
  fun keepUpdates(geofences: List<TGeofence>): Boolean = geofences.any { (it.entryState == 1 || it.entryState == 2) && it.dwellDueAtMs != null }
}
