package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Slice 7.2a: alarm fires, heartbeat, moving watchdog and launch-source propagation. */
class AndroidExecutorWakeTest {
  private val anchor = MotionAnchor(10.0, 20.0, 5.0, timestampMs = 1, elapsedRealtimeMs = 1)
  private val tracking = MotionState(enabled = true, isMoving = true, phase = MotionPhase.TRACKING, transitionId = 7)
  private val heartbeatConfig = ExecutorHarness.config("app" to mapOf("heartbeatInterval" to 60))

  // --- Alarm fire -> matching input with the saved token ---------------------------------------------

  private val fireCases =
    listOf(
      Triple(AlarmKind.STOP_TIMEOUT, { t: Long -> MotionEffect.ScheduleStopTimeout(t, 5_000) }, { t: Long -> MotionInput.StopTimeoutFired(t) }),
      Triple(AlarmKind.MOTION_TRIGGER_DELAY, { t: Long -> MotionEffect.ScheduleMotionTriggerDelay(t, 5_000) }, { t: Long -> MotionInput.MotionTriggerDelayFired(t) }),
      Triple(AlarmKind.ELAPSED_LIMIT, { t: Long -> MotionEffect.ScheduleElapsedLimit(t, 5_000) }, { t: Long -> MotionInput.ElapsedLimitFired(t) }),
    )

  @Test
  fun aFiringAlarmSubmitsTheMatchingInputWithTheSavedTokenAndForgetsTheSavedCopy() {
    for ((kind, schedule, fired) in fireCases) {
      val h = ExecutorHarness()
      h.exec(schedule(42))
      val saved = h.alarmStore.items.getValue(kind)

      h.executor.onAlarmFired(kind, saved.token)

      assertEquals(listOf<Pair<MotionInput, LaunchSource?>>(fired(42) to LaunchSource.EXACT_ALARM), h.runtime.inputs, "$kind")
      assertTrue(h.alarmStore.items.isEmpty(), "$kind saved copy must be gone")
    }
  }

  @Test
  fun anAlarmThatFiresWhileExactAlarmsAreNotAllowedReportsTheInexactSource() {
    val h = ExecutorHarness()
    h.alarms.canScheduleExact = false
    h.exec(MotionEffect.ScheduleStopTimeout(42, 5_000))
    h.executor.onAlarmFired(AlarmKind.STOP_TIMEOUT, 42)
    assertEquals(LaunchSource.INEXACT_ALARM, h.runtime.inputs.single().second)
  }

  @Test
  fun aStaleAlarmStillGoesToTheReducerButNeverDeletesTheNewerSavedAlarm() {
    val h = ExecutorHarness()
    h.exec(MotionEffect.ScheduleStopTimeout(1, 5_000))
    h.exec(MotionEffect.ScheduleStopTimeout(2, 9_000))

    h.executor.onAlarmFired(AlarmKind.STOP_TIMEOUT, 1)

    assertEquals(listOf<MotionInput>(MotionInput.StopTimeoutFired(1)), h.runtime.submitted)
    assertEquals(2, h.alarmStore.items.getValue(AlarmKind.STOP_TIMEOUT).token)
  }

  private fun deferredLaunch(h: ExecutorHarness) {
    h.gateHarness.permissions.canStart = false
    h.gateHarness.gate.request(LaunchRequest("fgs-7", 7, LaunchSource.LOCATION_UPDATE))
    h.gateHarness.drain()
    assertEquals(0, h.gateHarness.starter.starts.size)
    h.gateHarness.permissions.canStart = true
  }

  @Test
  fun afterAPermittedWakeTheSavedLaunchRequestsAreRetriedWithThatSource() {
    val h = ExecutorHarness()
    deferredLaunch(h)
    h.exec(MotionEffect.ScheduleStopTimeout(42, 5_000))

    h.executor.onAlarmFired(AlarmKind.STOP_TIMEOUT, 42)
    h.gateHarness.drain()

    assertEquals(1, h.gateHarness.starter.starts.size)
  }

  @Test
  fun anInexactAlarmWakeDoesNotRetryTheLaunchWhileTheAppIsHidden() {
    val h = ExecutorHarness()
    h.alarms.canScheduleExact = false
    deferredLaunch(h)
    h.exec(MotionEffect.ScheduleStopTimeout(42, 5_000))

    h.executor.onAlarmFired(AlarmKind.STOP_TIMEOUT, 42)
    h.gateHarness.drain()

    assertEquals(0, h.gateHarness.starter.starts.size)
  }

  // --- Launch source propagation -------------------------------------------------------------------------

  private fun launchSourceFor(wake: LaunchSource?, visible: Boolean): LaunchSource {
    val h = ExecutorHarness()
    h.gateHarness.visibility.isVisible = visible
    h.runtime.currentWakeSource = wake
    h.exec(MotionEffect.RequestForegroundService(7))
    h.gateHarness.drain()
    return h.gateHarness.store.items.getValue("fgs-7").request.source
  }

  @Test
  fun aForegroundServiceRequestUsesTheSourceOfTheWakeThatProducedIt() {
    assertEquals(LaunchSource.GEOFENCE, launchSourceFor(LaunchSource.GEOFENCE, visible = false))
    assertEquals(LaunchSource.ACTIVITY_TRANSITION, launchSourceFor(LaunchSource.ACTIVITY_TRANSITION, visible = true))
    assertEquals(LaunchSource.EXACT_ALARM, launchSourceFor(LaunchSource.EXACT_ALARM, visible = false))
  }

  @Test
  fun withNoWakeSourceAVisibleAppIsAppForegroundAndAHiddenOneIsALocationUpdate() {
    assertEquals(LaunchSource.APP_FOREGROUND, launchSourceFor(null, visible = true))
    assertEquals(LaunchSource.LOCATION_UPDATE, launchSourceFor(null, visible = false))
  }

  @Test
  fun stopForegroundServiceIfNotStickyStopsTheServiceUnlessTheNotificationIsSticky() {
    val h = ExecutorHarness()
    h.exec(MotionEffect.StopForegroundServiceIfNotSticky)
    h.gateHarness.drain()
    assertEquals(1, h.gateHarness.starter.stops)

    val sticky = ExecutorHarness(ExecutorHarness.config("app" to mapOf("notification" to mapOf("sticky" to true))))
    sticky.exec(MotionEffect.StopForegroundServiceIfNotSticky)
    sticky.gateHarness.drain()
    assertEquals(0, sticky.gateHarness.starter.stops)
  }

  // --- Heartbeat -------------------------------------------------------------------------------------------

  @Test
  fun startingTheHeartbeatSchedulesAOneShotAlarmAtTheConfiguredInterval() {
    val h = ExecutorHarness(heartbeatConfig)
    h.exec(MotionEffect.StartPreventSuspendAndHeartbeat)
    assertEquals(h.clock.currentMs + 60_000, h.alarms.last(AlarmKind.HEARTBEAT)!!.at)
    assertNotNull(h.alarmStore.items[AlarmKind.HEARTBEAT])
  }

  @Test
  fun noHeartbeatIsScheduledWhenTheIntervalIsNotPositiveOrTrackingIsOff() {
    val off = ExecutorHarness()
    off.exec(MotionEffect.StartPreventSuspendAndHeartbeat)
    assertTrue(off.alarms.scheduled.isEmpty())

    val disabled = ExecutorHarness(heartbeatConfig)
    disabled.exec(MotionEffect.StartPreventSuspendAndHeartbeat, state = MotionState(enabled = false))
    assertTrue(disabled.alarms.scheduled.isEmpty())
  }

  @Test
  fun stoppingTheHeartbeatCancelsItsAlarm() {
    val h = ExecutorHarness(heartbeatConfig)
    h.exec(MotionEffect.StartPreventSuspendAndHeartbeat)
    h.exec(MotionEffect.StopPreventSuspendAndHeartbeat)
    assertEquals(listOf(AlarmKind.HEARTBEAT), h.alarms.cancelled)
    assertTrue(h.alarmStore.items.isEmpty())
  }

  @Test
  fun aFiringHeartbeatEmitsTheHeartbeatEventLikeIosThenArmsTheNextOne() {
    val h = ExecutorHarness(heartbeatConfig)
    h.state = MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7, lastValidLocation = anchor)
    h.exec(MotionEffect.StartPreventSuspendAndHeartbeat)
    val first = h.alarmStore.items.getValue(AlarmKind.HEARTBEAT)
    h.clock.currentMs += 60_000

    h.executor.onAlarmFired(AlarmKind.HEARTBEAT, first.token)

    assertEquals(
      listOf<Pair<String, Any?>>(
        "heartbeat" to
          mapOf(
            "location" to
              mapOf(
                "coords" to mapOf("latitude" to 10.0, "longitude" to 20.0, "accuracy" to 5.0),
                "is_moving" to false,
              )
          )
      ),
      h.runtime.events,
    )
    val next = h.alarmStore.items.getValue(AlarmKind.HEARTBEAT)
    assertTrue(next.token != first.token, "a new alarm, not the old one")
    assertEquals(h.clock.currentMs + 60_000, next.deadlineElapsedMs)
    assertTrue(h.runtime.inputs.isEmpty(), "the heartbeat is an event, not a motion input")
  }

  @Test
  fun aHeartbeatWithNoKnownLocationCarriesANullLocation() {
    val h = ExecutorHarness(heartbeatConfig)
    h.exec(MotionEffect.StartPreventSuspendAndHeartbeat)
    h.executor.onAlarmFired(AlarmKind.HEARTBEAT, h.alarmStore.items.getValue(AlarmKind.HEARTBEAT).token)
    assertEquals(listOf<Pair<String, Any?>>("heartbeat" to mapOf("location" to null)), h.runtime.events)
  }

  @Test
  fun aHeartbeatFiringAfterTrackingWasStoppedEmitsNothingAndDoesNotRearm() {
    val h = ExecutorHarness(heartbeatConfig)
    h.exec(MotionEffect.StartPreventSuspendAndHeartbeat)
    val token = h.alarmStore.items.getValue(AlarmKind.HEARTBEAT).token
    h.state = MotionState(enabled = false)

    h.executor.onAlarmFired(AlarmKind.HEARTBEAT, token)

    assertTrue(h.runtime.events.isEmpty())
    assertTrue(h.alarmStore.items.isEmpty())
    assertEquals(1, h.alarms.scheduled.size)
  }

  @Test
  fun aHeartbeatFiringWhileMovingEmitsNothingAndDoesNotRearm() {
    val h = ExecutorHarness(heartbeatConfig)
    h.exec(MotionEffect.StartPreventSuspendAndHeartbeat)
    val token = h.alarmStore.items.getValue(AlarmKind.HEARTBEAT).token
    h.state = tracking

    h.executor.onAlarmFired(AlarmKind.HEARTBEAT, token)

    assertTrue(h.runtime.events.isEmpty())
    assertTrue(h.alarmStore.items.isEmpty())
    assertEquals(1, h.alarms.scheduled.size)
  }

  @Test
  fun aHeartbeatWithAStaleTokenIsIgnored() {
    val h = ExecutorHarness(heartbeatConfig)
    h.exec(MotionEffect.StartPreventSuspendAndHeartbeat)
    h.executor.onAlarmFired(AlarmKind.HEARTBEAT, -1)
    assertTrue(h.runtime.events.isEmpty())
    assertNotNull(h.alarmStore.items[AlarmKind.HEARTBEAT])
  }

  // --- Moving watchdog -------------------------------------------------------------------------------------------

  private fun trackingHarness(): ExecutorHarness {
    val h = ExecutorHarness()
    h.state = tracking
    h.exec(MotionEffect.StartTrackingStream(false), state = tracking)
    return h
  }

  private fun ExecutorHarness.watchdog() = alarmStore.items.getValue(AlarmKind.MOVING_WATCHDOG)

  @Test
  fun theMovingWatchdogIsArmedWhileTrackingWith60SecondsPlusAMinuteBeforeTwoFixesExist() {
    val h = trackingHarness()
    assertEquals(h.clock.currentMs + 120_000, h.alarms.last(AlarmKind.MOVING_WATCHDOG)!!.at)
    assertEquals(h.clock.currentMs + 120_000, h.watchdog().deadlineElapsedMs)
  }

  @Test
  fun theWatchdogPeriodIs60SecondsPlusTheGapBetweenTheLastTwoAcceptedFixes() {
    val h = trackingHarness()
    h.runtime.decision = LocationFilterDecision.Accept(h.fix(), 0.0)
    h.clock.currentMs += 1_000
    h.hub.deliverLocations(listOf(h.fix(elapsedMs = 1_000, lat = 10.00)))
    h.clock.currentMs += 10_000
    h.hub.deliverLocations(listOf(h.fix(elapsedMs = 11_000, lat = 10.01)))

    h.executor.onAlarmFired(AlarmKind.MOVING_WATCHDOG, h.watchdog().token)

    assertEquals(h.clock.currentMs + 70_000, h.watchdog().deadlineElapsedMs)
    assertEquals(0, h.provider.stopCount, "fixes arrived, so the stream is not restarted")
  }

  @Test
  fun aWatchdogThatFiresWithNoFixSinceItWasArmedRestartsTheStreamLogsAndRearms() {
    val h = trackingHarness()
    val startsBefore = h.provider.startCalls.size
    h.clock.currentMs += 120_000

    h.executor.onAlarmFired(AlarmKind.MOVING_WATCHDOG, h.watchdog().token)

    assertEquals(1, h.provider.stopCount, "the continuous lease was released")
    assertEquals(startsBefore + 1, h.provider.startCalls.size, "and acquired again")
    assertEquals(1, h.hub.activeLeaseCount)
    assertEquals(listOf("event=movingWatchdog action=restartStream"), h.diag.lines)
    assertEquals(h.clock.currentMs + 120_000, h.watchdog().deadlineElapsedMs)
  }

  @Test
  fun aWatchdogFiringWhenAFixArrivedSinceItWasArmedDoesNotRestartTheStream() {
    val h = trackingHarness()
    h.clock.currentMs += 30_000
    h.hub.deliverLocations(listOf(h.fix()))
    h.clock.currentMs += 90_000

    h.executor.onAlarmFired(AlarmKind.MOVING_WATCHDOG, h.watchdog().token)

    assertEquals(0, h.provider.stopCount)
    assertTrue(h.diag.lines.isEmpty())
  }

  @Test
  fun theWatchdogIsCancelledWhenTheStateLeavesTracking() {
    val h = trackingHarness()
    val stopping = tracking.copy(phase = MotionPhase.STOP_PENDING)
    h.state = stopping

    h.exec(MotionEffect.KeepUpdatesAtLowPrecision, state = stopping)

    assertTrue(AlarmKind.MOVING_WATCHDOG in h.alarms.cancelled)
    assertFalse(AlarmKind.MOVING_WATCHDOG in h.alarmStore.items)
  }

  @Test
  fun aWatchdogThatFiresAfterTrackingEndedDoesNotRestartOrRearm() {
    val h = trackingHarness()
    val token = h.watchdog().token
    h.state = tracking.copy(phase = MotionPhase.STATIONARY)
    val scheduledBefore = h.alarms.scheduled.size

    h.executor.onAlarmFired(AlarmKind.MOVING_WATCHDOG, token)

    assertEquals(0, h.provider.stopCount)
    assertEquals(scheduledBefore, h.alarms.scheduled.size)
    assertFalse(AlarmKind.MOVING_WATCHDOG in h.alarmStore.items)
  }

  @Test
  fun aWatchdogWithAStaleTokenIsIgnored() {
    val h = trackingHarness()
    h.executor.onAlarmFired(AlarmKind.MOVING_WATCHDOG, -5)
    assertEquals(0, h.provider.stopCount)
    assertEquals(1, h.alarms.scheduled.size)
  }
}
