package wisetracker.core

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Builders for the short, greppable engine log lines that need more than a string literal. Same lines as the Swift
 * `EngineLogLines`. Nothing here takes or prints a latitude or longitude: positions are reduced to distances and
 * accuracies in whole metres.
 */
object EngineLogLines {
  /** Whole metres, e.g. `656m`; `?` for a value that is not finite. */
  fun metres(value: Double): String =
    if (!value.isFinite() || abs(value) >= 1e9) "?" else "${value.roundToLong()}m"

  /** The name a motion input is logged under (`reason=`). */
  fun reason(input: MotionInput): String =
    when (input) {
      MotionInput.Start -> "start"
      MotionInput.StartGeofences -> "startGeofences"
      MotionInput.Stop -> "stop"
      is MotionInput.ChangePace -> "changePace"
      is MotionInput.ConfigChanged -> "configChanged"
      is MotionInput.ActivityUpdate -> "activity"
      is MotionInput.MotionTriggerDelayFired -> "motionTriggerDelay"
      is MotionInput.StopDelayFired -> "stopDelay"
      is MotionInput.StopTimeoutFired -> "stopTimeout"
      is MotionInput.ElapsedLimitFired -> "elapsedLimit"
      is MotionInput.TransitionFixResult -> "transitionFix"
      is MotionInput.StationaryRegionArmed -> "regionArmed"
      is MotionInput.StationaryExit -> "regionExit"
      is MotionInput.ExitVerificationFixResult -> "exitVerifyFix"
      is MotionInput.StreamLocation -> "streamFix"
      MotionInput.SystemDidPauseLocationUpdates -> "systemPause"
      is MotionInput.ForegroundReady -> "foregroundReady"
      is MotionInput.ForegroundDenied -> "foregroundDenied"
      MotionInput.PermissionRevoked -> "permissionRevoked"
    }

  /** `dist=656m acc=10m` of a fix against the anchor, or `anchor=none` when there is no anchor. */
  fun distanceFields(anchor: MotionAnchor?, fix: MotionAnchor): String {
    if (anchor == null) return "anchor=none acc=${metres(fix.accuracy)}"
    val dist = haversineMeters(anchor.latitude, anchor.longitude, fix.latitude, fix.longitude)
    return "dist=${metres(dist)} acc=${metres(fix.accuracy)}"
  }

  private fun verdictOf(before: MotionState, fix: MotionAnchor?, config: MotionConfig): String =
    MotionEvaluators.evaluateStationaryExit(
        before.stationaryAnchor,
        fix,
        MotionEvaluators.effectiveStationaryRadius(config),
      )
      .name
      .lowercase()

  /**
   * The lines for one motion input: the phase change, and for a region exit or an exit verification fix the verdict
   * with distance and accuracy.
   */
  fun motion(before: MotionState, after: MotionState, input: MotionInput, config: MotionConfig): List<String> {
    val lines = mutableListOf<String>()
    val waiting = before.phase == MotionPhase.STATIONARY || before.phase == MotionPhase.TRIGGER_PENDING
    when (input) {
      is MotionInput.StationaryExit ->
        when {
          !input.isCurrentRegion -> lines.add("exit ignored reason=oldRegion")
          !waiting || before.isMoving -> lines.add("exit ignored phase=${before.phase.wireValue}")
          else -> {
            val verdict = verdictOf(before, input.location, config)
            val fix = input.location
            lines.add(
              if (fix != null) "exit verdict=$verdict ${distanceFields(before.stationaryAnchor, fix)}"
              else "exit verdict=$verdict fix=none"
            )
          }
        }
      is MotionInput.ExitVerificationFixResult ->
        if (before.pendingExitVerificationTransitionId == input.transitionId && waiting && !before.isMoving) {
          val verdict = verdictOf(before, input.fix, config)
          val fix = input.fix
          lines.add(
            if (fix != null) "exitVerify verdict=$verdict ${distanceFields(before.stationaryAnchor, fix)}"
            else "exitVerify verdict=$verdict fix=none"
          )
        }
      else -> Unit
    }
    if (before.phase != after.phase) {
      lines.add("${before.phase.wireValue}->${after.phase.wireValue} reason=${reason(input)}")
    }
    return lines
  }
}
