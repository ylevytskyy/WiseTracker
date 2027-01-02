package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServiceStartDecisionTest {
  @Test
  fun aStartWithoutAnIntentIsASystemRestartAndRestoresWithTheServiceRestartReason() {
    val plan = ServiceStartDecision.decide(intentIsNull = true, journeyWantsService = false, runtimeWantsService = true)
    assertEquals(EntryReason.SERVICE_RESTART, plan.restoreReason)
  }

  @Test
  fun aStartWithAnIntentInAProcessThatHasNotRestoredYetRestoresWithTheServiceRestartReason() {
    val plan =
      ServiceStartDecision.decide(
        intentIsNull = false, journeyWantsService = false, runtimeWantsService = true, runtimeRestored = false,
      )
    assertEquals(EntryReason.SERVICE_RESTART, plan.restoreReason)
  }

  @Test
  fun aStartWithAnIntentRestoresNothing() {
    val plan = ServiceStartDecision.decide(intentIsNull = false, journeyWantsService = true, runtimeWantsService = true)
    assertNull(plan.restoreReason)
  }

  @Test
  fun theServiceIsStickyOnlyWhileTheRuntimeWantsIt() {
    assertTrue(ServiceStartDecision.decide(false, journeyWantsService = false, runtimeWantsService = true).sticky)
    assertTrue(ServiceStartDecision.decide(false, journeyWantsService = true, runtimeWantsService = true).sticky)
    assertFalse(ServiceStartDecision.decide(false, journeyWantsService = true, runtimeWantsService = false).sticky)
    assertFalse(ServiceStartDecision.decide(false, journeyWantsService = false, runtimeWantsService = false).sticky)
  }

  @Test
  fun theRuntimeWantsTheServiceWhileMovingAndWhileStationaryOnlyWhenTheNotificationIsSticky() {
    fun state(phase: MotionPhase, enabled: Boolean = true, mode: TrackingMode = TrackingMode.LOCATION) =
      MotionState(enabled = enabled, phase = phase, trackingMode = mode)
    for (phase in listOf(MotionPhase.STARTING, MotionPhase.TRACKING, MotionPhase.STOP_DELAY, MotionPhase.STOP_PENDING)) {
      assertTrue(ServiceStartDecision.runtimeWantsService(state(phase), notificationSticky = false), phase.name)
    }
    assertFalse(ServiceStartDecision.runtimeWantsService(state(MotionPhase.STATIONARY), notificationSticky = false))
    assertTrue(ServiceStartDecision.runtimeWantsService(state(MotionPhase.STATIONARY), notificationSticky = true))
    assertFalse(ServiceStartDecision.runtimeWantsService(state(MotionPhase.DISABLED, enabled = false), notificationSticky = true))
    assertFalse(
      ServiceStartDecision.runtimeWantsService(state(MotionPhase.GEOFENCES_ONLY, mode = TrackingMode.GEOFENCES), true)
    )
  }

  @Test
  fun aLaunchIsNeededWhileStartingItsOwnTransitionEvenWhenTheServiceAlreadyRuns() {
    val starting = MotionState(enabled = true, isMoving = true, phase = MotionPhase.STARTING, transitionId = 7)
    assertTrue(ServiceStartDecision.launchStillNeeded(starting, 7, notificationSticky = false, geofenceHighAccuracy = false, serviceRunning = true))
    assertFalse(ServiceStartDecision.launchStillNeeded(starting, 6, notificationSticky = false, geofenceHighAccuracy = false, serviceRunning = false))
  }

  @Test
  fun aLaunchIsNeededAfterARestartWhileMovingOnlyWhenTheServiceIsNotRunning() {
    // An app update or a killed process leaves the state moving with no service: the trip must go on.
    for (phase in listOf(MotionPhase.TRACKING, MotionPhase.STOP_DELAY, MotionPhase.STOP_PENDING)) {
      val moving = MotionState(enabled = true, isMoving = true, phase = phase, transitionId = 7)
      assertTrue(ServiceStartDecision.launchStillNeeded(moving, 7, false, false, serviceRunning = false), phase.name)
      assertFalse(ServiceStartDecision.launchStillNeeded(moving, 7, false, false, serviceRunning = true), phase.name)
      assertFalse(ServiceStartDecision.launchStillNeeded(moving, 6, false, false, serviceRunning = false), phase.name)
      assertFalse(ServiceStartDecision.launchStillNeeded(moving.copy(enabled = false), 7, false, false, serviceRunning = false), phase.name)
    }
    val stationary = MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7)
    assertFalse(ServiceStartDecision.launchStillNeeded(stationary, 7, notificationSticky = false, geofenceHighAccuracy = false, serviceRunning = false))
    assertTrue(ServiceStartDecision.launchStillNeeded(stationary, 7, notificationSticky = true, geofenceHighAccuracy = false, serviceRunning = false))
    assertFalse(ServiceStartDecision.launchStillNeeded(stationary, 7, notificationSticky = true, geofenceHighAccuracy = false, serviceRunning = true))
  }

  @Test
  fun aGeofencesOnlyRuntimeWantsTheServiceOnlyWithHighAccuracy() {
    val geofences = MotionState(enabled = true, phase = MotionPhase.GEOFENCES_ONLY, trackingMode = TrackingMode.GEOFENCES)
    assertTrue(ServiceStartDecision.runtimeWantsService(geofences, notificationSticky = false, geofenceHighAccuracy = true))
    assertFalse(ServiceStartDecision.runtimeWantsService(geofences, notificationSticky = true, geofenceHighAccuracy = false))
  }

  @Test
  fun highAccuracyChangesNothingWhileDisabledOrInLocationMode() {
    val disabled = MotionState(enabled = false, phase = MotionPhase.DISABLED, trackingMode = TrackingMode.GEOFENCES)
    assertFalse(ServiceStartDecision.runtimeWantsService(disabled, notificationSticky = true, geofenceHighAccuracy = true))
    val stationary = MotionState(enabled = true, phase = MotionPhase.STATIONARY, trackingMode = TrackingMode.LOCATION)
    assertFalse(ServiceStartDecision.runtimeWantsService(stationary, notificationSticky = false, geofenceHighAccuracy = true))
  }

  @Test
  fun theServiceStopsItselfOnlyWhenNeitherTheJourneyNorTheRuntimeWantsIt() {
    assertTrue(ServiceStartDecision.decide(false, journeyWantsService = false, runtimeWantsService = false).stopSelf)
    assertFalse(ServiceStartDecision.decide(false, journeyWantsService = true, runtimeWantsService = false).stopSelf)
    assertFalse(ServiceStartDecision.decide(true, journeyWantsService = false, runtimeWantsService = true).stopSelf)
  }
}
