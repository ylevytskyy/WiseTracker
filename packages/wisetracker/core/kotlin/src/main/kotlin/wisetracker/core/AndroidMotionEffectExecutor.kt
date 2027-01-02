package wisetracker.core

/**
 * Executes motion effects on Android: leases on [LocationHub], Activity Recognition, the stationary
 * geofence, one-shot alarms with a saved copy, the WorkManager watchdog, significant location changes
 * and the foreground-service launch gate (Slice 7.2, Decisions 3-16). Mirrors the iOS executor.
 *
 * Thread-safe: effects arrive on the runtime queue, alarms and inbox replays on receiver threads,
 * timeouts on the timer thread.
 */
class AndroidMotionEffectExecutor(
  private val runtime: MotionRuntime,
  private val locationHub: LocationHub,
  private val activityRecognition: ActivityRecognitionPort,
  private val geofence: StationaryGeofencePort,
  private val alarms: AlarmPort,
  private val alarmStore: AlarmStore,
  private val watchdogWork: StationaryWatchdogPort,
  private val slc: SlcPort,
  private val gate: FgsLaunchGate,
  private val visibility: AppVisibility,
  private val clock: ProtectedClock,
  private val bootIdProvider: () -> String,
  private val timerScheduler: LocationTimerScheduler,
  private val diag: DiagSink? = null,
  private val transitionFixTimeoutMs: Long = DEFAULT_TRANSITION_FIX_TIMEOUT_MS,
  private val retryAnchorDelayMs: Long = DEFAULT_RETRY_ANCHOR_DELAY_MS,
  private val armRegionTimeoutMs: Long = DEFAULT_ARM_REGION_TIMEOUT_MS,
  /** How long [reconcile] waits for the OS to confirm the geofence it armed; zero or less does not wait. */
  private val geofenceAckTimeoutMs: Long = DEFAULT_GEOFENCE_ACK_TIMEOUT_MS,
  /** The phone's own step and motion sensors; null leaves only the Play services wake sources. */
  private val departure: DepartureSensorPort? = null,
  private val wallClockMs: () -> Long = System::currentTimeMillis,
) : RestoreActions {
  private val lock = Any()

  @Volatile var activeStationaryRegionId: String? = null
    private set
  @Volatile var activeStationaryTransitionId: Long? = null
    private set
  @Volatile var isHoldingRegularDelivery: Boolean = false
    private set
  @Volatile var isLowPrecisionActive: Boolean = false
    private set
  @Volatile var isContinuousStreamActive: Boolean = false
    private set
  @Volatile var isSlcActive: Boolean = false
    private set

  private var trackingLeaseId: String? = null
  private var lowPrecisionLeaseId: String? = null
  private var settlementLeaseId: String? = null
  private var transitionFix: Cancellable? = null
  private var exitVerifyFix: Cancellable? = null
  private var retryAnchorTimer: CancellableTimer? = null
  private var armRegionTimer: CancellableTimer? = null
  private var arPermissionLogged = false
  private var watchdogWorkQueued: Boolean? = null

  // Moving watchdog and heartbeat bookkeeping (Decisions 6 and 7).
  private var movingWatchdogToken: Long? = null
  private var watchdogArmedAtMs = 0L
  private var lastFixArrivalMs: Long? = null
  private var lastAcceptedFixAtMs: Long? = null
  private var prevAcceptedFixAtMs: Long? = null

  // Departure by the phone's own sensors.
  private val stepDeparture = StepDeparture()
  private var countingSteps = false
  private var departureToken: Long? = null
  private var departurePhase: MotionPhase? = null
  private var phaseSinceMs = 0L
  private var stepsAtLastWalk: Long? = null
  private var lastWalkAtMs: Long? = null
  /** In memory only, like every position here. */
  private var progressPlace: LocationFix? = null
  private var lastProgressAtMs: Long? = null
  private var lastExitCheckAtMs: Long? = null
  private var lastSignificantMotionAtMs: Long? = null
  /** Whether the step counter has answered since the last timed check asked it. */
  private var stepsReported = true
  private val tokenCounter = java.util.concurrent.atomic.AtomicLong(clock.nowMs())

  /**
   * The distance filter the runtime reports. Read before taking [lock] on every entry point, never
   * inside it: off the runtime queue the read waits for the queue, and the queue may be waiting for the lock.
   */
  @Volatile private var distanceFilter: Double = 10.0

  /** Installs the runtime hooks (effects, elasticity, config commits). */
  fun attach() {
    runtime.onMotionEffects = { effects, state, config -> execute(effects, state, config) }
    runtime.onElasticityChanged = { handleElasticityChanged(it) }
    runtime.onConfigCommitted = { result, config -> handleConfigCommitted(result, config) }
  }

  fun execute(effects: List<MotionEffect>, motionState: MotionState, config: NormalizedConfig) {
    refreshDistanceFilter()
    synchronized(lock) {
      for (effect in effects) executeOne(effect, motionState, config)
      syncMovingWatchdog(motionState)
      syncWatchdogWork(motionState, force = false)
      syncDepartureWatch(motionState, config)
    }
  }

  /** A one-shot alarm fired for [kind] with the token it was scheduled with. */
  fun onAlarmFired(kind: AlarmKind, token: Long) {
    refreshDistanceFilter()
    val source = if (alarms.canScheduleExact) LaunchSource.EXACT_ALARM else LaunchSource.INEXACT_ALARM
    val input: MotionInput? =
      synchronized(lock) {
        when (kind) {
          AlarmKind.HEARTBEAT -> {
            onHeartbeatFired(token)
            null
          }
          AlarmKind.MOVING_WATCHDOG -> onMovingWatchdogFired(token)
          AlarmKind.DEPARTURE_CHECK -> onDepartureCheckFired(token)
          AlarmKind.STOP_TIMEOUT,
          AlarmKind.MOTION_TRIGGER_DELAY,
          AlarmKind.ELAPSED_LIMIT -> {
            // A newer alarm of the same kind may already be saved; only this one's copy goes.
            if (savedAlarm(kind)?.token == token) alarmStore.delete(kind)
            when (kind) {
              AlarmKind.STOP_TIMEOUT -> MotionInput.StopTimeoutFired(token)
              AlarmKind.MOTION_TRIGGER_DELAY -> MotionInput.MotionTriggerDelayFired(token)
              else -> MotionInput.ElapsedLimitFired(token)
            }
          }
        }
      }
    wake(source, input)
  }

  /**
   * Submits [input] with the wake [source] it arrived on, then retries the saved foreground-service
   * launches with that source (the gate itself refuses a source that may not start one).
   */
  private fun wake(source: LaunchSource, input: MotionInput?) {
    if (input == null) {
      gate.retryPending(source)
      return
    }
    runtime.submitMotionInput(input, source).whenComplete { _, _ -> gate.retryPending(source) }
  }

  private fun refreshDistanceFilter() {
    distanceFilter = runtime.activeDistanceFilterMeters()
  }

  private fun nextToken(): Long = tokenCounter.incrementAndGet()

  private fun savedAlarm(kind: AlarmKind): SavedAlarm? = alarmStore.all().firstOrNull { it.kind == kind }

  /** Processes one inbox entry (live or replayed); [liveLocation] exists only on the live path. */
  fun handleInboxEntry(entry: InboxEntry, liveLocation: MotionAnchor? = null) {
    val source = InboxMapping.launchSource(entry, alarms.canScheduleExact)
    when (entry.kind) {
      InboxKind.ALARM -> {
        val kind = entry.alarmKind
        val token = entry.token
        if (kind != null && token != null) onAlarmFired(kind, token) else wake(source, null)
      }
      InboxKind.ACTIVITY_TRANSITION ->
        wake(source, InboxMapping.toMotionInput(entry, activeStationaryRegionId, liveLocation))
      InboxKind.GEOFENCE_EXIT -> {
        val input = InboxMapping.toMotionInput(entry, activeStationaryRegionId, liveLocation)
        if (input is MotionInput.StationaryExit) {
          val lastFix = if (input.location == null) "none" else "used"
          EngineLog.info("region") { "exit event current=${input.isCurrentRegion} lastFix=$lastFix" }
        }
        wake(source, input)
      }
      InboxKind.BOOT,
      InboxKind.PACKAGE_REPLACED -> wake(source, null)
      InboxKind.WORKER -> onStationaryWatchdogWork()
    }
  }

  /** The WorkManager watchdog ran: re-register Activity Recognition and re-check the geofence. */
  fun onStationaryWatchdogWork() {
    refreshDistanceFilter()
    synchronized(lock) {
      val state = runtime.currentMotionState
      if (state.enabled && !state.isMoving) {
        if (!motionUpdatesDisabled(runtime.currentConfig)) startMotionRecognition()
        ensureStationaryRegionActive(state, force = true)
      }
      syncDepartureWatch(state, runtime.currentConfig)
    }
    wake(LaunchSource.WORKER, null)
  }

  /** Re-applies stream, significant-change and heartbeat settings after a commit that changed keys. */
  fun handleConfigCommitted(result: ConfigCommitResult, config: NormalizedConfig) {
    refreshDistanceFilter()
    synchronized(lock) {
      val state = runtime.currentMotionState
      val motionCfg = MotionConfig.from(config, startMoving = false)
      if (isContinuousStreamActive) startOrUpdateContinuousStream(isHoldingRegularDelivery, config)
      if (state.enabled && state.trackingMode == TrackingMode.LOCATION && !motionCfg.useSignificantChangesOnly) {
        if (state.isMoving && !configBool(config, "app.stopOnTerminate", true)) startSlcIfNeeded() else stopSlc()
      }
      if (!heartbeatWanted(state, config)) {
        cancelAlarm(AlarmKind.HEARTBEAT)
      } else {
        armHeartbeat(state, config, force = "app.heartbeatInterval" in result.changedKeys)
      }
      syncWatchdogWork(state, force = false)
      syncDepartureWatch(state, config)
      keepServiceWhileStill(state, config)
    }
  }

  /** The elasticity tracker changed the effective distance filter: update the continuous request. */
  fun handleElasticityChanged(distanceFilterMeters: Double) {
    distanceFilter = distanceFilterMeters
    synchronized(lock) {
      if (isContinuousStreamActive) {
        startOrUpdateContinuousStream(isHoldingRegularDelivery, runtime.currentConfig, distanceFilterMeters)
      }
    }
  }

  /**
   * Re-registers everything [state] needs after a launch, a boot or a force stop (all idempotent: the
   * same identities replace the old ones). Returns false when a registration was refused; a missing
   * Activity Recognition grant is not a refusal.
   */
  fun reconcile(state: MotionState, config: NormalizedConfig): Boolean {
    refreshDistanceFilter()
    val overdue = mutableListOf<SavedAlarm>()
    val geofenceAcks = mutableListOf<java.util.concurrent.CompletableFuture<Boolean>>()
    val registrationAcks = mutableListOf<java.util.concurrent.CompletableFuture<Boolean>>()
    var accepted = synchronized(lock) { reconcileLocked(state, config, overdue, geofenceAcks, registrationAcks) }
    // Overdue alarms fire at once through the normal path, outside the lock.
    for (alarm in overdue) onAlarmFired(alarm.kind, alarm.token)
    // The OS answers the geofence on its own thread, which takes the lock: wait for it out here.
    if (geofenceAckTimeoutMs > 0) {
      for (ack in geofenceAcks + registrationAcks) {
        val confirmed =
          try {
            ack.get(geofenceAckTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
          } catch (_: Exception) {
            false
          }
        if (!confirmed) accepted = false
      }
    }
    else {
      // Waiting is off (tests): only an answer already in counts.
      if (registrationAcks.any { it.isDone && it.getNow(true) == false }) accepted = false
    }
    return accepted
  }

  override fun reconcile(): Boolean = reconcile(runtime.currentMotionState, runtime.currentConfig)

  override fun stopTracking() {
    try {
      runtime.stop().get(STOP_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
    } catch (_: Exception) {
      diag?.log("event=restore action=stopFailed")
    }
  }

  override fun removeOwnedRegistrations() {
    synchronized(lock) { removeOwnedLocked() }
  }

  /** Every registration this library owns, gone: used when tracking is over or was never wanted. */
  private fun removeOwnedLocked() {
    releaseAllMotionLeases()
    cancelAllTimers()
    activityRecognition.unregister()
    geofence.removeAllOwned()
    activeStationaryRegionId = null
    activeStationaryTransitionId = null
    for (kind in AlarmKind.entries) cancelAlarm(kind)
    movingWatchdogToken = null
    departureToken = null
    stopDepartureSensors()
    watchdogWork.cancel()
    watchdogWorkQueued = false
    // Unconditional: after a process restart this executor does not know what the OS still holds.
    slc.stop()
    isSlcActive = false
    locationHub.dropUnownedStream()
  }

  private fun reconcileLocked(
    state: MotionState,
    config: NormalizedConfig,
    overdue: MutableList<SavedAlarm>,
    geofenceAcks: MutableList<java.util.concurrent.CompletableFuture<Boolean>>,
    registrationAcks: MutableList<java.util.concurrent.CompletableFuture<Boolean>>,
  ): Boolean {
    if (!state.enabled) {
      removeOwnedLocked()
      return true
    }
    var accepted = true
    val motionCfg = MotionConfig.from(config, startMoving = false)
    val boot = bootIdProvider()

    // Saved alarms: same boot re-armed (overdue ones fire at once), other boots dropped.
    for (saved in alarmStore.all()) {
      val wanted =
        when (saved.kind) {
          AlarmKind.MOVING_WATCHDOG -> isTracking(state)
          AlarmKind.HEARTBEAT -> heartbeatWanted(state, config)
          AlarmKind.DEPARTURE_CHECK -> departureWanted(state, config) && !state.isMoving
          else -> true
        }
      when {
        !sameBoot(saved.bootId, boot) || !wanted -> alarmStore.delete(saved.kind)
        saved.deadlineElapsedMs <= clock.nowMs() -> overdue.add(saved)
        else -> alarms.schedule(saved.kind, saved.token, saved.deadlineElapsedMs)
      }
    }

    if (state.trackingMode == TrackingMode.LOCATION) {
      if (motionCfg.useSignificantChangesOnly) {
        releaseAllMotionLeases()
        startSlcIfNeeded()
      } else if (state.isMoving) {
        startOrUpdateContinuousStream(false, config)
        if (!configBool(config, "app.stopOnTerminate", true)) startSlcIfNeeded() else stopSlc()
        if (!motionUpdatesDisabled(config)) startMotionRecognition(registrationAcks)
        gate.request(LaunchRequest("fgs-${state.transitionId}", state.transitionId, resolveLaunchSource()))
      } else {
        releaseContinuousLease()
        releaseLowPrecisionLease()
        if (!motionUpdatesDisabled(config)) startMotionRecognition(registrationAcks)
        ensureStationaryRegionActive(state, force = true, acks = geofenceAcks)
        keepServiceWhileStill(state, config)
      }
    }

    armHeartbeat(state, config, force = false)
    val savedWatchdog = savedAlarm(AlarmKind.MOVING_WATCHDOG)
    if (isTracking(state) && savedWatchdog != null && sameBoot(savedWatchdog.bootId, boot)) {
      movingWatchdogToken = savedWatchdog.token
      watchdogArmedAtMs = clock.nowMs()
    } else {
      movingWatchdogToken = null
      syncMovingWatchdog(state)
    }
    syncWatchdogWork(state, force = true)
    departureToken = savedAlarm(AlarmKind.DEPARTURE_CHECK)?.token
    syncDepartureWatch(state, config)
    return accepted
  }

  /** An unknown boot id (blank or "0") never matches: an alarm saved under it cannot be trusted as this boot's. */
  private fun sameBoot(saved: String, current: String) = RestorePolicy.isUsable(current) && saved == current

  /** The WorkManager watchdog runs while tracking is on and the device is not moving. */
  private fun syncWatchdogWork(state: MotionState, force: Boolean) {
    val wanted = state.enabled && !state.isMoving
    if (!force && watchdogWorkQueued == wanted) return
    watchdogWorkQueued = wanted
    if (wanted) watchdogWork.enqueue() else watchdogWork.cancel()
  }

  // --- Effects ---------------------------------------------------------------------------------

  private fun executeOne(effect: MotionEffect, motionState: MotionState, config: NormalizedConfig) {
    when (effect) {
      // The runtime handles these itself before it reports effects.
      is MotionEffect.EmitEnabledChange,
      is MotionEffect.EmitActivityChange,
      is MotionEffect.RecordTransitionFix,
      is MotionEffect.EmitProviderChange -> Unit

      // iOS-only: Android has no separate stop-delay timer; the reducer's stop timeout covers it.
      is MotionEffect.ScheduleStopDelay -> Unit

      // Geofence reconciler arrives in Milestone 10.
      is MotionEffect.RestoreGeofencesOnly,
      is MotionEffect.StopGeofencesAndResetEntryState -> Unit

      is MotionEffect.StartMotionRecognition -> if (!motionUpdatesDisabled(config)) startMotionRecognition()
      is MotionEffect.StopMotionRecognition -> activityRecognition.unregister()

      is MotionEffect.StartTrackingStream -> {
        releaseLowPrecisionLease()
        releaseSettlementLease()
        startOrUpdateContinuousStream(effect.holdRegularDelivery, config)
        // Keep significant changes while moving so an OS kill is survived when stopOnTerminate is off.
        if (!configBool(config, "app.stopOnTerminate", true)) startSlcIfNeeded()
      }
      is MotionEffect.ReleaseHeldDelivery -> isHoldingRegularDelivery = false
      is MotionEffect.ApplyTrackingConfig -> {
        // When the stop timeout is cancelled, go from low precision back to continuous tracking at once.
        if (isLowPrecisionActive || motionState.phase == MotionPhase.TRACKING) {
          releaseLowPrecisionLease()
          startOrUpdateContinuousStream(false, config)
        } else if (isContinuousStreamActive) {
          startOrUpdateContinuousStream(isHoldingRegularDelivery, config)
        }
      }
      is MotionEffect.KeepUpdatesAtLowPrecision -> {
        releaseContinuousLease()
        acquireLowPrecisionLease()
      }
      is MotionEffect.KeepAliveForSettlement -> acquireSettlementLease()
      is MotionEffect.StopTrackingStreamIfNoOtherClients -> {
        releaseAllMotionLeases()
        if (!motionState.enabled) {
          cancelAllTimers()
          removeActiveStationaryRegionIfPresent()
        }
      }

      is MotionEffect.RequestTransitionFix -> requestSingleFix(effect.transitionId, isExitVerification = false)
      is MotionEffect.CancelTransitionFix -> cancelTransitionFix()
      is MotionEffect.RequestExitVerificationFix -> requestSingleFix(effect.transitionId, isExitVerification = true)
      is MotionEffect.ArmStationaryRegion -> armStationaryRegionGuarded(effect.transitionId, effect.anchor, effect.radiusMeters)
      is MotionEffect.RemoveStationaryRegion -> {
        val activeId = activeStationaryRegionId
        val activeTid = activeStationaryTransitionId
        if (activeId != null && activeTid != null && activeTid < effect.ifOwnedBeforeTransitionId) {
          geofence.remove(activeId)
          activeStationaryRegionId = null
          activeStationaryTransitionId = null
        }
      }
      is MotionEffect.EnsureStationaryRegionActive -> ensureStationaryRegionActive(motionState)
      is MotionEffect.RetryStationaryAnchor -> {
        if (effect.keepWakeSource) startSlcIfNeeded()
        retryAnchorTimer?.cancel()
        retryAnchorTimer =
          timerScheduler.schedule(retryAnchorDelayMs) {
            synchronized(lock) {
              retryAnchorTimer = null
              val now = runtime.currentMotionState
              if (now.transitionId == effect.transitionId && now.enabled) {
                requestSingleFix(effect.transitionId, isExitVerification = false)
              }
            }
          }
      }

      is MotionEffect.ScheduleStopTimeout -> scheduleAlarm(AlarmKind.STOP_TIMEOUT, effect.token, effect.delayMs)
      is MotionEffect.CancelStopTimer -> cancelAlarm(AlarmKind.STOP_TIMEOUT)
      is MotionEffect.ScheduleMotionTriggerDelay -> scheduleAlarm(AlarmKind.MOTION_TRIGGER_DELAY, effect.token, effect.delayMs)
      is MotionEffect.CancelMotionTriggerDelay -> cancelAlarm(AlarmKind.MOTION_TRIGGER_DELAY)
      is MotionEffect.ScheduleElapsedLimit -> scheduleAlarm(AlarmKind.ELAPSED_LIMIT, effect.token, effect.delayMs)
      is MotionEffect.CancelElapsedLimit -> cancelAlarm(AlarmKind.ELAPSED_LIMIT)

      is MotionEffect.StartSignificantChanges -> startSlcIfNeeded()
      is MotionEffect.StopSignificantChanges -> if (!effect.keepForScheduler) stopSlc()

      // Android needs no preventSuspend: only the heartbeat half applies.
      is MotionEffect.StartPreventSuspendAndHeartbeat -> armHeartbeat(motionState, config, force = false)
      is MotionEffect.StopPreventSuspendAndHeartbeat -> cancelAlarm(AlarmKind.HEARTBEAT)

      // The FGS mapping moved here unchanged from FgsWiring.install; the launch source travels with the wake.
      is MotionEffect.RequestForegroundService ->
        gate.request(LaunchRequest("fgs-${effect.transitionId}", effect.transitionId, resolveLaunchSource()))
      is MotionEffect.StopForegroundServiceIfNotSticky ->
        if (
          !motionState.enabled || motionState.trackingMode != TrackingMode.LOCATION ||
            !MotionConfig.from(config, startMoving = false).notificationSticky
        ) {
          gate.requestStop()
        }

      is MotionEffect.EnsureDepartureWakeSources -> {
        if (!motionUpdatesDisabled(config)) startMotionRecognition()
        ensureStationaryRegionActive(motionState)
      }
    }
  }

  // --- Activity Recognition ------------------------------------------------------------------------

  private fun motionUpdatesDisabled(config: NormalizedConfig) = configBool(config, "activity.disableMotionActivityUpdates", false)

  /**
   * Registers Activity Recognition without waiting. When [acks] is given (reconcile) the OS answer is
   * collected there for the caller to await outside the lock; otherwise (effects) a refusal is only logged.
   */
  private fun startMotionRecognition(acks: MutableList<java.util.concurrent.CompletableFuture<Boolean>>? = null) {
    if (!activityRecognition.hasPermission) {
      // A missing grant never blocks the geofence exit; say so once.
      if (!arPermissionLogged) {
        arPermissionLogged = true
        diag?.log(DiagLine.activityRecognitionPermissionMissing())
        EngineLog.info("auth") { "activityRecognition permissionMissing" }
      }
      return
    }
    val ack = java.util.concurrent.CompletableFuture<Boolean>()
    acks?.add(ack)
    try {
      activityRecognition.register { ok ->
        if (!ok && acks == null) diag?.log("event=activityRecognition state=registerFailed")
        ack.complete(ok)
      }
    } catch (_: Exception) {
      ack.complete(false)
    }
  }

  // --- Significant location changes -----------------------------------------------------------------

  private fun startSlcIfNeeded() {
    if (isSlcActive) return
    isSlcActive = true
    slc.start()
  }

  private fun stopSlc() {
    if (!isSlcActive) return
    isSlcActive = false
    slc.stop()
  }

  // --- Leases -------------------------------------------------------------------------------------------

  private fun startOrUpdateContinuousStream(
    holdRegularDelivery: Boolean,
    config: NormalizedConfig,
    distanceFilterMeters: Double = distanceFilter,
  ) {
    isHoldingRegularDelivery = holdRegularDelivery
    val settings =
      LocationStreamSettings(
        accuracy = DesiredAccuracy.fromPluginValue(config.valueAt("geolocation.desiredAccuracy")),
        distanceFilterMeters = distanceFilterMeters,
        intervalMs = null,
        fastestIntervalMs = -1L,
        deferTimeMs = 0L,
        allowsBackgroundUpdates = true,
        allowIdenticalLocations = false,
      )
    val existing = trackingLeaseId
    if (existing != null) {
      locationHub.update(existing, settings)
    } else {
      trackingLeaseId =
        locationHub
          .acquire(
            owner = "motion-tracking",
            settings = settings,
            onLocation = { fix ->
              synchronized(lock) { lastFixArrivalMs = clock.nowMs() }
              if (!isHoldingRegularDelivery) {
                runtime.processTrackingFix(fix).whenComplete { decision, _ ->
                  if (decision is LocationFilterDecision.Accept) noteAcceptedFix(fix)
                }
              }
            },
            onError = {},
          )
          .leaseId
    }
    isContinuousStreamActive = true
  }

  private fun acquireLowPrecisionLease() {
    isLowPrecisionActive = true
    if (lowPrecisionLeaseId != null) return
    lowPrecisionLeaseId =
      locationHub
        .acquire(
          owner = "motion-stop-timeout-low-precision",
          settings = lowPrecisionSettings(),
          // Raw displacement feeds motion detection so movement cancels the stop timeout.
          onLocation = { fix -> runtime.submitMotionInput(MotionInput.StreamLocation(MotionAnchor.from(fix))) },
          onError = {},
        )
        .leaseId
  }

  private fun acquireSettlementLease() {
    if (settlementLeaseId != null) return
    settlementLeaseId =
      locationHub
        .acquire(owner = "motion-settlement-keepalive", settings = lowPrecisionSettings(), onLocation = {}, onError = {})
        .leaseId
  }

  private fun lowPrecisionSettings() =
    LocationStreamSettings(
      accuracy = DesiredAccuracy.LOW,
      distanceFilterMeters = 0.0,
      intervalMs = null,
      fastestIntervalMs = -1L,
      deferTimeMs = 0L,
      allowsBackgroundUpdates = true,
      allowIdenticalLocations = true,
    )

  private fun releaseContinuousLease() {
    trackingLeaseId?.let { locationHub.release(it) }
    trackingLeaseId = null
    isContinuousStreamActive = false
    isHoldingRegularDelivery = false
  }

  private fun releaseLowPrecisionLease() {
    lowPrecisionLeaseId?.let { locationHub.release(it) }
    lowPrecisionLeaseId = null
    isLowPrecisionActive = false
  }

  private fun releaseSettlementLease() {
    settlementLeaseId?.let { locationHub.release(it) }
    settlementLeaseId = null
  }

  private fun releaseAllMotionLeases() {
    releaseContinuousLease()
    releaseLowPrecisionLease()
    releaseSettlementLease()
    cancelTransitionFix()
    cancelExitVerificationFix()
  }

  private fun cancelTransitionFix() {
    transitionFix?.cancel()
    transitionFix = null
  }

  private fun cancelExitVerificationFix() {
    exitVerifyFix?.cancel()
    exitVerifyFix = null
  }

  private fun cancelAllTimers() {
    retryAnchorTimer?.cancel()
    retryAnchorTimer = null
    armRegionTimer?.cancel()
    armRegionTimer = null
  }

  // --- Alarms ---------------------------------------------------------------------------------------------------

  /** Saves the alarm first, then schedules it, so a death between the two still leaves it to restore. */
  private fun scheduleAlarm(kind: AlarmKind, token: Long, delayMs: Long) {
    val deadline = clock.nowMs() + maxOf(0L, delayMs)
    alarmStore.save(SavedAlarm(kind, token, deadline, bootIdProvider()))
    alarms.schedule(kind, token, deadline)
  }

  private fun cancelAlarm(kind: AlarmKind) {
    alarms.cancel(kind)
    alarmStore.delete(kind)
  }

  // --- Launch source -----------------------------------------------------------------------------------------

  /** The wake that produced the input being reduced; with none, a visible app or else a location update. */
  private fun resolveLaunchSource(): LaunchSource =
    runtime.currentWakeSource ?: if (visibility.isVisible) LaunchSource.APP_FOREGROUND else LaunchSource.LOCATION_UPDATE

  // --- Heartbeat ---------------------------------------------------------------------------------------------

  /** The reducer starts the heartbeat only on entering stationary with an interval of 60 s or more; so does this. */
  private fun heartbeatWanted(state: MotionState, config: NormalizedConfig): Boolean =
    state.enabled && !state.isMoving && MotionConfig.from(config, startMoving = false).heartbeatIntervalSeconds >= MIN_HEARTBEAT_SECONDS

  private fun armHeartbeat(state: MotionState, config: NormalizedConfig, force: Boolean) {
    if (!heartbeatWanted(state, config)) return
    val interval = MotionConfig.from(config, startMoving = false).heartbeatIntervalSeconds
    if (!force && savedAlarm(AlarmKind.HEARTBEAT)?.bootId?.let { sameBoot(it, bootIdProvider()) } == true) return
    scheduleAlarm(AlarmKind.HEARTBEAT, nextToken(), interval * 1_000L)
  }

  private fun onHeartbeatFired(token: Long) {
    val saved = savedAlarm(AlarmKind.HEARTBEAT)
    if (saved == null || saved.token != token) return
    alarmStore.delete(AlarmKind.HEARTBEAT)
    val state = runtime.currentMotionState
    val config = runtime.currentConfig
    if (!heartbeatWanted(state, config)) return
    val place = state.lastValidLocation ?: state.stationaryAnchor
    val location: Map<String, Any?>? =
      place?.let {
        mapOf(
          "coords" to mapOf("latitude" to it.latitude, "longitude" to it.longitude, "accuracy" to it.accuracy),
          "is_moving" to state.isMoving,
        )
      }
    runtime.emitEvent("heartbeat", mapOf("location" to location))
    armHeartbeat(state, config, force = true)
  }

  // --- Moving watchdog -----------------------------------------------------------------------------------------

  private fun noteAcceptedFix(fix: LocationFix) {
    synchronized(lock) {
      val place = progressPlace
      // Indoors a position wanders by tens of metres; only a change of place beyond its accuracy counts as moving on.
      val accuracy = if (fix.accuracy.isFinite()) maxOf(0.0, fix.accuracy) else 0.0
      if (
        place == null ||
          haversineMeters(place.latitude, place.longitude, fix.latitude, fix.longitude) - accuracy > PROGRESS_METERS
      ) {
        progressPlace = fix
        lastProgressAtMs = clock.nowMs()
      }
      prevAcceptedFixAtMs = lastAcceptedFixAtMs
      lastAcceptedFixAtMs = clock.nowMs()
    }
  }

  /** 60 s plus the gap between the last two accepted fixes (60 s plus 60 s before two exist). */
  private fun movingWatchdogPeriodMs(): Long {
    val last = lastAcceptedFixAtMs
    val prev = prevAcceptedFixAtMs
    val gap = if (last != null && prev != null) last - prev else MOVING_WATCHDOG_BASE_MS
    val period = MOVING_WATCHDOG_BASE_MS + gap
    // The stillness check runs with this alarm, so a long gap (it can span two trips) must not put it off for hours.
    return if (countingSteps) minOf(period, STILL_AFTER_MS) else period
  }

  private fun armMovingWatchdog() {
    val token = nextToken()
    movingWatchdogToken = token
    watchdogArmedAtMs = clock.nowMs()
    scheduleAlarm(AlarmKind.MOVING_WATCHDOG, token, movingWatchdogPeriodMs())
  }

  private fun isTracking(state: MotionState) = state.enabled && state.phase == MotionPhase.TRACKING

  /** Armed while Tracking, cancelled on leaving it. */
  private fun syncMovingWatchdog(state: MotionState) {
    if (isTracking(state)) {
      if (movingWatchdogToken == null) armMovingWatchdog()
    } else if (movingWatchdogToken != null) {
      movingWatchdogToken = null
      cancelAlarm(AlarmKind.MOVING_WATCHDOG)
    }
  }

  private fun onMovingWatchdogFired(token: Long): MotionInput? {
    val saved = savedAlarm(AlarmKind.MOVING_WATCHDOG)
    if (saved == null || saved.token != token) return null
    movingWatchdogToken = null
    alarmStore.delete(AlarmKind.MOVING_WATCHDOG)
    if (!isTracking(runtime.currentMotionState)) return null
    val lastArrival = lastFixArrivalMs
    if (lastArrival == null || lastArrival < watchdogArmedAtMs) {
      // No fix since the alarm was armed: the provider may have gone quiet, so start the stream over.
      if (isContinuousStreamActive) {
        releaseContinuousLease()
        startOrUpdateContinuousStream(false, runtime.currentConfig)
      }
      diag?.log(DiagLine.movingWatchdogRestart())
    }
    armMovingWatchdog()
    return stillnessFromSensors()
  }

  // --- Departure by the phone's own sensors ----------------------------------------------------------------------

  private fun departureWanted(state: MotionState, config: NormalizedConfig): Boolean =
    departure != null && state.enabled && state.trackingMode == TrackingMode.LOCATION && !motionUpdatesDisabled(config) &&
      !MotionConfig.from(config, startMoving = false).useSignificantChangesOnly

  /** The sensors run while location tracking is on; the timed check only while the phone is not moving. */
  private fun syncDepartureWatch(state: MotionState, config: NormalizedConfig) {
    if (departurePhase != state.phase) {
      departurePhase = state.phase
      phaseSinceMs = clock.nowMs()
      // Steps taken before the phone stopped must not count as leaving again.
      stepDeparture.restart()
    }
    val wanted = departureWanted(state, config)
    if (wanted) countingSteps = departure?.start(::onSteps, ::onSignificantMotion) == true else stopDepartureSensors()
    if (wanted && !state.isMoving) {
      if (departureToken == null) armDepartureCheck()
    } else if (departureToken != null) {
      departureToken = null
      cancelAlarm(AlarmKind.DEPARTURE_CHECK)
    }
  }

  /**
   * Android gives an app in the background no step or motion events unless it runs a foreground service. With a sticky
   * notification the service also runs while the phone is still, so the sensors stay alive; this brings a lost one back.
   * The gate drops the request when the service is up.
   */
  private fun keepServiceWhileStill(state: MotionState, config: NormalizedConfig) {
    if (!state.enabled || state.isMoving || state.trackingMode != TrackingMode.LOCATION) return
    val motionCfg = MotionConfig.from(config, startMoving = false)
    if (!motionCfg.notificationSticky || motionCfg.useSignificantChangesOnly) return
    gate.request(LaunchRequest("fgs-${state.transitionId}", state.transitionId, resolveLaunchSource()))
  }

  private fun stopDepartureSensors() {
    departure?.stop()
    countingSteps = false
    stepDeparture.clear()
    stepsAtLastWalk = null
    lastWalkAtMs = null
    lastSignificantMotionAtMs = null
    stepsReported = true
  }

  private fun armDepartureCheck() {
    val token = nextToken()
    departureToken = token
    scheduleAlarm(AlarmKind.DEPARTURE_CHECK, token, DEPARTURE_CHECK_MS)
  }

  /**
   * The step counter does not wake the processor, so this alarm does and collects what it counted meanwhile. Soon after
   * significant motion it also asks again where the phone is: a drive that had just begun then is far enough by now.
   * Each check makes the counter report its total. No report means the system withholds the sensors, and then a position
   * every few minutes takes their place.
   */
  private fun onDepartureCheckFired(token: Long): MotionInput? {
    if (savedAlarm(AlarmKind.DEPARTURE_CHECK)?.token != token) return null
    departureToken = null
    alarmStore.delete(AlarmKind.DEPARTURE_CHECK)
    syncDepartureWatch(runtime.currentMotionState, runtime.currentConfig)
    if (departureToken == null) return null
    keepServiceWhileStill(runtime.currentMotionState, runtime.currentConfig)
    val motionAt = lastSignificantMotionAtMs
    val silent = countingSteps && !stepsReported
    if (silent) EngineLog.warning("motion") { "step counter silent" }
    stepsReported = false
    val checkedAt = lastExitCheckAtMs
    val recheck =
      ((motionAt != null && clock.nowMs() - motionAt <= RECHECK_AFTER_MOTION_MS) ||
        (silent && (checkedAt == null || clock.nowMs() - checkedAt >= SILENT_CHECK_GAP_MS))) &&
        runtime.currentMotionState.phase == MotionPhase.STATIONARY && departure?.canStartTrip == true
    departure?.poll(if (recheck) FIX_AWAKE_MS else STEPS_AWAKE_MS)
    if (!recheck) return null
    lastExitCheckAtMs = clock.nowMs()
    return MotionInput.StationaryExit(location = null, isCurrentRegion = true)
  }

  private fun onSteps(total: Long, atMs: Long) {
    val type =
      synchronized(lock) {
        stepsReported = true
        val since = stepsAtLastWalk
        if (since == null || total < since || total - since >= WALK_STEPS) {
          stepsAtLastWalk = total
          lastWalkAtMs = atMs
        }
        if (!stepDeparture.record(total, atMs)) return
        val phase = runtime.currentMotionState.phase
        if (phase != MotionPhase.STATIONARY && phase != MotionPhase.STOP_PENDING) return
        val triggers = MotionConfig.from(runtime.currentConfig, startMoving = false).triggerActivities
        val type = ON_FOOT_TYPES.firstOrNull { it in triggers } ?: return
        // The steps stay counted, so the trip starts with the next reading once it may. While the stop timer runs the
        // service is still up, so going on needs no permission.
        if (phase == MotionPhase.STATIONARY && departure?.canStartTrip != true) return
        stepDeparture.restart()
        type
      }
    EngineLog.info("motion") { "departure by steps" }
    wake(LaunchSource.MOTION_SENSOR, MotionInput.ActivityUpdate(MotionActivity(type, timestampMs = wallClockMs())))
  }

  /** Lifting the phone can set this off too, so it only asks where the phone is; a drive is noticed this way. */
  private fun onSignificantMotion() {
    synchronized(lock) {
      if (runtime.currentMotionState.phase != MotionPhase.STATIONARY) return
      if (departure?.canStartTrip != true) return
      departure.poll(FIX_AWAKE_MS)
      val now = clock.nowMs()
      lastSignificantMotionAtMs = now
      val last = lastExitCheckAtMs
      if (last != null && now - last < EXIT_CHECK_GAP_MS) return
      lastExitCheckAtMs = now
    }
    wake(LaunchSource.MOTION_SENSOR, MotionInput.StationaryExit(location = null, isCurrentRegion = true))
  }

  /**
   * Play services may never have noticed the walk the steps started, and then never reports its end. With no walking and
   * no change of place for a while the phone counts as still, which starts the normal stop timeout.
   */
  private fun stillnessFromSensors(): MotionInput? {
    if (!countingSteps) return null
    if (MotionConfig.from(runtime.currentConfig, startMoving = false).effectiveDisableStopDetection) return null
    // Somebody riding takes no steps, and a tunnel gives no fix: the end of a ride is left to Play services.
    val state = runtime.currentMotionState
    val walkedMsAgo = lastWalkAtMs?.let { clock.nowMs() - it }
    val walkedSinceActivity = walkedMsAgo != null && wallClockMs() - walkedMsAgo > (state.lastActivityTimeMs ?: 0L)
    if (state.lastActivity?.type in RIDING_TYPES && !walkedSinceActivity) return null
    val lastSign = maxOf(phaseSinceMs, lastWalkAtMs ?: 0L, lastProgressAtMs ?: 0L)
    if (clock.nowMs() - lastSign < STILL_AFTER_MS) return null
    return MotionInput.ActivityUpdate(MotionActivity(MotionActivityType.STILL, timestampMs = wallClockMs()))
  }

  // --- Single fixes ----------------------------------------------------------------------------------------------

  private fun requestSingleFix(transitionId: Long, isExitVerification: Boolean) {
    if (isExitVerification) cancelExitVerificationFix() else cancelTransitionFix()
    var handle: Cancellable? = null
    var finished = false

    val started =
      SingleFixRequest.start(
        hub = locationHub,
        owner = if (isExitVerification) "motion-exit-verify-$transitionId" else "motion-transition-$transitionId",
        settings = SingleFixRequest.HIGH_ONE_SECOND,
        timer = timerScheduler,
        timeoutMs = transitionFixTimeoutMs,
        targetAccuracyM = TRANSITION_FIX_TARGET_ACCURACY_METERS,
      ) { fix ->
        // The helper has already released its lease and timer.
        synchronized(lock) {
          finished = true
          if (isExitVerification) {
            if (exitVerifyFix === handle) exitVerifyFix = null
          } else if (transitionFix === handle) {
            transitionFix = null
          }
        }
        val anchor = fix?.let { MotionAnchor.from(it) }
        runtime.submitMotionInput(
          if (isExitVerification) MotionInput.ExitVerificationFixResult(transitionId, anchor)
          else MotionInput.TransitionFixResult(transitionId, anchor)
        )
      }
    synchronized(lock) {
      handle = started
      if (!finished) {
        if (isExitVerification) exitVerifyFix = started else transitionFix = started
      }
    }
  }

  // --- Stationary geofence ---------------------------------------------------------------------------------

  private fun removeActiveStationaryRegionIfPresent() {
    val id = activeStationaryRegionId ?: return
    activeStationaryRegionId = null
    activeStationaryTransitionId = null
    geofence.remove(id)
  }

  /**
   * Arms the geofence for [transitionId]. The older one is removed only after the new one is
   * confirmed. A timeout counts as a failure; an answer that comes after a newer transition started
   * removes itself and reports nothing.
   */
  private fun armStationaryRegionGuarded(transitionId: Long, anchor: MotionAnchor, radiusMeters: Double) {
    val newId = StationaryRegionId.make(transitionId)
    val previousId = activeStationaryRegionId
    armRegionTimer?.cancel()
    var settled = false
    EngineLog.info("region") {
      "arm tid=$transitionId radius=${EngineLogLines.metres(radiusMeters)} rearm=${previousId != null}"
    }

    fun finishArm(success: Boolean) {
      synchronized(lock) {
        if (settled) return
        settled = true
        armRegionTimer?.cancel()
        armRegionTimer = null
        if (runtime.currentMotionState.transitionId != transitionId) {
          EngineLog.info("region") { "arm stale tid=$transitionId success=$success" }
          if (success) geofence.remove(newId)
          return
        }
        if (success) {
          EngineLog.info("region") { "armed tid=$transitionId" }
          activeStationaryRegionId = newId
          activeStationaryTransitionId = transitionId
          if (previousId != null && previousId != newId) geofence.remove(previousId)
        }
        if (!success) EngineLog.warning("region") { "arm failed tid=$transitionId" }
        // Success or not, the settlement keepalive must not keep the GPS on.
        releaseSettlementLease()
      }
      runtime.submitMotionInput(MotionInput.StationaryRegionArmed(transitionId, success, if (success) anchor else null))
    }

    armRegionTimer = timerScheduler.schedule(armRegionTimeoutMs) { finishArm(false) }
    geofence.arm(newId, anchor, radiusMeters) { success -> finishArm(success) }
  }

  private fun ensureStationaryRegionActive(
    state: MotionState,
    force: Boolean = false,
    acks: MutableList<java.util.concurrent.CompletableFuture<Boolean>>? = null,
  ) {
    if (!force && activeStationaryRegionId != null) return
    val anchor = state.stationaryAnchor ?: state.lastValidLocation ?: return
    val expectedTid = state.transitionId
    val regionId = StationaryRegionId.make(expectedTid)
    val ack = java.util.concurrent.CompletableFuture<Boolean>()
    acks?.add(ack)
    EngineLog.info("region") {
      "ensure tid=$expectedTid radius=${EngineLogLines.metres(MotionEvaluators.ANDROID_STATIONARY_GEOFENCE_RADIUS_METERS)}"
    }
    geofence.arm(regionId, anchor, MotionEvaluators.ANDROID_STATIONARY_GEOFENCE_RADIUS_METERS) { ok ->
      ack.complete(ok)
      synchronized(lock) {
        if (!ok) {
          EngineLog.warning("region") { "ensure failed tid=$expectedTid" }
          return@synchronized
        }
        // A newer transition may have started while the arm was in flight.
        val now = runtime.currentMotionState
        if (now.transitionId != expectedTid || !now.enabled || now.isMoving) {
          geofence.remove(regionId)
          return@synchronized
        }
        activeStationaryRegionId = regionId
        activeStationaryTransitionId = expectedTid
      }
    }
  }

  private fun configBool(config: NormalizedConfig, key: String, default: Boolean): Boolean =
    (config.valueAt(key) as? Boolean) ?: default

  companion object {
    const val TRANSITION_FIX_TARGET_ACCURACY_METERS = 20.0
    const val DEFAULT_TRANSITION_FIX_TIMEOUT_MS = 10_000L
    const val DEFAULT_RETRY_ANCHOR_DELAY_MS = 30_000L
    const val DEFAULT_ARM_REGION_TIMEOUT_MS = 10_000L
    const val DEFAULT_GEOFENCE_ACK_TIMEOUT_MS = 5_000L
    const val MOVING_WATCHDOG_BASE_MS = 60_000L
    const val MIN_HEARTBEAT_SECONDS = 60
    const val DEPARTURE_CHECK_MS = 120_000L
    const val EXIT_CHECK_GAP_MS = 60_000L
    const val RECHECK_AFTER_MOTION_MS = 300_000L
    /** With checks every 2 min this gives a position every 4 min. */
    const val SILENT_CHECK_GAP_MS = 200_000L
    const val STILL_AFTER_MS = 180_000L
    /** Fewer steps than this, such as in a room, do not keep a trip open. */
    const val WALK_STEPS = 20L
    const val PROGRESS_METERS = 50.0
    const val STEPS_AWAKE_MS = 3_000L

    /** Covers a fresh position fix. */
    const val FIX_AWAKE_MS = 15_000L
    private val RIDING_TYPES = setOf(MotionActivityType.IN_VEHICLE, MotionActivityType.ON_BICYCLE)
    private val ON_FOOT_TYPES = listOf(MotionActivityType.WALKING, MotionActivityType.ON_FOOT, MotionActivityType.RUNNING)
    private const val STOP_WAIT_SECONDS = 5L

    /** Effects Android ignores, each with the reason. Every other effect has a port call. */
    val IGNORED_EFFECTS: Map<String, String> =
      mapOf(
        "EmitEnabledChange" to "the runtime emits it before reporting effects",
        "EmitActivityChange" to "the runtime emits it before reporting effects",
        "RecordTransitionFix" to "the runtime records it before reporting effects",
        "EmitProviderChange" to "the runtime emits it before reporting effects",
        "ScheduleStopDelay" to "iOS-only: Android has no separate stop-delay timer; the stop timeout alarm covers it",
        "RestoreGeofencesOnly" to "the geofence reconciler arrives in Milestone 10",
        "StopGeofencesAndResetEntryState" to "the geofence reconciler arrives in Milestone 10",
      )
  }
}
