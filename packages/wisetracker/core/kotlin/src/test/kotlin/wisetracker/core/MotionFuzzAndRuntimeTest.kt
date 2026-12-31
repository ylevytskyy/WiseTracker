package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class SplitMix64(private var state: Long) {
  fun next(): Long {
    state += -7046029254386353131L // 0x9E3779B97F4A7C15
    var z = state
    z = (z xor (z ushr 30)) * -4658895280553007687L
    z = (z xor (z ushr 27)) * -7723592293110705685L
    return z xor (z ushr 31)
  }

  fun nextInt(upperBound: Int): Int = ((next() ushr 1) % upperBound.toLong()).toInt()

  fun nextBool(): Boolean = (next() and 1L) == 1L
}

class MotionFuzzAndRuntimeTest {
  @Test
  fun androidSlcStopTimeoutFloorAndZeroOptOut() {
    var cfg = MotionConfig.defaults(ConfigPlatform.ANDROID).copy(useSignificantChangesOnly = true, stopTimeoutMinutes = 5.0)
    assertEquals(20L * 60_000L, MotionEvaluators.effectiveStopTimeoutMs(cfg))

    cfg = cfg.copy(stopTimeoutMinutes = 25.0)
    assertEquals(25L * 60_000L, MotionEvaluators.effectiveStopTimeoutMs(cfg))

    cfg = cfg.copy(stopTimeoutMinutes = 0.0)
    assertEquals(0L, MotionEvaluators.effectiveStopTimeoutMs(cfg))

    cfg = cfg.copy(useSignificantChangesOnly = false, stopTimeoutMinutes = 5.0)
    assertEquals(5L * 60_000L, MotionEvaluators.effectiveStopTimeoutMs(cfg))
  }

  @Test
  fun randomizedTimerAndRaceFuzzInvariants() {
    val rng = SplitMix64(0x5EED1234ABCD5678L)
    val activities =
      listOf(
        MotionActivityType.STILL,
        MotionActivityType.WALKING,
        MotionActivityType.RUNNING,
        MotionActivityType.IN_VEHICLE,
        MotionActivityType.ON_BICYCLE,
        MotionActivityType.UNKNOWN,
      )
    val auths = listOf(LocationAuthLevel.ALWAYS, LocationAuthLevel.WHEN_IN_USE, LocationAuthLevel.DENIED)

    for (trial in 0 until 80) {
      val platform = if (trial % 2 == 0) ConfigPlatform.IOS else ConfigPlatform.ANDROID
      var config =
        MotionConfig.defaults(platform)
          .copy(
            isMoving = rng.nextBool(),
            stopTimeoutMinutes = listOf(0.0, 1.0, 5.0)[rng.nextInt(3)],
            stopDetectionDelayMinutes = listOf(0.0, 1.0)[rng.nextInt(2)],
            motionTriggerDelayMs = listOf(0L, 5_000L)[rng.nextInt(2)],
            stopOnStationary = rng.nextBool(),
            disableStopDetection = rng.nextBool(),
            stopAfterElapsedMinutes = listOf(0.0, 10.0)[rng.nextInt(2)],
            preventSuspend = rng.nextBool(),
          )
      var env =
        MotionEnvironment(
          authorization = auths[rng.nextInt(3)],
          isForeground = rng.nextBool(),
          motionPermissionGranted = rng.nextBool(),
          nowElapsedMs = 1_000L,
          bootId = "boot-1",
        )
      var state = MotionState()

      for (step in 0 until 60) {
        env = env.copy(nowElapsedMs = env.nowElapsedMs + rng.nextInt(120_000).toLong())
        if (rng.nextInt(15) == 0) {
          env =
            env.copy(
              authorization = auths[rng.nextInt(3)],
              isForeground = rng.nextBool(),
              motionPermissionGranted = rng.nextBool(),
            )
        }

        val prevTid = state.transitionId
        val input: MotionInput =
          when (rng.nextInt(19)) {
            0 -> MotionInput.Start
            1 -> MotionInput.StartGeofences
            2 -> MotionInput.Stop
            3 -> MotionInput.ChangePace(rng.nextBool())
            4 ->
              MotionInput.ActivityUpdate(
                MotionActivity(activities[rng.nextInt(activities.size)], 100, env.nowElapsedMs)
              )
            5 -> MotionInput.MotionTriggerDelayFired(if (rng.nextBool()) (state.motionDelayToken ?: 9999L) else 9999L)
            6 -> MotionInput.StopDelayFired(if (rng.nextBool()) (state.stopTimerToken ?: 9999L) else 9999L)
            7 -> MotionInput.StopTimeoutFired(if (rng.nextBool()) (state.stopTimerToken ?: 9999L) else 9999L)
            8 -> MotionInput.ElapsedLimitFired(if (rng.nextBool()) (state.elapsedLimitToken ?: 9999L) else 9999L)
            9 -> {
              val tid = if (rng.nextBool()) state.transitionId else maxOf(0L, state.transitionId - 1L)
              val fix =
                if (rng.nextBool())
                  MotionAnchor(
                    latitude = 37.33 + rng.nextInt(100) * 0.0001,
                    longitude = -122.03,
                    accuracy = (5 + rng.nextInt(40)).toDouble(),
                    timestampMs = 1_700_000_000_000L + env.nowElapsedMs,
                    elapsedRealtimeMs = env.nowElapsedMs,
                  )
                else null
              MotionInput.TransitionFixResult(tid, fix)
            }
            10 -> {
              val tid = if (rng.nextBool()) state.transitionId else maxOf(0L, state.transitionId - 1L)
              MotionInput.StationaryRegionArmed(tid, rng.nextBool(), state.lastValidLocation)
            }
            11 -> {
              val loc =
                MotionAnchor(
                  latitude = 37.33 + rng.nextInt(200) * 0.0001,
                  longitude = -122.03,
                  accuracy = (5 + rng.nextInt(30)).toDouble(),
                  timestampMs = 1_700_000_000_000L + env.nowElapsedMs,
                  elapsedRealtimeMs = env.nowElapsedMs,
                )
              MotionInput.StationaryExit(loc, rng.nextBool())
            }
            12 -> {
              val loc =
                MotionAnchor(
                  latitude = 37.33 + rng.nextInt(100) * 0.0001,
                  longitude = -122.03,
                  accuracy = (5 + rng.nextInt(20)).toDouble(),
                  timestampMs = 1_700_000_000_000L + env.nowElapsedMs,
                  elapsedRealtimeMs = env.nowElapsedMs,
                )
              MotionInput.StreamLocation(loc)
            }
            13 -> MotionInput.ForegroundReady(if (rng.nextBool()) state.transitionId else 0L)
            14 -> MotionInput.ForegroundDenied(if (rng.nextBool()) state.transitionId else 0L)
            15 -> {
              val prevSlc = config.useSignificantChangesOnly
              config = config.copy(useSignificantChangesOnly = !prevSlc)
              MotionInput.ConfigChanged(prevSlc)
            }
            16 -> {
              val verifyId = if (rng.nextBool()) (state.pendingExitVerificationTransitionId ?: 9999L) else 9999L
              val fix =
                if (rng.nextBool())
                  MotionAnchor(
                    latitude = 37.33 + rng.nextInt(200) * 0.0001,
                    longitude = -122.03,
                    accuracy = (5 + rng.nextInt(25)).toDouble(),
                    timestampMs = 1_700_000_000_000L + env.nowElapsedMs,
                    elapsedRealtimeMs = env.nowElapsedMs,
                  )
                else null
              MotionInput.ExitVerificationFixResult(verifyId, fix)
            }
            17 -> MotionInput.PermissionRevoked
            else -> MotionInput.SystemDidPauseLocationUpdates
          }

        val res = MotionReducer.reduce(state, input, config, env)
        state = res.state

        assertTrue(state.transitionId >= prevTid)
        assertEquals(state.phase == MotionPhase.DISABLED, !state.enabled)
        if (state.phase == MotionPhase.GEOFENCES_ONLY) {
          assertTrue(state.enabled)
          assertEquals(TrackingMode.GEOFENCES, state.trackingMode)
          assertFalse(state.isMoving)
        }
        when (state.phase) {
          MotionPhase.STARTING, MotionPhase.TRACKING, MotionPhase.STOP_DELAY, MotionPhase.STOP_PENDING ->
            assertTrue(state.isMoving, "Phase ${state.phase} must have isMoving=true")
          MotionPhase.DISABLED,
          MotionPhase.SETTLING,
          MotionPhase.STATIONARY,
          MotionPhase.TRIGGER_PENDING,
          MotionPhase.GEOFENCES_ONLY ->
            assertFalse(state.isMoving, "Phase ${state.phase} must have isMoving=false")
        }
        state.pendingStopTransitionId?.let { pendingStop ->
          assertEquals(MotionPhase.SETTLING, state.phase)
          assertEquals(state.transitionId, pendingStop)
        }

        if (state.transitionId > 0L) {
          val stale =
            MotionReducer.reduce(state, MotionInput.TransitionFixResult(state.transitionId - 1L, null), config, env)
          assertEquals(state, stale.state)
          assertTrue(stale.effects.isEmpty())
        }
      }
    }
  }

  @Test
  fun runtimeFeedsRawLocationToMotionBeforeLocationFilter() {
    TrackingRuntimeCore(platform = ConfigPlatform.IOS).use { runtime ->
      runtime.attachBridge("b1") {}
      runtime
        .ready(
          "b1",
          mapOf(
            "geolocation" to
              mapOf(
                "stationaryRadius" to 25,
                "filter" to mapOf("policy" to "Conservative", "trackingAccuracyThreshold" to 50),
              ),
            "activity" to mapOf("stopTimeout" to 5),
          ),
        )
        .get(2, TimeUnit.SECONDS)

      runtime.start().get(2, TimeUnit.SECONDS)
      runtime.changePace(true).get(2, TimeUnit.SECONDS)

      val anchorFix = MotionAnchor(37.3318, -122.0312, 5.0, 1_000L, 1_000L)
      val tid = runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).transitionId
      runtime.submitMotionInput(MotionInput.TransitionFixResult(tid, anchorFix)).get(2, TimeUnit.SECONDS)
      assertEquals(MotionPhase.TRACKING, runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).phase)

      runtime
        .submitMotionInput(MotionInput.ActivityUpdate(MotionActivity(MotionActivityType.STILL, 100, 2_000L)))
        .get(2, TimeUnit.SECONDS)
      assertEquals(MotionPhase.STOP_PENDING, runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).phase)

      val displacedRejectedFix =
        LocationFix(latitude = 37.3332, longitude = -122.0312, accuracy = 80.0, timestampMs = 10_000L, elapsedRealtimeMs = 10_000L)
      val decision = runtime.processTrackingFix(displacedRejectedFix).get(2, TimeUnit.SECONDS)
      assertTrue(decision is LocationFilterDecision.Reject)
      assertEquals(MotionPhase.TRACKING, runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).phase)
    }
  }

  @Test
  fun runtimePreservesAndroidWhenInUseGuardAndSlcSwapWithoutEnabledChange() {
    TrackingRuntimeCore(platform = ConfigPlatform.ANDROID).use { runtime ->
      val delivered = CopyOnWriteArrayList<TrackingEvent<Any?>>()
      runtime.attachBridge("b1") { delivered.add(it) }
      runtime.ready("b1", emptyMap()).get(2, TimeUnit.SECONDS)
      runtime.setMotionEnvironment(
        MotionEnvironment(
          authorization = LocationAuthLevel.WHEN_IN_USE,
          isForeground = false,
          motionPermissionGranted = true,
          nowElapsedMs = 1_000L,
          bootId = "boot-1",
        )
      )

      runtime.start().get(2, TimeUnit.SECONDS)
      val refused = runtime.changePace(true).get(2, TimeUnit.SECONDS)
      assertFalse(refused.isMoving, "Android background WhenInUse must refuse changePace(true)")

      runtime.setMotionEnvironment(
        MotionEnvironment(
          authorization = LocationAuthLevel.WHEN_IN_USE,
          isForeground = true,
          motionPermissionGranted = true,
          nowElapsedMs = 2_000L,
          bootId = "boot-1",
        )
      )
      val allowed = runtime.changePace(true).get(2, TimeUnit.SECONDS)
      assertTrue(allowed.isMoving)

      delivered.clear()
      runtime.setConfig(mapOf("geolocation" to mapOf("useSignificantChangesOnly" to true))).get(2, TimeUnit.SECONDS)
      assertFalse(delivered.any { it.name == "enabledchange" })
      assertTrue(runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).significantChangesActive)
    }
  }

  @Test
  fun reviewRegressionsIsMovingConfigStopOnStationaryOdometerAndModeSwitching() {
    TrackingRuntimeCore(platform = ConfigPlatform.IOS).use { runtime ->
      val delivered = CopyOnWriteArrayList<TrackingEvent<Any?>>()
      runtime.attachBridge("b1") { delivered.add(it) }
      runtime
        .ready(
          "b1",
          mapOf(
            "isMoving" to true,
            "activity" to mapOf("stopTimeout" to 5, "stopOnStationary" to true),
          ),
        )
        .get(2, TimeUnit.SECONDS)

      val started = runtime.start().get(2, TimeUnit.SECONDS)
      assertTrue(started.isMoving)
      assertEquals(MotionPhase.STARTING, runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).phase)

      val tid1 = runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).transitionId
      val fix1 = MotionAnchor(37.3318, -122.0312, 5.0, 1_000L, 1_000L)
      runtime.submitMotionInput(MotionInput.TransitionFixResult(tid1, fix1)).get(2, TimeUnit.SECONDS)

      delivered.clear()
      runtime.setMotionEnvironment(
        MotionEnvironment(LocationAuthLevel.ALWAYS, true, true, 2_000L, "boot-1")
      )
      runtime
        .submitMotionInput(MotionInput.ActivityUpdate(MotionActivity(MotionActivityType.STILL, 100, 2_000L)))
        .get(2, TimeUnit.SECONDS)
      val stopToken = runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).stopTimerToken ?: -1L
      runtime.setMotionEnvironment(
        MotionEnvironment(LocationAuthLevel.ALWAYS, true, true, 310_000L, "boot-1")
      )
      runtime.submitMotionInput(MotionInput.StopTimeoutFired(stopToken)).get(2, TimeUnit.SECONDS)
      val tidStop = runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).transitionId
      val fix2 = MotionAnchor(37.3328, -122.0312, 5.0, 311_000L, 311_000L)
      runtime.submitMotionInput(MotionInput.TransitionFixResult(tidStop, fix2)).get(2, TimeUnit.SECONDS)

      val finalOdo = runtime.getOdometer().get(2, TimeUnit.SECONDS)
      assertTrue(finalOdo > 50.0, "Final-leg stopOnStationary fix must update odometer, got $finalOdo")
      val names = delivered.map { it.name }
      val locIdx = names.indexOf("location")
      val mcIdx = names.indexOf("motionchange")
      val ecIdx = names.indexOf("enabledchange")
      assertTrue(locIdx >= 0 && mcIdx >= 0 && ecIdx >= 0, "Expected location, motionchange, enabledchange; got $names")
      assertTrue(locIdx < mcIdx && mcIdx < ecIdx, "Expected location -> motionchange -> enabledchange; got $names")

      delivered.clear()
      runtime.startGeofences().get(2, TimeUnit.SECONDS)
      assertEquals(MotionPhase.GEOFENCES_ONLY, runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).phase)
      delivered.clear()
      runtime.start().get(2, TimeUnit.SECONDS)
      assertEquals(MotionPhase.STARTING, runtime.motionStateSnapshot().get(2, TimeUnit.SECONDS).phase)
      assertFalse(delivered.any { it.name == "enabledchange" })
    }
  }
}
