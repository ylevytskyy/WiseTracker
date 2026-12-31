package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Slice 7.2a: every MotionEffect maps to a port call, or is ignored on Android for a stated reason. */
class AndroidMotionEffectExecutorTest {
  private val h = ExecutorHarness()

  private val anchor = MotionAnchor(10.0, 20.0, 5.0, timestampMs = 1, elapsedRealtimeMs = 1)

  // --- Activity Recognition --------------------------------------------------------------------

  @Test
  fun startMotionRecognitionRegistersActivityRecognition() {
    h.exec(MotionEffect.StartMotionRecognition)
    assertEquals(1, h.ar.registers)
  }

  @Test
  fun startMotionRecognitionWithoutThePermissionRegistersNothingAndLogsOnce() {
    h.ar.hasPermission = false
    h.exec(MotionEffect.StartMotionRecognition)
    h.exec(MotionEffect.StartMotionRecognition)
    assertEquals(0, h.ar.registers)
    assertEquals(listOf("event=activityRecognition state=permissionMissing"), h.diag.lines)
  }

  @Test
  fun startMotionRecognitionIsSkippedWhenMotionActivityUpdatesAreDisabled() {
    val hh = ExecutorHarness(ExecutorHarness.config("activity" to mapOf("disableMotionActivityUpdates" to true)))
    hh.exec(MotionEffect.StartMotionRecognition)
    assertEquals(0, hh.ar.registers)
  }

  @Test
  fun stopMotionRecognitionUnregistersActivityRecognition() {
    h.exec(MotionEffect.StopMotionRecognition)
    assertEquals(1, h.ar.unregisters)
  }

  @Test
  fun ensureDepartureWakeSourcesRegistersActivityRecognitionAndArmsTheStationaryGeofence() {
    h.state = MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7, stationaryAnchor = anchor)
    h.exec(MotionEffect.EnsureDepartureWakeSources)
    assertEquals(1, h.ar.registers)
    assertEquals(StationaryRegionId.make(7), h.geofence.arms.single().id)
  }

  // --- Location leases -------------------------------------------------------------------------

  @Test
  fun startTrackingStreamAcquiresOneContinuousLeaseWithTheConfiguredAccuracyAndDistanceFilter() {
    h.runtime.activeDistance = 25.0
    h.exec(MotionEffect.StartTrackingStream(holdRegularDelivery = false))
    assertEquals(1, h.hub.activeLeaseCount)
    assertTrue(h.executor.isContinuousStreamActive)
    val merged = h.provider.startCalls.last()
    assertEquals(DesiredAccuracy.MEDIUM, merged.accuracy)
    assertEquals(25.0, merged.distanceFilterMeters)
    assertTrue(merged.allowsBackgroundUpdates)
  }

  @Test
  fun aSecondStartTrackingStreamUpdatesTheSameLeaseInsteadOfAcquiringAnother() {
    h.exec(MotionEffect.StartTrackingStream(false))
    h.runtime.activeDistance = 40.0
    h.exec(MotionEffect.StartTrackingStream(false))
    assertEquals(1, h.hub.activeLeaseCount)
    assertEquals(40.0, h.provider.startCalls.last().distanceFilterMeters)
  }

  @Test
  fun startTrackingStreamReleasesTheLowPrecisionAndSettlementLeases() {
    h.exec(MotionEffect.KeepUpdatesAtLowPrecision, MotionEffect.KeepAliveForSettlement)
    assertEquals(2, h.hub.activeLeaseCount)
    h.exec(MotionEffect.StartTrackingStream(false))
    assertEquals(1, h.hub.activeLeaseCount)
    assertFalse(h.executor.isLowPrecisionActive)
  }

  @Test
  fun keepUpdatesAtLowPrecisionSwapsTheContinuousLeaseForALowPrecisionOne() {
    h.exec(MotionEffect.StartTrackingStream(false))
    h.exec(MotionEffect.KeepUpdatesAtLowPrecision)
    assertEquals(1, h.hub.activeLeaseCount)
    assertTrue(h.executor.isLowPrecisionActive)
    assertFalse(h.executor.isContinuousStreamActive)
    assertEquals(DesiredAccuracy.LOW, h.provider.startCalls.last().accuracy)
  }

  @Test
  fun aLowPrecisionFixIsFedToMotionDetectionAsAStreamLocation() {
    h.exec(MotionEffect.KeepUpdatesAtLowPrecision)
    val f = h.fix()
    h.hub.deliverLocations(listOf(f))
    assertEquals(listOf<MotionInput>(MotionInput.StreamLocation(MotionAnchor.from(f))), h.runtime.submitted)
  }

  @Test
  fun aContinuousFixGoesToTheRuntimeTrackingPipeline() {
    h.exec(MotionEffect.StartTrackingStream(false))
    val f = h.fix()
    h.hub.deliverLocations(listOf(f))
    assertEquals(listOf(f), h.runtime.fixes)
  }

  @Test
  fun fixesAreHeldBackWhileRegularDeliveryIsHeldAndFlowAfterReleaseHeldDelivery() {
    h.exec(MotionEffect.StartTrackingStream(holdRegularDelivery = true))
    h.hub.deliverLocations(listOf(h.fix(elapsedMs = 1_000)))
    assertTrue(h.runtime.fixes.isEmpty())
    h.exec(MotionEffect.ReleaseHeldDelivery)
    val f = h.fix(elapsedMs = 2_000, lat = 11.0)
    h.hub.deliverLocations(listOf(f))
    assertEquals(listOf(f), h.runtime.fixes)
  }

  @Test
  fun applyTrackingConfigSwitchesBackFromLowPrecisionToContinuousTracking() {
    h.exec(MotionEffect.KeepUpdatesAtLowPrecision)
    h.exec(MotionEffect.ApplyTrackingConfig)
    assertFalse(h.executor.isLowPrecisionActive)
    assertTrue(h.executor.isContinuousStreamActive)
    assertEquals(1, h.hub.activeLeaseCount)
  }

  @Test
  fun stopTrackingStreamIfNoOtherClientsReleasesEveryMotionLease() {
    h.exec(MotionEffect.StartTrackingStream(false), MotionEffect.KeepAliveForSettlement)
    h.exec(MotionEffect.StopTrackingStreamIfNoOtherClients)
    assertEquals(0, h.hub.activeLeaseCount)
    assertEquals(1, h.provider.stopCount)
    assertFalse(h.executor.isContinuousStreamActive)
  }

  @Test
  fun stopTrackingStreamOnADisabledStateAlsoRemovesTheStationaryRegionAndPendingTimers() {
    h.state = MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7, stationaryAnchor = anchor)
    h.exec(MotionEffect.EnsureStationaryRegionActive)
    h.geofence.arms.single().callback(true)
    h.exec(MotionEffect.RetryStationaryAnchor(7, keepWakeSource = false))
    assertEquals(1, h.timers.scheduled.size)

    h.exec(MotionEffect.StopTrackingStreamIfNoOtherClients, state = MotionState(enabled = false))

    assertEquals(listOf(StationaryRegionId.make(7)), h.geofence.removed)
    assertTrue(h.timers.scheduled.isEmpty(), "retry timer must be cancelled")
    assertEquals(null, h.executor.activeStationaryRegionId)
  }

  // --- Significant location changes --------------------------------------------------------------

  @Test
  fun startTrackingStreamStartsSignificantChangesOnlyWhenStopOnTerminateIsOff() {
    h.exec(MotionEffect.StartTrackingStream(false))
    assertEquals(0, h.slc.starts)
    val off = ExecutorHarness(ExecutorHarness.config("app" to mapOf("stopOnTerminate" to false)))
    off.exec(MotionEffect.StartTrackingStream(false))
    assertEquals(1, off.slc.starts)
  }

  @Test
  fun startSignificantChangesStartsOnceAndStopReleasesItUnlessKeptForTheScheduler() {
    h.exec(MotionEffect.StartSignificantChanges, MotionEffect.StartSignificantChanges)
    assertEquals(1, h.slc.starts)
    h.exec(MotionEffect.StopSignificantChanges(keepForScheduler = true))
    assertEquals(0, h.slc.stops)
    h.exec(MotionEffect.StopSignificantChanges(keepForScheduler = false))
    assertEquals(1, h.slc.stops)
  }

  // --- Ignored effects -----------------------------------------------------------------------------

  @Test
  fun ignoredEffectsNameRealEffectsAndGiveAReason() {
    val real = MotionEffect::class.java.permittedSubclasses.map { it.simpleName }.toSet()
    assertTrue(real.isNotEmpty())
    assertTrue(AndroidMotionEffectExecutor.IGNORED_EFFECTS.keys.all { it in real }, "unknown names in the ignore list")
    assertTrue(AndroidMotionEffectExecutor.IGNORED_EFFECTS.values.all { it.isNotBlank() })
    assertEquals(
      setOf(
        "EmitEnabledChange", "EmitActivityChange", "RecordTransitionFix", "EmitProviderChange",
        "ScheduleStopDelay", "RestoreGeofencesOnly", "StopGeofencesAndResetEntryState",
      ),
      AndroidMotionEffectExecutor.IGNORED_EFFECTS.keys,
    )
  }

  @Test
  fun ignoredEffectsTouchNoPort() {
    h.exec(
      MotionEffect.EmitEnabledChange(true),
      MotionEffect.EmitActivityChange(MotionActivity(MotionActivityType.WALKING)),
      MotionEffect.RecordTransitionFix(anchor, true, 7),
      MotionEffect.EmitProviderChange,
      MotionEffect.ScheduleStopDelay(5, 1000),
      MotionEffect.RestoreGeofencesOnly,
      MotionEffect.StopGeofencesAndResetEntryState,
    )
    assertEquals(0, h.ar.registers + h.ar.unregisters)
    assertTrue(h.geofence.arms.isEmpty() && h.geofence.removed.isEmpty())
    assertTrue(h.alarms.scheduled.isEmpty() && h.alarms.cancelled.isEmpty() && h.alarmStore.items.isEmpty())
    assertTrue(h.timers.scheduled.isEmpty())
    assertEquals(0, h.hub.activeLeaseCount)
    assertEquals(0, h.slc.starts + h.slc.stops)
    assertTrue(h.runtime.inputs.isEmpty())
  }
}
