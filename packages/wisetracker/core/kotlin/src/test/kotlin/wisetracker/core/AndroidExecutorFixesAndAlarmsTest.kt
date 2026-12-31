package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Slice 7.2a: single fixes, guarded stationary geofence arming, and timer effects as saved alarms. */
class AndroidExecutorFixesAndAlarmsTest {
  private val h = ExecutorHarness()
  private val anchor = MotionAnchor(10.0, 20.0, 5.0, timestampMs = 1, elapsedRealtimeMs = 1)

  // --- Transition and exit-verification fixes ------------------------------------------------------

  @Test
  fun aTransitionFixAsksForHighAccuracyAndFinishesOnTheFirstFixWithin20Metres() {
    h.exec(MotionEffect.RequestTransitionFix(7))
    assertEquals(1, h.hub.activeLeaseCount)
    assertEquals(DesiredAccuracy.HIGH, h.provider.startCalls.last().accuracy)

    val good = h.fix(accuracy = 15.0)
    h.hub.deliverLocations(listOf(h.fix(accuracy = 60.0, elapsedMs = 500), good))

    assertEquals(
      listOf<MotionInput>(MotionInput.TransitionFixResult(7, MotionAnchor.from(good))),
      h.runtime.submitted,
    )
    assertEquals(0, h.hub.activeLeaseCount, "lease released after the fix")
    assertTrue(h.timers.scheduled.isEmpty(), "timeout cancelled after the fix")
  }

  @Test
  fun aTransitionFixThatTimesOutReportsTheBestFixSeen() {
    h.exec(MotionEffect.RequestTransitionFix(7))
    val best = h.fix(accuracy = 40.0, elapsedMs = 2_000)
    h.hub.deliverLocations(listOf(h.fix(accuracy = 90.0, elapsedMs = 1_000), best))
    assertTrue(h.runtime.inputs.isEmpty())

    h.timer(AndroidMotionEffectExecutor.DEFAULT_TRANSITION_FIX_TIMEOUT_MS).block()

    assertEquals(listOf<MotionInput>(MotionInput.TransitionFixResult(7, MotionAnchor.from(best))), h.runtime.submitted)
    assertEquals(0, h.hub.activeLeaseCount)
  }

  @Test
  fun aTransitionFixThatTimesOutWithNoFixReportsNull() {
    h.exec(MotionEffect.RequestTransitionFix(7))
    h.timer(AndroidMotionEffectExecutor.DEFAULT_TRANSITION_FIX_TIMEOUT_MS).block()
    assertEquals(listOf<MotionInput>(MotionInput.TransitionFixResult(7, null)), h.runtime.submitted)
  }

  @Test
  fun aLocationErrorEndsTheTransitionFixWithTheBestFixSoFar() {
    h.exec(MotionEffect.RequestTransitionFix(7))
    h.hub.deliverError(LocationErrorCode.LOCATION_UNKNOWN)
    assertEquals(listOf<MotionInput>(MotionInput.TransitionFixResult(7, null)), h.runtime.submitted)
  }

  @Test
  fun cancelTransitionFixReleasesTheLeaseAndTheTimeoutWithoutAResult() {
    h.exec(MotionEffect.RequestTransitionFix(7))
    h.exec(MotionEffect.CancelTransitionFix)
    assertEquals(0, h.hub.activeLeaseCount)
    assertTrue(h.timers.scheduled.isEmpty())
    assertTrue(h.runtime.inputs.isEmpty())
  }

  @Test
  fun anExitVerificationFixReportsAnExitVerificationResult() {
    h.exec(MotionEffect.RequestExitVerificationFix(9))
    val good = h.fix(accuracy = 10.0)
    h.hub.deliverLocations(listOf(good))
    assertEquals(
      listOf<MotionInput>(MotionInput.ExitVerificationFixResult(9, MotionAnchor.from(good))),
      h.runtime.submitted,
    )
  }

  // --- Guarded stationary geofence arming ------------------------------------------------------------

  @Test
  fun armStationaryRegionArmsTheGeofenceWithTheTransitionIdAndTheEffectRadius() {
    h.state = h.state.copy(transitionId = 7)
    h.exec(MotionEffect.ArmStationaryRegion(7, anchor, 150.0))
    val arm = h.geofence.arms.single()
    assertEquals(StationaryRegionId.make(7), arm.id)
    assertEquals(anchor, arm.anchor)
    assertEquals(150.0, arm.radius)
  }

  @Test
  fun aConfirmedArmFeedsStationaryRegionArmedAndReleasesTheSettlementLease() {
    h.state = h.state.copy(transitionId = 7)
    h.exec(MotionEffect.KeepAliveForSettlement, MotionEffect.ArmStationaryRegion(7, anchor, 150.0))
    assertEquals(1, h.hub.activeLeaseCount)

    h.geofence.arms.single().callback(true)

    assertEquals(listOf<MotionInput>(MotionInput.StationaryRegionArmed(7, true, anchor)), h.runtime.submitted)
    assertEquals(0, h.hub.activeLeaseCount)
    assertEquals(StationaryRegionId.make(7), h.executor.activeStationaryRegionId)
    assertTrue(h.timers.scheduled.isEmpty(), "arm timeout cancelled")
  }

  @Test
  fun theOlderGeofenceIsRemovedOnlyAfterTheNewOneIsConfirmed() {
    h.state = h.state.copy(transitionId = 6)
    h.exec(MotionEffect.ArmStationaryRegion(6, anchor, 150.0))
    h.geofence.arms.last().callback(true)
    h.state = h.state.copy(transitionId = 7)

    h.exec(MotionEffect.ArmStationaryRegion(7, anchor, 150.0))
    assertTrue(h.geofence.removed.isEmpty(), "old region must stay until the new one is confirmed")
    h.geofence.arms.last().callback(true)

    assertEquals(listOf(StationaryRegionId.make(6)), h.geofence.removed)
    assertEquals(StationaryRegionId.make(7), h.executor.activeStationaryRegionId)
  }

  @Test
  fun aRefusedArmReportsFailureAndKeepsTheOlderGeofence() {
    h.state = h.state.copy(transitionId = 6)
    h.exec(MotionEffect.ArmStationaryRegion(6, anchor, 150.0))
    h.geofence.arms.last().callback(true)
    h.state = h.state.copy(transitionId = 7)
    h.exec(MotionEffect.KeepAliveForSettlement, MotionEffect.ArmStationaryRegion(7, anchor, 150.0))

    h.geofence.arms.last().callback(false)

    assertEquals(listOf<MotionInput>(MotionInput.StationaryRegionArmed(6, true, anchor), MotionInput.StationaryRegionArmed(7, false, null)), h.runtime.submitted)
    assertTrue(h.geofence.removed.isEmpty())
    assertEquals(StationaryRegionId.make(6), h.executor.activeStationaryRegionId)
    assertEquals(0, h.hub.activeLeaseCount, "settlement lease released on failure")
  }

  @Test
  fun anArmThatNeverAnswersTimesOutAsAFailureAndALateAnswerIsIgnored() {
    h.state = h.state.copy(transitionId = 7)
    h.exec(MotionEffect.ArmStationaryRegion(7, anchor, 150.0))

    h.timer(AndroidMotionEffectExecutor.DEFAULT_ARM_REGION_TIMEOUT_MS).block()
    h.geofence.arms.single().callback(true)

    assertEquals(listOf<MotionInput>(MotionInput.StationaryRegionArmed(7, false, null)), h.runtime.submitted)
  }

  @Test
  fun anArmThatFinishesAfterANewerTransitionStartedRemovesItselfAndReportsNothing() {
    h.state = h.state.copy(transitionId = 7)
    h.exec(MotionEffect.ArmStationaryRegion(7, anchor, 150.0))
    h.state = h.state.copy(transitionId = 8)

    h.geofence.arms.single().callback(true)

    assertTrue(h.runtime.inputs.isEmpty())
    assertEquals(listOf(StationaryRegionId.make(7)), h.geofence.removed)
    assertNull(h.executor.activeStationaryRegionId)
  }

  @Test
  fun removeStationaryRegionRemovesTheActiveOneOnlyWhenItIsOlderThanTheCutoff() {
    h.state = h.state.copy(transitionId = 6)
    h.exec(MotionEffect.ArmStationaryRegion(6, anchor, 150.0))
    h.geofence.arms.single().callback(true)

    h.exec(MotionEffect.RemoveStationaryRegion(ifOwnedBeforeTransitionId = 6))
    assertTrue(h.geofence.removed.isEmpty())
    h.exec(MotionEffect.RemoveStationaryRegion(ifOwnedBeforeTransitionId = 7))
    assertEquals(listOf(StationaryRegionId.make(6)), h.geofence.removed)
    assertNull(h.executor.activeStationaryRegionId)
  }

  @Test
  fun retryStationaryAnchorKeepsAWakeSourceThenAsksForAFixAfterTheDelayIfTheTransitionIsStillCurrent() {
    h.state = h.state.copy(transitionId = 7)
    h.exec(MotionEffect.RetryStationaryAnchor(7, keepWakeSource = true))
    assertEquals(1, h.slc.starts)
    assertEquals(0, h.hub.activeLeaseCount)

    h.timer(AndroidMotionEffectExecutor.DEFAULT_RETRY_ANCHOR_DELAY_MS).block()

    assertEquals(1, h.hub.activeLeaseCount, "a transition fix lease was acquired")
    assertEquals(DesiredAccuracy.HIGH, h.provider.startCalls.last().accuracy)
  }

  @Test
  fun retryStationaryAnchorDoesNothingWhenTheTransitionHasMovedOn() {
    h.state = h.state.copy(transitionId = 7)
    h.exec(MotionEffect.RetryStationaryAnchor(7, keepWakeSource = false))
    h.state = h.state.copy(transitionId = 8)
    h.timer(AndroidMotionEffectExecutor.DEFAULT_RETRY_ANCHOR_DELAY_MS).block()
    assertEquals(0, h.hub.activeLeaseCount)
  }

  // --- Timer effects become saved alarms -------------------------------------------------------------------

  private val timerCases =
    listOf(
      Triple(AlarmKind.STOP_TIMEOUT, { t: Long, d: Long -> MotionEffect.ScheduleStopTimeout(t, d) }, MotionEffect.CancelStopTimer),
      Triple(AlarmKind.MOTION_TRIGGER_DELAY, { t: Long, d: Long -> MotionEffect.ScheduleMotionTriggerDelay(t, d) }, MotionEffect.CancelMotionTriggerDelay),
      Triple(AlarmKind.ELAPSED_LIMIT, { t: Long, d: Long -> MotionEffect.ScheduleElapsedLimit(t, d) }, MotionEffect.CancelElapsedLimit),
    )

  @Test
  fun eachScheduleEffectSchedulesAnAlarmAndSavesKindTokenDeadlineAndBootId() {
    for ((kind, schedule, _) in timerCases) {
      val hh = ExecutorHarness()
      hh.bootId = "boot-9"
      hh.exec(schedule(42, 30_000))
      val deadline = hh.clock.currentMs + 30_000
      assertEquals(FakeAlarmPort.Scheduled(kind, 42, deadline), hh.alarms.last(kind), "$kind alarm")
      assertEquals(SavedAlarm(kind, 42, deadline, "boot-9"), hh.alarmStore.items[kind], "$kind saved")
    }
  }

  @Test
  fun eachCancelEffectCancelsTheAlarmAndDeletesItsSavedCopy() {
    for ((kind, schedule, cancel) in timerCases) {
      val hh = ExecutorHarness()
      hh.exec(schedule(42, 30_000))
      hh.exec(cancel)
      assertEquals(listOf(kind), hh.alarms.cancelled, "$kind cancelled")
      assertTrue(hh.alarmStore.items.isEmpty(), "$kind saved copy deleted")
    }
  }

  @Test
  fun schedulingTheSameKindAgainReplacesTheSavedAlarm() {
    h.exec(MotionEffect.ScheduleStopTimeout(1, 10_000))
    h.exec(MotionEffect.ScheduleStopTimeout(2, 20_000))
    assertEquals(listOf(2L), h.alarmStore.all().map { it.token })
    assertEquals(2, h.alarms.last(AlarmKind.STOP_TIMEOUT)!!.token)
  }

  @Test
  fun aNegativeDelayIsTreatedAsDueNow() {
    h.exec(MotionEffect.ScheduleElapsedLimit(3, -500))
    assertEquals(h.clock.currentMs, h.alarms.last(AlarmKind.ELAPSED_LIMIT)!!.at)
  }

  @Test
  fun theStopDelayEffectSchedulesNoAlarmBecauseItIsIosOnly() {
    h.exec(MotionEffect.ScheduleStopDelay(5, 60_000))
    assertTrue(h.alarms.scheduled.isEmpty())
    assertTrue(h.alarmStore.items.isEmpty())
  }
}
