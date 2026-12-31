package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The lines the engine writes at motion decisions: short, greppable, and free of any latitude or longitude. */
class EngineLogLinesTest {
  private val anchor = MotionAnchor(50.4501, 30.5234, 10.0)
  private val cfg = MotionConfig.defaults(ConfigPlatform.ANDROID)
  private val stationary =
    MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7, stationaryAnchor = anchor)

  private fun fix(lat: Double, acc: Double) = MotionAnchor(lat, 30.5234, acc)

  @Test
  fun metresAreWholeAndNonFiniteValuesAreAQuestionMark() {
    assertEquals("656m", EngineLogLines.metres(656.4))
    assertEquals("657m", EngineLogLines.metres(656.5))
    assertEquals("0m", EngineLogLines.metres(0.0))
    assertEquals("?", EngineLogLines.metres(Double.NaN))
    assertEquals("?", EngineLogLines.metres(Double.POSITIVE_INFINITY))
  }

  @Test
  fun everyMotionInputHasItsOwnReasonName() {
    val activity = MotionActivity(MotionActivityType.STILL)
    val expected =
      listOf(
        MotionInput.Start to "start",
        MotionInput.StartGeofences to "startGeofences",
        MotionInput.Stop to "stop",
        MotionInput.ChangePace(true) to "changePace",
        MotionInput.ConfigChanged(false) to "configChanged",
        MotionInput.ActivityUpdate(activity) to "activity",
        MotionInput.MotionTriggerDelayFired(1) to "motionTriggerDelay",
        MotionInput.StopDelayFired(1) to "stopDelay",
        MotionInput.StopTimeoutFired(1) to "stopTimeout",
        MotionInput.ElapsedLimitFired(1) to "elapsedLimit",
        MotionInput.TransitionFixResult(1, null) to "transitionFix",
        MotionInput.StationaryRegionArmed(1, true, null) to "regionArmed",
        MotionInput.StationaryExit(null, true) to "regionExit",
        MotionInput.ExitVerificationFixResult(1, null) to "exitVerifyFix",
        MotionInput.StreamLocation(anchor) to "streamFix",
        MotionInput.SystemDidPauseLocationUpdates to "systemPause",
        MotionInput.ForegroundReady(1) to "foregroundReady",
        MotionInput.ForegroundDenied(1) to "foregroundDenied",
        MotionInput.PermissionRevoked to "permissionRevoked",
      )
    for ((input, name) in expected) assertEquals(name, EngineLogLines.reason(input))
  }

  @Test
  fun aPhaseChangeIsOneLineWithTheReason() {
    val after = stationary.copy(phase = MotionPhase.TRACKING)
    assertEquals(
      listOf("stationary->tracking reason=streamFix"),
      EngineLogLines.motion(stationary, after, MotionInput.StreamLocation(fix(50.4560, 10.0)), cfg),
    )
  }

  @Test
  fun noPhaseChangeAndNoExitMeansNoLine() {
    assertEquals(emptyList(), EngineLogLines.motion(stationary, stationary, MotionInput.StreamLocation(anchor), cfg))
  }

  @Test
  fun aRegionExitWithAFixLogsTheVerdictWithDistanceAndAccuracyButNoCoordinates() {
    val lines = EngineLogLines.motion(stationary, stationary, MotionInput.StationaryExit(fix(50.4560, 10.0), true), cfg)
    assertEquals(listOf("exit verdict=outside dist=656m acc=10m"), lines)
    for (line in lines) {
      assertFalse(line.contains("50.45"))
      assertFalse(line.contains("30.52"))
    }
  }

  @Test
  fun aRegionExitWithoutAFixLogsAnUnclearVerdict() {
    assertEquals(
      listOf("exit verdict=unclear fix=none"),
      EngineLogLines.motion(stationary, stationary, MotionInput.StationaryExit(null, true), cfg),
    )
  }

  @Test
  fun anExitOfAnOldRegionOrInTheWrongPhaseIsLoggedAsIgnored() {
    assertEquals(
      listOf("exit ignored reason=oldRegion"),
      EngineLogLines.motion(stationary, stationary, MotionInput.StationaryExit(null, false), cfg),
    )
    val tracking = stationary.copy(phase = MotionPhase.TRACKING, isMoving = true)
    assertEquals(
      listOf("exit ignored phase=tracking"),
      EngineLogLines.motion(tracking, tracking, MotionInput.StationaryExit(null, true), cfg),
    )
  }

  @Test
  fun anExitVerificationFixLogsItsVerdictAndThenTheDeparture() {
    val before = stationary.copy(pendingExitVerificationTransitionId = 7)
    val after = before.copy(phase = MotionPhase.TRACKING, isMoving = true)
    assertEquals(
      listOf("exitVerify verdict=outside dist=656m acc=10m", "stationary->tracking reason=exitVerifyFix"),
      EngineLogLines.motion(before, after, MotionInput.ExitVerificationFixResult(7, fix(50.4560, 10.0)), cfg),
    )
  }

  @Test
  fun anUnclearVerificationFixLogsTheVerdictOnly() {
    val before = stationary.copy(pendingExitVerificationTransitionId = 7)
    assertEquals(
      listOf("exitVerify verdict=unclear dist=56m acc=140m"),
      EngineLogLines.motion(before, before, MotionInput.ExitVerificationFixResult(7, fix(50.4506, 140.0)), cfg),
    )
    assertEquals(
      listOf("exitVerify verdict=unclear fix=none"),
      EngineLogLines.motion(before, before, MotionInput.ExitVerificationFixResult(7, null), cfg),
    )
  }

  @Test
  fun aVerificationFixForAnOtherTransitionLogsNothing() {
    val before = stationary.copy(pendingExitVerificationTransitionId = 7)
    assertEquals(
      emptyList(),
      EngineLogLines.motion(before, before, MotionInput.ExitVerificationFixResult(6, fix(50.4560, 10.0)), cfg),
    )
  }
}
