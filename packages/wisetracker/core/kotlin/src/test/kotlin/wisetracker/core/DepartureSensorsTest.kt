package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A trip must start from the phone's own sensors when Play services notices nothing. */
class DepartureSensorsTest {
  private val anchor = MotionAnchor(10.0, 20.0, 5.0, timestampMs = 1, elapsedRealtimeMs = 1)
  private val stationary =
    MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7, stationaryAnchor = anchor)
  private val moving = MotionState(enabled = true, isMoving = true, phase = MotionPhase.TRACKING, transitionId = 8)
  private val sensors = FakeDepartureSensors()

  private fun harness(state: MotionState = stationary, config: NormalizedConfig? = null): ExecutorHarness {
    val h = ExecutorHarness(config, departure = sensors)
    h.state = state
    h.executor.reconcile(state, h.runtime.currentConfig)
    return h
  }

  private fun ExecutorHarness.steps(total: Long, afterMs: Long = 0) {
    clock.currentMs += afterMs
    sensors.lastTotal = total
    sensors.onSteps!!.invoke(total, clock.currentMs)
  }

  private fun ExecutorHarness.activities() =
    runtime.inputs.mapNotNull { (input, source) -> (input as? MotionInput.ActivityUpdate)?.let { it.activity.type to source } }

  @Test
  fun walkingAwayStartsTheTripWithoutPlayServices() {
    val h = harness()
    h.steps(1_000)
    h.steps(1_020, afterMs = 10_000)
    assertTrue(h.activities().isEmpty())
    h.steps(1_040, afterMs = 10_000)
    assertEquals(listOf(MotionActivityType.WALKING to LaunchSource.MOTION_SENSOR), h.activities())
  }

  @Test
  fun stepsCountedWhileTheProcessorSleptStartTheTripAtTheNextCheck() {
    val h = harness()
    h.steps(1_000)
    h.steps(1_200, afterMs = 600_000)
    assertEquals(1, h.activities().size)
  }

  @Test
  fun fewStepsSpreadOverTimeDoNotStartATrip() {
    val h = harness()
    for (i in 0..20) h.steps(1_000L + i * 15, afterMs = 60_000)
    assertTrue(h.activities().isEmpty())
  }

  @Test
  fun aRebootedCounterStartsFromZeroWithoutATrip() {
    val h = harness()
    h.steps(5_000)
    h.steps(10, afterMs = 1_000)
    assertTrue(h.activities().isEmpty())
  }

  @Test
  fun stepsTakenWhileMovingDoNotReopenTheTripOnceThePhoneStops() {
    val h = harness(moving)
    h.steps(1_000)
    h.steps(1_100, afterMs = 30_000)
    h.exec(state = stationary.also { h.state = it })
    h.steps(1_110, afterMs = 1_000)
    assertTrue(h.activities().isEmpty())
  }

  @Test
  fun anAppThatIgnoresWalkingIsNotStartedBySteps() {
    val h = harness(config = ExecutorHarness.config("activity" to mapOf("triggerActivities" to "in_vehicle")))
    h.steps(1_000)
    h.steps(1_100, afterMs = 10_000)
    assertTrue(h.activities().isEmpty())
  }

  @Test
  fun significantMotionAsksWhereThePhoneIsAtMostOnceAMinute() {
    val h = harness()
    sensors.onMotion!!.invoke()
    sensors.onMotion!!.invoke()
    val expected: Pair<MotionInput, LaunchSource?> =
      MotionInput.StationaryExit(location = null, isCurrentRegion = true) to LaunchSource.MOTION_SENSOR
    assertEquals(listOf(expected), h.runtime.inputs.toList())
    h.clock.currentMs += 61_000
    sensors.onMotion!!.invoke()
    assertEquals(2, h.runtime.inputs.size)
  }

  @Test
  fun theTimedCheckPollsTheCounterAndArmsTheNextOne() {
    val h = harness()
    val first = assertNotNull(h.alarms.last(AlarmKind.DEPARTURE_CHECK))
    assertEquals(h.clock.currentMs + 120_000, first.at)
    h.clock.currentMs = first.at
    h.executor.onAlarmFired(AlarmKind.DEPARTURE_CHECK, first.token)
    assertEquals(1, sensors.polls)
    val second = assertNotNull(h.alarms.last(AlarmKind.DEPARTURE_CHECK))
    assertNotEquals(first.token, second.token)
    assertEquals(h.clock.currentMs + 120_000, second.at)
    h.executor.onAlarmFired(AlarmKind.DEPARTURE_CHECK, first.token)
    assertEquals(1, sensors.polls, "an old alarm is ignored")
  }

  @Test
  fun theCheckAfterSignificantMotionAsksAgainWhereThePhoneIsForFiveMinutes() {
    val h = harness()
    sensors.onMotion!!.invoke()
    repeat(4) {
      val alarm = assertNotNull(h.alarms.last(AlarmKind.DEPARTURE_CHECK))
      h.clock.currentMs = alarm.at
      h.executor.onAlarmFired(AlarmKind.DEPARTURE_CHECK, alarm.token)
    }
    // At once, after 2 and after 4 minutes; the checks after 6 and 8 minutes only poll the counter.
    assertEquals(3, h.runtime.submitted.count { it is MotionInput.StationaryExit })
  }

  private val sticky = ExecutorHarness.config("app" to mapOf("notification" to mapOf("sticky" to true)))

  private fun ExecutorHarness.fireDepartureCheck() {
    val alarm = assertNotNull(alarms.last(AlarmKind.DEPARTURE_CHECK))
    clock.currentMs = maxOf(clock.currentMs, alarm.at)
    executor.onAlarmFired(AlarmKind.DEPARTURE_CHECK, alarm.token)
    gateHarness.drain()
  }

  /** Android gives no step or motion events to an app in the background without a foreground service. */
  @Test
  fun aStillPhoneWithAStickyNotificationGetsTheServiceBack() {
    val h = harness(config = sticky)
    h.gateHarness.drain()
    assertEquals(1, h.gateHarness.starter.starts.size, "after a restart of the process")
    h.gateHarness.gate.onForegroundReady("fgs-7")
    h.fireDepartureCheck()
    assertEquals(2, h.gateHarness.starter.starts.size, "and with every check while it is down")
    val plain = harness()
    plain.fireDepartureCheck()
    assertEquals(0, plain.gateHarness.starter.starts.size)
  }

  @Test
  fun turningTheStickyNotificationOnWhileStillStartsTheService() {
    val h = harness()
    h.runtime.currentConfig = sticky
    h.executor.handleConfigCommitted(ConfigCommitResult(sticky, sticky, setOf("app.notification"), emptyList()), sticky)
    h.gateHarness.drain()
    assertEquals(1, h.gateHarness.starter.starts.size)
  }

  @Test
  fun turningTrackingOffStopsTheServiceOfAStickyNotificationToo() {
    val h = harness(config = sticky)
    h.gateHarness.drain()
    h.gateHarness.gate.onForegroundReady("fgs-7")
    h.state = MotionState(enabled = false)
    val before = h.gateHarness.starter.stops
    h.executor.execute(listOf(MotionEffect.StopForegroundServiceIfNotSticky), h.state, sticky)
    h.gateHarness.drain()
    assertEquals(before + 1, h.gateHarness.starter.stops)
  }

  @Test
  fun geofencesOnlyModeLetsTheServiceOfAStickyNotificationGo() {
    val h = harness(config = sticky)
    h.gateHarness.drain()
    h.gateHarness.gate.onForegroundReady("fgs-7")
    h.state = MotionState(enabled = true, trackingMode = TrackingMode.GEOFENCES, phase = MotionPhase.GEOFENCES_ONLY, transitionId = 8)
    h.executor.execute(listOf(MotionEffect.StopForegroundServiceIfNotSticky), h.state, sticky)
    h.gateHarness.drain()
    assertEquals(1, h.gateHarness.starter.stops)
  }

  @Test
  fun silentSensorsAskForNoPositionWhileATripMayNotStart() {
    sensors.canStartTrip = false
    val h = harness()
    sensors.answers = false
    repeat(6) { h.fireDepartureCheck() }
    assertEquals(0, h.runtime.submitted.count { it is MotionInput.StationaryExit })
  }

  @Test
  fun sensorsThatStaySilentAreReplacedByPositionChecks() {
    val h = harness()
    sensors.answers = false
    repeat(6) { h.fireDepartureCheck() }
    // The first check only asks; after that a position with every second check.
    assertEquals(3, h.runtime.submitted.count { it is MotionInput.StationaryExit })
  }

  @Test
  fun sensorsThatAnswerCostNoPositionChecks() {
    val h = harness()
    repeat(6) { h.fireDepartureCheck() }
    assertEquals(0, h.runtime.submitted.count { it is MotionInput.StationaryExit })
  }

  @Test
  fun aRestartedProcessKeepsTheSavedCheckAndListensAgain() {
    val h = ExecutorHarness(departure = sensors)
    val at = h.clock.currentMs + 30_000
    h.alarmStore.save(SavedAlarm(AlarmKind.DEPARTURE_CHECK, 9, at, "boot-1"))
    h.state = stationary
    h.executor.reconcile(stationary, h.runtime.currentConfig)
    assertEquals(FakeAlarmPort.Scheduled(AlarmKind.DEPARTURE_CHECK, 9, at), h.alarms.last(AlarmKind.DEPARTURE_CHECK))
    assertTrue(sensors.running)
  }

  @Test
  fun theCheckIsNotArmedWhileMovingAndNothingRunsWhenTrackingIsOff() {
    val h = harness(moving)
    assertNull(h.alarmStore.items[AlarmKind.DEPARTURE_CHECK])
    assertTrue(sensors.running)
    h.state = MotionState(enabled = false)
    h.executor.reconcile(h.state, h.runtime.currentConfig)
    assertFalse(sensors.running)
  }

  @Test
  fun appsThatTurnedMotionUpdatesOffGetNoSensors() {
    harness(config = ExecutorHarness.config("activity" to mapOf("disableMotionActivityUpdates" to true)))
    assertFalse(sensors.running)
  }

  private fun ExecutorHarness.fireMovingWatchdog() {
    val alarm = assertNotNull(alarms.last(AlarmKind.MOVING_WATCHDOG))
    clock.currentMs = maxOf(clock.currentMs, alarm.at)
    executor.onAlarmFired(AlarmKind.MOVING_WATCHDOG, alarm.token)
  }

  @Test
  fun aTripThatPlayServicesNeverNoticedStillEnds() {
    val h = harness(moving)
    h.steps(1_000, afterMs = 1_000)
    h.fireMovingWatchdog()
    assertTrue(h.activities().isEmpty(), "a recent step keeps the trip open")
    h.clock.currentMs += 180_000
    h.fireMovingWatchdog()
    assertEquals(listOf(MotionActivityType.STILL), h.activities().map { it.first })
  }

  @Test
  fun aRefusedStartIsNotTriedAndTheStepsCountOnceItIsAllowed() {
    sensors.canStartTrip = false
    val h = harness()
    h.steps(1_000)
    h.steps(1_100, afterMs = 10_000)
    sensors.onMotion!!.invoke()
    assertTrue(h.runtime.inputs.isEmpty())
    sensors.canStartTrip = true
    h.steps(1_101, afterMs = 1_000)
    assertEquals(1, h.activities().size)
  }

  @Test
  fun stepsTakenWhileTrackingWasPausedDoNotStartATrip() {
    val h = harness()
    h.steps(1_000)
    h.state = MotionState(enabled = false)
    h.executor.reconcile(h.state, h.runtime.currentConfig)
    h.state = stationary
    h.executor.reconcile(stationary, h.runtime.currentConfig)
    h.steps(1_300, afterMs = 3_600_000)
    assertTrue(h.activities().isEmpty())
  }

  @Test
  fun aPositionCheckKeepsTheProcessorAwakeLongerThanAStepCheck() {
    val h = harness()
    sensors.onMotion!!.invoke()
    h.clock.currentMs += 600_000
    val alarm = assertNotNull(h.alarms.last(AlarmKind.DEPARTURE_CHECK))
    h.executor.onAlarmFired(AlarmKind.DEPARTURE_CHECK, alarm.token)
    assertEquals(listOf(15_000L, 3_000L), sensors.awake.toList())
  }

  @Test
  fun aLongGapBetweenTripsDoesNotPutOffTheStillnessCheck() {
    val h = harness(moving)
    h.runtime.decision = LocationFilterDecision.Accept(h.fix(), 0.0)
    h.hub.deliverLocations(listOf(h.fix(elapsedMs = 1_000, lat = 10.00)))
    h.clock.currentMs += 8 * 3_600_000L
    h.hub.deliverLocations(listOf(h.fix(elapsedMs = 28_801_000, lat = 10.01)))
    h.fireMovingWatchdog()
    val at = h.clock.currentMs
    assertTrue(assertNotNull(h.alarms.last(AlarmKind.MOVING_WATCHDOG)).at - at <= 180_000)
  }

  /** Coordinates are not saved, so a restarted process is stationary without an anchor. */
  @Test
  fun afterARestartTheFirstUsableFixBecomesTheAnchorAndTheNextOneShowsTheDeparture() {
    val config = MotionConfig(platform = ConfigPlatform.ANDROID)
    val env = MotionEnvironment(nowElapsedMs = 1_000)
    var state = MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7)
    fun check(lat: Double, accuracy: Double) {
      state = MotionReducer.reduce(state, MotionInput.StationaryExit(null, true), config, env).state
      val id = assertNotNull(state.pendingExitVerificationTransitionId)
      val fix = MotionAnchor(lat, 20.0, accuracy, timestampMs = 1, elapsedRealtimeMs = 1)
      state = MotionReducer.reduce(state, MotionInput.ExitVerificationFixResult(id, fix), config, env).state
    }
    check(10.0, accuracy = 400.0)
    assertNull(state.stationaryAnchor, "a poor fix is no anchor")
    check(10.0, accuracy = 10.0)
    assertEquals(MotionPhase.STATIONARY, state.phase)
    check(10.01, accuracy = 10.0)
    assertTrue(state.isMoving)
  }

  @Test
  fun aPositionThatWandersIndoorsDoesNotKeepTheTripOpen() {
    val h = harness(moving)
    h.runtime.decision = LocationFilterDecision.Accept(h.fix(), 0.0)
    for (i in 0..5) {
      h.steps(1_000L + i, afterMs = 0)
      h.clock.currentMs += 60_000
      // About 11 m to and fro.
      h.hub.deliverLocations(listOf(h.fix(elapsedMs = h.clock.currentMs, lat = 10.0 + (i % 2) * 0.0001)))
      h.fireMovingWatchdog()
    }
    assertTrue(h.activities().isNotEmpty())
  }

  @Test
  fun aDriveThatNobodyReportedStaysOpenWithoutSteps() {
    val h = harness(moving)
    h.steps(1_000)
    h.runtime.decision = LocationFilterDecision.Accept(h.fix(), 0.0)
    for (i in 1..10) {
      h.clock.currentMs += 60_000
      h.hub.deliverLocations(listOf(h.fix(elapsedMs = h.clock.currentMs, lat = 10.0 + i * 0.001)))
      h.fireMovingWatchdog()
    }
    assertTrue(h.activities().isEmpty())
  }

  @Test
  fun aFewStepsInARoomDoNotKeepTheTripOpen() {
    val h = harness(moving)
    for (i in 0..5) {
      h.steps(1_000L + i * 3, afterMs = 60_000)
      h.fireMovingWatchdog()
    }
    assertTrue(h.activities().isNotEmpty())
  }

  @Test
  fun walkingAfterARideLetsTheTripEnd() {
    val h = harness(moving)
    h.state =
      moving.copy(
        lastActivity = MotionActivity(MotionActivityType.IN_VEHICLE, timestampMs = 1),
        lastActivityTimeMs = 1_700_000_000_000L + h.clock.currentMs,
      )
    h.steps(1_000, afterMs = 1_000)
    h.clock.currentMs += 600_000
    h.fireMovingWatchdog()
    assertEquals(listOf(MotionActivityType.STILL), h.activities().map { it.first })
  }

  @Test
  fun walkingOnWhileTheStopTimerRunsNeedsNoPermissionToStart() {
    sensors.canStartTrip = false
    val h = harness(moving.copy(phase = MotionPhase.STOP_PENDING))
    h.steps(1_000)
    h.steps(1_100, afterMs = 10_000)
    assertEquals(1, h.activities().size)
  }

  @Test
  fun aRideIsNotEndedByTheMissingSteps() {
    val riding = moving.copy(lastActivity = MotionActivity(MotionActivityType.IN_VEHICLE, timestampMs = 1))
    val h = harness(riding)
    h.clock.currentMs += 600_000
    h.fireMovingWatchdog()
    assertTrue(h.activities().isEmpty())
  }

  @Test
  fun anAppWithoutStopDetectionIsNotToldThatThePhoneIsStill() {
    val h = harness(moving, ExecutorHarness.config("activity" to mapOf("disableStopDetection" to true)))
    h.clock.currentMs += 600_000
    h.fireMovingWatchdog()
    assertTrue(h.activities().isEmpty())
  }

  @Test
  fun withoutAStepCounterStillnessIsLeftToPlayServices() {
    sensors.counts = false
    val h = harness(moving)
    h.clock.currentMs += 600_000
    h.fireMovingWatchdog()
    assertTrue(h.activities().isEmpty())
  }
}
