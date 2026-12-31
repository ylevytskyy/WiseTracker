package wisetracker.core

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Slice 7.2a: reconcile, config and elasticity hooks, watchdog work, restore actions and inbox handling. */
class AndroidExecutorReconcileTest {
  private val anchor = MotionAnchor(10.0, 20.0, 5.0, timestampMs = 1, elapsedRealtimeMs = 1)
  private val stationary =
    MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7, stationaryAnchor = anchor)
  private val moving = MotionState(enabled = true, isMoving = true, phase = MotionPhase.TRACKING, transitionId = 7)

  private fun reconcile(h: ExecutorHarness, state: MotionState): Boolean {
    h.state = state
    return h.executor.reconcile(state, h.runtime.currentConfig)
  }

  // --- reconcile: exactly what the state needs ------------------------------------------------------------

  @Test
  fun reconcilingAStationaryStateRegistersActivityRecognitionTheGeofenceAndTheWatchdogWork() {
    val h = ExecutorHarness()
    assertTrue(reconcile(h, stationary))
    assertEquals(1, h.ar.registers)
    val arm = h.geofence.arms.single()
    assertEquals(StationaryRegionId.make(7), arm.id)
    assertEquals(150.0, arm.radius)
    assertEquals(anchor, arm.anchor)
    assertEquals(1, h.work.enqueues)
    assertEquals(0, h.hub.activeLeaseCount)
    assertEquals(0, h.slc.starts)
  }

  @Test
  fun reconcilingAMovingStateStartsTheStreamActivityRecognitionAndAForegroundServiceRequest() {
    val h = ExecutorHarness()
    reconcile(h, moving)
    h.gateHarness.drain()
    assertEquals(1, h.hub.activeLeaseCount)
    assertTrue(h.executor.isContinuousStreamActive)
    assertEquals(1, h.ar.registers)
    assertEquals(setOf("fgs-7"), h.gateHarness.store.items.keys)
    assertEquals(LaunchSource.LOCATION_UPDATE, h.gateHarness.store.items.getValue("fgs-7").request.source)
    assertTrue(h.geofence.arms.isEmpty())
    assertEquals(0, h.work.enqueues)
    assertEquals(1, h.work.cancels)
    assertNotNull(h.alarmStore.items[AlarmKind.MOVING_WATCHDOG], "moving watchdog armed while tracking")
  }

  @Test
  fun reconcilingAMovingStateWithStopOnTerminateOffAlsoKeepsSignificantChanges() {
    val h = ExecutorHarness(ExecutorHarness.config("app" to mapOf("stopOnTerminate" to false)))
    reconcile(h, moving)
    assertEquals(1, h.slc.starts)
  }

  @Test
  fun reconcilingUnderSignificantChangesOnlyStartsThemWithoutAStreamOrAGeofence() {
    val h = ExecutorHarness(ExecutorHarness.config("geolocation" to mapOf("useSignificantChangesOnly" to true)))
    reconcile(h, stationary)
    assertEquals(1, h.slc.starts)
    assertEquals(0, h.hub.activeLeaseCount)
    assertTrue(h.geofence.arms.isEmpty())
  }

  @Test
  fun reconcilingTwiceReRegistersWithTheSameIdentitiesAndNeverDoublesLeasesOrRequests() {
    val h = ExecutorHarness()
    reconcile(h, stationary)
    h.geofence.arms.last().callback(true)
    reconcile(h, stationary)
    assertEquals(2, h.geofence.arms.size, "a force stop drops registrations, so the geofence is armed again")
    assertEquals(setOf(StationaryRegionId.make(7)), h.geofence.arms.map { it.id }.toSet())

    val m = ExecutorHarness()
    reconcile(m, moving)
    reconcile(m, moving)
    m.gateHarness.drain()
    assertEquals(1, m.hub.activeLeaseCount)
    assertEquals(1, m.gateHarness.store.items.size)
  }

  @Test
  fun reconcilingADisabledStateRemovesEveryOwnedRegistration() {
    val h = ExecutorHarness()
    reconcile(h, stationary)
    h.geofence.arms.last().callback(true)
    h.exec(MotionEffect.StartTrackingStream(false), MotionEffect.ScheduleStopTimeout(1, 5_000))

    assertTrue(reconcile(h, MotionState(enabled = false)))

    assertEquals(0, h.hub.activeLeaseCount)
    assertTrue(h.ar.unregisters >= 1)
    assertEquals(1, h.geofence.removeAllOwned)
    assertTrue(h.alarmStore.items.isEmpty())
    assertEquals(AlarmKind.entries.toSet(), h.alarms.cancelled.toSet())
    assertTrue(h.work.cancels >= 1)
    assertEquals(1, h.slc.stops)
    assertNull(h.executor.activeStationaryRegionId)
  }

  @Test
  fun reconcileReportsFalseWhenActivityRecognitionIsRefusedButTrueWhenOnlyThePermissionIsMissing() {
    val refused = ExecutorHarness()
    refused.ar.registerResult = false
    assertFalse(reconcile(refused, stationary))

    val noPermission = ExecutorHarness()
    noPermission.ar.hasPermission = false
    assertTrue(reconcile(noPermission, stationary))
    assertEquals(1, noPermission.geofence.arms.size, "a missing motion grant never blocks the geofence")
  }

  // --- reconcile: saved alarms ---------------------------------------------------------------------------------

  @Test
  fun aSameBootSavedAlarmIsReArmedWithItsTokenAndDeadline() {
    val h = ExecutorHarness()
    val deadline = h.clock.currentMs + 5_000
    h.alarmStore.save(SavedAlarm(AlarmKind.STOP_TIMEOUT, 9, deadline, "boot-1"))

    reconcile(h, stationary)

    assertEquals(FakeAlarmPort.Scheduled(AlarmKind.STOP_TIMEOUT, 9, deadline), h.alarms.last(AlarmKind.STOP_TIMEOUT))
    assertNotNull(h.alarmStore.items[AlarmKind.STOP_TIMEOUT])
    assertTrue(h.runtime.inputs.isEmpty())
  }

  @Test
  fun anAlarmSavedOnAnotherBootIsDropped() {
    val h = ExecutorHarness()
    h.alarmStore.save(SavedAlarm(AlarmKind.ELAPSED_LIMIT, 9, h.clock.currentMs + 5_000, "boot-0"))

    reconcile(h, stationary)

    assertTrue(h.alarmStore.items.isEmpty())
    assertNull(h.alarms.last(AlarmKind.ELAPSED_LIMIT))
  }

  @Test
  fun anAlarmSavedWhileTheBootIdWasUnknownIsDroppedNotReArmed() {
    val h = ExecutorHarness()
    h.bootId = "0"
    h.alarmStore.save(SavedAlarm(AlarmKind.ELAPSED_LIMIT, 9, h.clock.currentMs + 5_000, "0"))

    reconcile(h, stationary)

    assertNull(h.alarmStore.items[AlarmKind.ELAPSED_LIMIT])
    assertNull(h.alarms.last(AlarmKind.ELAPSED_LIMIT))
  }

  @Test
  fun anOverdueSameBootAlarmFiresAtOnceThroughTheNormalPathAndOnlyOnce() {
    val h = ExecutorHarness()
    h.alarmStore.save(SavedAlarm(AlarmKind.STOP_TIMEOUT, 9, h.clock.currentMs - 1, "boot-1"))

    reconcile(h, stationary)
    reconcile(h, stationary)

    assertEquals(
      listOf<Pair<MotionInput, LaunchSource?>>(MotionInput.StopTimeoutFired(9) to LaunchSource.EXACT_ALARM),
      h.runtime.inputs,
    )
    assertTrue(h.alarmStore.items.isEmpty())
    assertNull(h.alarms.last(AlarmKind.STOP_TIMEOUT))
  }

  @Test
  fun aSavedMovingWatchdogIsReArmedKeepingItsTokenSoItsFireIsNotStale() {
    val h = ExecutorHarness()
    h.alarmStore.save(SavedAlarm(AlarmKind.MOVING_WATCHDOG, 55, h.clock.currentMs + 50_000, "boot-1"))

    reconcile(h, moving)

    assertEquals(55, h.alarms.last(AlarmKind.MOVING_WATCHDOG)!!.token)
    h.clock.currentMs += 50_000
    h.executor.onAlarmFired(AlarmKind.MOVING_WATCHDOG, 55)
    assertEquals(1, h.provider.stopCount, "the saved watchdog fired for real and restarted the quiet stream")
  }

  @Test
  fun reconcilingArmsTheHeartbeatWhenTheConfigWantsOneAndKeepsASavedOne() {
    val config = ExecutorHarness.config("app" to mapOf("heartbeatInterval" to 60))
    val h = ExecutorHarness(config)
    reconcile(h, stationary)
    assertEquals(h.clock.currentMs + 60_000, h.alarmStore.items.getValue(AlarmKind.HEARTBEAT).deadlineElapsedMs)

    val saved = ExecutorHarness(config)
    saved.alarmStore.save(SavedAlarm(AlarmKind.HEARTBEAT, 3, saved.clock.currentMs + 10_000, "boot-1"))
    reconcile(saved, stationary)
    assertEquals(3, saved.alarmStore.items.getValue(AlarmKind.HEARTBEAT).token)
    assertEquals(3, saved.alarms.last(AlarmKind.HEARTBEAT)!!.token)
  }

  // --- Config and elasticity hooks ----------------------------------------------------------------------------

  @Test
  fun anElasticityChangeUpdatesTheContinuousRequestDistanceFilter() {
    val h = ExecutorHarness()
    h.exec(MotionEffect.StartTrackingStream(false))
    h.executor.handleElasticityChanged(40.0)
    assertEquals(40.0, h.provider.startCalls.last().distanceFilterMeters)
    assertEquals(1, h.hub.activeLeaseCount)
  }

  @Test
  fun anElasticityChangeWithNoContinuousStreamStartsNothing() {
    val h = ExecutorHarness()
    h.executor.handleElasticityChanged(40.0)
    assertTrue(h.provider.startCalls.isEmpty())
  }

  @Test
  fun aCommittedConfigReAppliesTheStreamSettings() {
    val h = ExecutorHarness()
    h.exec(MotionEffect.StartTrackingStream(false))
    assertEquals(DesiredAccuracy.MEDIUM, h.provider.startCalls.last().accuracy)
    val result = commit(h, "geolocation" to mapOf("desiredAccuracy" to -1))

    h.executor.handleConfigCommitted(result, result.current)

    assertEquals(DesiredAccuracy.HIGH, h.provider.startCalls.last().accuracy)
    assertEquals(1, h.hub.activeLeaseCount)
  }

  private fun commit(h: ExecutorHarness, vararg groups: Pair<String, Map<String, Any?>>): ConfigCommitResult {
    val result = ConfigNormalizer.commit(h.runtime.currentConfig, mapOf(*groups), reset = false, platform = ConfigPlatform.ANDROID)
    h.runtime.currentConfig = result.current
    return result
  }

  @Test
  fun aCommittedConfigRearmsCancelsOrStartsTheHeartbeatToMatchTheNewInterval() {
    val h = ExecutorHarness(ExecutorHarness.config("app" to mapOf("heartbeatInterval" to 60)))
    h.exec(MotionEffect.StartPreventSuspendAndHeartbeat)

    val longer = commit(h, "app" to mapOf("heartbeatInterval" to 120))
    h.executor.handleConfigCommitted(longer, longer.current)
    assertEquals(h.clock.currentMs + 120_000, h.alarmStore.items.getValue(AlarmKind.HEARTBEAT).deadlineElapsedMs)

    val off = commit(h, "app" to mapOf("heartbeatInterval" to -1))
    h.executor.handleConfigCommitted(off, off.current)
    assertFalse(AlarmKind.HEARTBEAT in h.alarmStore.items)

    val on = commit(h, "app" to mapOf("heartbeatInterval" to 90))
    h.executor.handleConfigCommitted(on, on.current)
    assertEquals(h.clock.currentMs + 90_000, h.alarmStore.items.getValue(AlarmKind.HEARTBEAT).deadlineElapsedMs)
  }

  @Test
  fun aCommittedConfigStartsOrStopsSignificantChangesWhileMovingToMatchStopOnTerminate() {
    val h = ExecutorHarness()
    h.state = moving
    h.exec(MotionEffect.StartTrackingStream(false), state = moving)
    assertEquals(0, h.slc.starts)

    val off = commit(h, "app" to mapOf("stopOnTerminate" to false))
    h.executor.handleConfigCommitted(off, off.current)
    assertEquals(1, h.slc.starts)

    val on = commit(h, "app" to mapOf("stopOnTerminate" to true))
    h.executor.handleConfigCommitted(on, on.current)
    assertEquals(1, h.slc.stops)
  }

  @Test
  fun attachWiresTheRuntimeHooksToTheExecutor() {
    val h = ExecutorHarness()
    h.executor.attach()
    assertNotNull(h.runtime.onMotionEffects)
    assertNotNull(h.runtime.onElasticityChanged)
    assertNotNull(h.runtime.onConfigCommitted)

    h.runtime.onMotionEffects!!.invoke(listOf(MotionEffect.StartMotionRecognition), stationary, h.runtime.currentConfig)
    assertEquals(1, h.ar.registers)
    h.exec(MotionEffect.StartTrackingStream(false))
    h.runtime.onElasticityChanged!!.invoke(55.0)
    assertEquals(55.0, h.provider.startCalls.last().distanceFilterMeters)
  }

  // --- WorkManager stationary watchdog ----------------------------------------------------------------------------

  @Test
  fun theWatchdogWorkIsEnqueuedWhileEnabledAndNotMovingAndCancelledOtherwise() {
    val h = ExecutorHarness()
    h.exec(MotionEffect.StopTrackingStreamIfNoOtherClients, state = stationary)
    h.exec(MotionEffect.StopTrackingStreamIfNoOtherClients, state = stationary)
    assertEquals(1, h.work.enqueues, "enqueued once while the situation does not change")

    h.exec(MotionEffect.StartTrackingStream(false), state = moving)
    assertEquals(1, h.work.cancels)

    h.exec(MotionEffect.StopTrackingStreamIfNoOtherClients, state = stationary)
    assertEquals(2, h.work.enqueues)
    h.exec(MotionEffect.StopTrackingStreamIfNoOtherClients, state = MotionState(enabled = false))
    assertEquals(2, h.work.cancels)
  }

  @Test
  fun theWatchdogWorkReRegistersActivityRecognitionRechecksTheGeofenceAndRetriesLaunchesAsWorker() {
    val h = ExecutorHarness()
    h.state = stationary
    h.gateHarness.visibility.isVisible = true
    h.gateHarness.permissions.canStart = false
    h.gateHarness.gate.request(LaunchRequest("fgs-7", 7, LaunchSource.LOCATION_UPDATE))
    h.gateHarness.drain()
    h.gateHarness.permissions.canStart = true

    h.executor.onStationaryWatchdogWork()
    h.gateHarness.drain()

    assertEquals(1, h.ar.registers)
    assertEquals(StationaryRegionId.make(7), h.geofence.arms.single().id)
    assertEquals(1, h.gateHarness.starter.starts.size, "WORKER retried while the app is visible")
  }

  @Test
  fun theWatchdogWorkDoesNotStartAServiceFromTheBackgroundAndDoesNothingWhenTrackingIsOff() {
    val hidden = ExecutorHarness()
    hidden.state = stationary
    hidden.gateHarness.permissions.canStart = false
    hidden.gateHarness.gate.request(LaunchRequest("fgs-7", 7, LaunchSource.LOCATION_UPDATE))
    hidden.gateHarness.drain()
    hidden.gateHarness.permissions.canStart = true
    hidden.executor.onStationaryWatchdogWork()
    hidden.gateHarness.drain()
    assertEquals(0, hidden.gateHarness.starter.starts.size)

    val off = ExecutorHarness()
    off.state = MotionState(enabled = false)
    off.executor.onStationaryWatchdogWork()
    assertEquals(0, off.ar.registers)
    assertTrue(off.geofence.arms.isEmpty())
  }

  // --- RestoreActions ---------------------------------------------------------------------------------------------------

  @Test
  fun stopTrackingStopsTheRuntime() {
    val h = ExecutorHarness()
    h.executor.stopTracking()
    assertEquals(1, h.runtime.stopCalls)
  }

  @Test
  fun aRebootWithoutStartOnBootStopsAndCleansThenSavesTheBootIdThroughTheRestorePolicy() {
    val h = ExecutorHarness()
    h.state = stationary
    h.exec(MotionEffect.StartTrackingStream(false))
    val saved = mutableListOf<String>()
    val store =
      object : BootIdStore {
        override fun load(): String? = "5"

        override fun save(bootId: String) {
          saved.add(bootId)
        }
      }
    val decision =
      RestorePolicy.decide(
        RestoreInput("5", "6", RestoreEntry.BOOT, startOnBoot = false, stopOnTerminate = false, startedInBackground = true,
          wasForceStopped = false, enabled = true, configUnreadable = false)
      )

    RestorePolicy.apply(decision, "6", wasEnabled = true, actions = h.executor, store = store)

    assertEquals(1, h.runtime.stopCalls)
    assertEquals(0, h.hub.activeLeaseCount)
    assertEquals(1, h.geofence.removeAllOwned)
    assertEquals(listOf("6"), saved)
  }

  @Test
  fun aReconcileRestoreThroughThePolicyReRegistersAndSavesTheBootId() {
    val h = ExecutorHarness()
    h.state = stationary
    val saved = mutableListOf<String>()
    val store =
      object : BootIdStore {
        override fun load(): String? = "5"

        override fun save(bootId: String) {
          saved.add(bootId)
        }
      }
    val decision =
      RestorePolicy.decide(
        RestoreInput("5", "5", RestoreEntry.APP_LAUNCH, startOnBoot = false, stopOnTerminate = true, startedInBackground = false,
          wasForceStopped = false, enabled = true, configUnreadable = false)
      )

    RestorePolicy.apply(decision, "5", wasEnabled = true, actions = h.executor, store = store)

    assertEquals(1, h.ar.registers)
    assertEquals(1, h.geofence.arms.size)
    assertEquals(listOf("5"), saved)
  }

  // --- Inbox entries -------------------------------------------------------------------------------------------------------

  @Test
  fun anActivityTransitionEntryBecomesAnActivityUpdateWithTheActivityTransitionSource() {
    val h = ExecutorHarness()
    h.executor.handleInboxEntry(
      InboxEntry("a", InboxKind.ACTIVITY_TRANSITION, 77, activityType = MotionActivityType.WALKING, activityEnter = true)
    )
    assertEquals(
      listOf<Pair<MotionInput, LaunchSource?>>(
        MotionInput.ActivityUpdate(MotionActivity(MotionActivityType.WALKING, 100, 77)) to LaunchSource.ACTIVITY_TRANSITION
      ),
      h.runtime.inputs,
    )
  }

  @Test
  fun aReplayedGeofenceExitHasNoLocationAndALiveOneKeepsIt() {
    val h = ExecutorHarness()
    val entry = InboxEntry("g", InboxKind.GEOFENCE_EXIT, 5, regionId = StationaryRegionId.make(7))

    h.executor.handleInboxEntry(entry)
    h.executor.handleInboxEntry(entry, liveLocation = anchor)

    assertEquals(
      listOf<Pair<MotionInput, LaunchSource?>>(
        MotionInput.StationaryExit(null, true) to LaunchSource.GEOFENCE,
        MotionInput.StationaryExit(anchor, true) to LaunchSource.GEOFENCE,
      ),
      h.runtime.inputs,
    )
  }

  @Test
  fun aGeofenceExitOfAnOlderRegionIsNotTheCurrentRegion() {
    val h = ExecutorHarness()
    h.state = h.state.copy(transitionId = 8)
    h.exec(MotionEffect.ArmStationaryRegion(8, anchor, 150.0))
    h.geofence.arms.single().callback(true)

    h.executor.handleInboxEntry(InboxEntry("g", InboxKind.GEOFENCE_EXIT, 5, regionId = StationaryRegionId.make(7)))

    assertEquals(MotionInput.StationaryExit(null, false), h.runtime.submitted.last())
  }

  @Test
  fun anAlarmEntryTakesTheAlarmFirePath() {
    val h = ExecutorHarness()
    h.exec(MotionEffect.ScheduleStopTimeout(42, 5_000))
    h.executor.handleInboxEntry(InboxEntry("a", InboxKind.ALARM, 5, alarmKind = AlarmKind.STOP_TIMEOUT, token = 42))
    assertEquals(
      listOf<Pair<MotionInput, LaunchSource?>>(MotionInput.StopTimeoutFired(42) to LaunchSource.EXACT_ALARM),
      h.runtime.inputs,
    )
    assertTrue(h.alarmStore.items.isEmpty())
  }

  @Test
  fun bootAndPackageReplacedEntriesRetryTheSavedLaunchesWithTheirOwnSource() {
    for (kind in listOf(InboxKind.BOOT, InboxKind.PACKAGE_REPLACED)) {
      val h = ExecutorHarness()
      h.gateHarness.permissions.canStart = false
      h.gateHarness.gate.request(LaunchRequest("fgs-7", 7, LaunchSource.LOCATION_UPDATE))
      h.gateHarness.drain()
      h.gateHarness.permissions.canStart = true

      h.executor.handleInboxEntry(InboxEntry("b", kind, 5))
      h.gateHarness.drain()

      assertEquals(1, h.gateHarness.starter.starts.size, "$kind")
      assertTrue(h.runtime.inputs.isEmpty())
    }
  }

  @Test
  fun aWorkerEntryRunsTheWatchdogWork() {
    val h = ExecutorHarness()
    h.state = stationary
    h.executor.handleInboxEntry(InboxEntry("w", InboxKind.WORKER, 5))
    assertEquals(1, h.ar.registers)
  }

  @Test
  fun replayingTheInboxFeedsTheExecutorInReceiveOrder() {
    val h = ExecutorHarness()
    val store =
      object : InboxStore {
        val items =
          mutableListOf(
            InboxEntry("late", InboxKind.ACTIVITY_TRANSITION, 30, activityType = MotionActivityType.RUNNING, activityEnter = true),
            InboxEntry("early", InboxKind.ACTIVITY_TRANSITION, 10, activityType = MotionActivityType.WALKING, activityEnter = true),
          )

        override fun append(entry: InboxEntry) {
          items.add(entry)
        }

        override fun delete(id: String) {
          items.removeAll { it.id == id }
        }

        override fun all(): List<InboxEntry> = items.toList()
      }

    DurableInbox(store).replay { h.executor.handleInboxEntry(it) }

    assertEquals(
      listOf(MotionActivityType.WALKING, MotionActivityType.RUNNING),
      h.runtime.submitted.map { (it as MotionInput.ActivityUpdate).activity.type },
    )
    assertTrue(store.items.isEmpty())
  }

  // --- With the real runtime -----------------------------------------------------------------------------------------------------

  @Test
  fun aRealRuntimeInputSubmittedWithAWakeSourceReachesTheGateWithThatSource() {
    val h = ExecutorHarness()
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val executor =
        AndroidMotionEffectExecutor(
          runtime, h.hub, h.ar, h.geofence, h.alarms, h.alarmStore, h.work, h.slc, h.gateHarness.gate,
          h.gateHarness.visibility, h.clock, { "boot-1" }, h.timers,
        )
      executor.attach()
      runtime.start().get(2, TimeUnit.SECONDS)

      runtime.submitMotionInput(MotionInput.ChangePace(true), LaunchSource.GEOFENCE).get(2, TimeUnit.SECONDS)
      h.gateHarness.drain()

      val tid = runtime.currentMotionState.transitionId
      assertEquals(LaunchSource.GEOFENCE, h.gateHarness.store.items.getValue("fgs-$tid").request.source)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aRealRuntimeElasticityChangeUpdatesTheContinuousRequest() {
    val h = ExecutorHarness()
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val executor =
        AndroidMotionEffectExecutor(
          runtime, h.hub, h.ar, h.geofence, h.alarms, h.alarmStore, h.work, h.slc, h.gateHarness.gate,
          h.gateHarness.visibility, h.clock, { "boot-1" }, h.timers,
        )
      executor.attach()
      runtime.start().get(2, TimeUnit.SECONDS)
      runtime.changePace(true).get(2, TimeUnit.SECONDS)
      runtime.submitMotionInput(MotionInput.ForegroundReady(runtime.currentMotionState.transitionId)).get(2, TimeUnit.SECONDS)
      // The transition fix answers, and the reducer then enters Tracking and starts the stream.
      h.hub.deliverLocations(listOf(h.fix(accuracy = 10.0)))
      runtime.getState().get(2, TimeUnit.SECONDS)
      assertTrue(executor.isContinuousStreamActive, "phase: ${runtime.currentMotionState.phase}")
      assertEquals(10.0, h.provider.startCalls.last().distanceFilterMeters)

      runtime
        .processTrackingFix(
          LocationFix(latitude = 37.0, longitude = -122.0, accuracy = 8.0, speed = 12.0, timestampMs = 1_700_000_001_000L, elapsedRealtimeMs = 1_000L)
        )
        .get(2, TimeUnit.SECONDS)

      assertEquals(30.0, h.provider.startCalls.last().distanceFilterMeters)
    } finally {
      runtime.close()
    }
  }

  // --- Review fixes: heartbeat only while stationary at 60 s or more, and an honest geofence answer ---------

  private val heartbeat60 = ExecutorHarness.config("app" to mapOf("heartbeatInterval" to 60))

  @Test
  fun reconcilingAMovingStateArmsNoHeartbeat() {
    val h = ExecutorHarness(heartbeat60)
    reconcile(h, moving)
    assertFalse(AlarmKind.HEARTBEAT in h.alarmStore.items)
    assertTrue(h.alarms.scheduled.none { it.kind == AlarmKind.HEARTBEAT })
  }

  @Test
  fun reconcilingWithAnIntervalUnderSixtySecondsArmsNoHeartbeat() {
    val h = ExecutorHarness(ExecutorHarness.config("app" to mapOf("heartbeatInterval" to 30)))
    reconcile(h, stationary)
    assertFalse(AlarmKind.HEARTBEAT in h.alarmStore.items)
  }

  @Test
  fun reconcilingDropsASavedHeartbeatWhileMoving() {
    val h = ExecutorHarness(heartbeat60)
    h.alarmStore.save(SavedAlarm(AlarmKind.HEARTBEAT, 3, h.clock.currentMs + 10_000, "boot-1"))
    reconcile(h, moving)
    assertFalse(AlarmKind.HEARTBEAT in h.alarmStore.items)
    assertTrue(h.alarms.scheduled.none { it.kind == AlarmKind.HEARTBEAT })
  }

  @Test
  fun aCommittedConfigWhileMovingArmsNoHeartbeat() {
    val h = ExecutorHarness()
    h.state = moving
    val result = commit(h, "app" to mapOf("heartbeatInterval" to 90))
    h.executor.handleConfigCommitted(result, result.current)
    assertFalse(AlarmKind.HEARTBEAT in h.alarmStore.items)
  }

  @Test
  fun aCommittedIntervalUnderSixtySecondsCancelsTheHeartbeat() {
    val h = ExecutorHarness(heartbeat60)
    h.exec(MotionEffect.StartPreventSuspendAndHeartbeat)
    val result = commit(h, "app" to mapOf("heartbeatInterval" to 30))
    h.executor.handleConfigCommitted(result, result.current)
    assertFalse(AlarmKind.HEARTBEAT in h.alarmStore.items)
  }

  @Test
  fun reconcileIsNotAcceptedWhenTheOsRefusesTheStationaryGeofence() {
    val h = ExecutorHarness(geofenceAckTimeoutMs = 1_000)
    h.geofence.autoResult = false
    assertFalse(reconcile(h, stationary))
  }

  @Test
  fun reconcileIsAcceptedWhenTheOsConfirmsTheStationaryGeofence() {
    val h = ExecutorHarness(geofenceAckTimeoutMs = 1_000)
    h.geofence.autoResult = true
    assertTrue(reconcile(h, stationary))
    assertEquals(StationaryRegionId.make(7), h.executor.activeStationaryRegionId)
  }

  @Test
  fun reconcileIsNotAcceptedWhenTheOsNeverAnswersTheGeofenceInTime() {
    val h = ExecutorHarness(geofenceAckTimeoutMs = 50)
    assertFalse(reconcile(h, stationary))
  }

  @Test
  fun reconcileWithNoAnchorToArmNeedsNoGeofenceAnswer() {
    val h = ExecutorHarness(geofenceAckTimeoutMs = 50)
    assertTrue(reconcile(h, MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7)))
  }
}
