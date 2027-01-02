package wisetracker.core

import java.util.concurrent.CompletableFuture

/**
 * Synchronously deep-copies maps and lists at the Android bridge boundary so RN `ReadableMap`
 * / `ReadableArray` instances are never touched off the caller thread or mutated after handoff.
 */
object MapCopier {
  fun deepCopy(source: Map<String, Any?>?): Map<String, Any?> {
    if (source == null) return emptyMap()
    val out = LinkedHashMap<String, Any?>(source.size)
    for ((k, v) in source) {
      out[k] = deepCopyValue(v)
    }
    return out
  }

  private fun deepCopyValue(value: Any?): Any? =
    when (value) {
      null -> null
      is Map<*, *> -> {
        val copy = LinkedHashMap<String, Any?>(value.size)
        for ((k, v) in value) {
          if (k != null) {
            copy[k.toString()] = deepCopyValue(v)
          }
        }
        copy
      }
      is List<*> -> value.map { deepCopyValue(it) }
      is Array<*> -> value.map { deepCopyValue(it) }
      else -> value
    }
}

/** Snapshot of the native-authoritative runtime state returned by `ready`, `start`, `stop`, etc. */
data class RuntimeState(
  val enabled: Boolean = false,
  val isMoving: Boolean = false,
  val trackingMode: String = "location",
  val ready: Boolean = false,
  val isFirstBoot: Boolean = true,
  val odometer: Double = 0.0,
  val normalizedConfig: NormalizedConfig = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
  val config: Map<String, Any?> = buildConfigMap(normalizedConfig),
) {
  fun toMap(): Map<String, Any?> {
    val out = LinkedHashMap<String, Any?>(config)
    out["enabled"] = enabled
    out["isMoving"] = isMoving
    out["trackingMode"] = trackingMode
    out["ready"] = ready
    out["isFirstBoot"] = isFirstBoot
    out["odometer"] = odometer
    return out
  }

  companion object {
    fun buildConfigMap(normalized: NormalizedConfig): Map<String, Any?> {
      val out = LinkedHashMap<String, Any?>(normalized.toNestedMap())
      for ((path, value) in normalized.values) {
        val leaf = path.substringAfterLast('.')
        if (!out.containsKey(leaf)) {
          out[leaf] = value
        }
      }
      return out
    }
  }
}

/**
 * Native-authoritative runtime controller:
 * - Serializes all state transitions through [CommandQueue]
 * - Gates and buffers pre-`ready` events via [EventManager] (100/type cap)
 * - Commits normalized config atomically with diffed change notifications and encrypted storage
 * - Isolates bridge-owned watches so JS reload cleans watches without stopping native tracking
 */
class TrackingRuntimeCore(
  val platform: ConfigPlatform = ConfigPlatform.ANDROID,
  val queue: CommandQueue = CommandQueue("wisetracker-runtime"),
  val events: EventManager<Any?> = EventManager(),
  private val configStore: ConfigStorePort? = null,
  private val locationHub: LocationHub? = null,
  private val locationStore: TrackingLocationStorePort? = null,
  private val clock: ProtectedClock = WallFallbackClock(),
  private val timerScheduler: LocationTimerScheduler = DefaultLocationTimerScheduler(),
  private val bootIdProvider: () -> String = { "process-boot" },
  private val onConfigChanged: ((ConfigCommitResult) -> Unit)? = null,
  private val diag: DiagSink? = null,
  /** Android high-accuracy updates while in geofences-only mode (slice 10.2d); applied on the runtime queue. */
  private val geofenceHighAccuracy: GeofenceHighAccuracyPort? = null,
  private val geofenceHighAccuracyNeedsService: Boolean = false,
) : MotionRuntime, AutoCloseable {
  private class ActiveWatch(
    val watchId: String,
    val bridgeId: String,
    val options: WatchPositionOptionsParsed,
  ) {
    var leaseId: String? = null
    var timeoutTimer: CancellableTimer? = null
    @Volatile var cancelled: Boolean = false

    fun setLease(id: String, hub: LocationHub) {
      val shouldRelease =
        synchronized(this) {
          if (cancelled) true
          else {
            leaseId = id
            false
          }
        }
      if (shouldRelease) {
        hub.release(id)
      }
    }

    fun armWatchdog(scheduler: LocationTimerScheduler, delayMs: Long, onTimeout: () -> Unit) {
      synchronized(this) {
        if (cancelled) return
        timeoutTimer?.cancel()
        timeoutTimer =
          scheduler.schedule(delayMs) {
            if (!cancelled) {
              onTimeout()
            }
          }
      }
    }

    fun stop(hub: LocationHub?) {
      val lid: String?
      val timer: CancellableTimer?
      synchronized(this) {
        cancelled = true
        timer = timeoutTimer
        timeoutTimer = null
        lid = leaseId
        leaseId = null
      }
      timer?.cancel()
      if (lid != null) {
        hub?.release(lid)
      }
    }
  }

  @Volatile private var state = RuntimeState(normalizedConfig = ConfigNormalizer.defaults(platform))
  private var hasRestored = false

  /**
   * Whether [state] holds the saved runtime flags or newer ones. Until then its "disabled" is only a default, and an
   * event must not save it over the real flags.
   */
  private var ownsRuntimeFlags = false

  /** True while the last config load failed to decrypt; the next restore tries again. */
  @Volatile var lastConfigLoadUnreadable: Boolean = false
    private set

  /**
   * Called on the runtime queue after every motion reduction that produced effects, with the
   * effects, the new motion state and the current config. Platform adapters use it to start or
   * stop the foreground service.
   */
  @Volatile override var onMotionEffects: ((List<MotionEffect>, MotionState, NormalizedConfig) -> Unit)? = null

  /** Called on the runtime queue when elasticity changes the effective distance filter (meters). */
  @Volatile override var onElasticityChanged: ((Double) -> Unit)? = null

  /** Called on the runtime queue after a commit that changed at least one config key. */
  @Volatile override var onConfigCommitted: ((ConfigCommitResult, NormalizedConfig) -> Unit)? = null

  /** The geofence coordinator's feed (slice 10.1c). Hooks only enqueue; a throwing hook never breaks the runtime. */
  @Volatile var geofenceHooks: GeofenceRuntimeHooks? = null

  /** The values the geofence coordinator reads, from the committed state (safe from any thread). */
  fun geofenceSettings(): GeofenceSettings {
    val snap = state
    val radius = (snap.normalizedConfig.valueAt("geolocation.geofenceProximityRadius") as? Number)?.toDouble() ?: 1000.0
    val mode = if (snap.trackingMode == "geofences") GeofenceTrackingMode.GEOFENCES else GeofenceTrackingMode.LOCATION
    val initialEntry = (snap.normalizedConfig.valueAt("geolocation.geofenceInitialTriggerEntry") as? Boolean) ?: true
    return GeofenceSettings(snap.enabled, mode, radius, initialEntry)
  }

  private fun geofenceHook(call: (GeofenceRuntimeHooks) -> Unit) {
    val hooks = geofenceHooks ?: return
    try {
      call(hooks)
    } catch (_: Exception) {
      // The coordinator is best effort; tracking carries on.
    }
  }

  // Runtime queue only. The settings of the running updates (null: not running) and whether stop() was already called in this process.
  private var highAccuracyRunning: MergedStreamSettings? = null
  private var highAccuracyStopped = false
  // Android: the service start was accepted. Reset whenever the plan does not want the updates, so a new geofences-mode entry waits again.
  private var geofenceServiceReady = false

  private fun highAccuracyWanted(): Boolean {
    val config = state.normalizedConfig
    return GeofenceWakePlan.of(
        enabled = state.enabled,
        mode = if (state.trackingMode == "geofences") GeofenceTrackingMode.GEOFENCES else GeofenceTrackingMode.LOCATION,
        storedCount = 0,
        capacity = 0,
        highAccuracy = (config.valueAt("geolocation.geofenceModeHighAccuracy") as? Boolean) ?: false,
        platform = platform,
      )
      .highAccuracyUpdates
  }

  /**
   * Starts or stops the geofences-only high-accuracy updates to match [GeofenceWakePlan]. With [assumeGeofencesOn] the state
   * is read as already switched to geofences mode (used before the motion input that switches it). A port failure is logged
   * and retried at the next change.
   */
  private fun syncGeofenceHighAccuracyLocked(assumeGeofencesOn: Boolean = false) {
    val port = geofenceHighAccuracy ?: return
    val config = state.normalizedConfig
    val wake =
      GeofenceWakePlan.of(
        enabled = state.enabled || assumeGeofencesOn,
        mode = if (assumeGeofencesOn || state.trackingMode == "geofences") GeofenceTrackingMode.GEOFENCES else GeofenceTrackingMode.LOCATION,
        storedCount = 0,
        capacity = 0,
        highAccuracy = (config.valueAt("geolocation.geofenceModeHighAccuracy") as? Boolean) ?: false,
        platform = platform,
      )
    try {
      if (!wake.highAccuracyUpdates) geofenceServiceReady = false
      if (wake.highAccuracyUpdates && (!geofenceHighAccuracyNeedsService || geofenceServiceReady)) {
        val settings = geofenceHighAccuracySettings(config)
        if (highAccuracyRunning == settings) return
        port.start(settings)
        highAccuracyRunning = settings
        highAccuracyStopped = false
        diag?.log("geofence high accuracy: on")
      } else if (highAccuracyRunning != null || !highAccuracyStopped) {
        // The first call of a process also stops what a dead process left running.
        port.stop()
        highAccuracyRunning = null
        highAccuracyStopped = true
        diag?.log("geofence high accuracy: off")
      }
    } catch (_: Exception) {
      diag?.log("geofence task failed: high accuracy")
    }
  }

  private fun geofenceHighAccuracySettings(config: NormalizedConfig): MergedStreamSettings {
    fun number(key: String, default: Double) = (config.valueAt("geolocation.$key") as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: default
    return MergedStreamSettings(
      accuracy = DesiredAccuracy.fromPluginValue(config.valueAt("geolocation.desiredAccuracy")),
      distanceFilterMeters = number("distanceFilter", 0.0).coerceAtLeast(0.0),
      intervalMs = number("locationUpdateInterval", 1000.0).toLong(),
      fastestIntervalMs = number("fastestLocationUpdateInterval", -1.0).toLong(),
      deferTimeMs = number("deferTime", 0.0).toLong().coerceAtLeast(0L),
      allowsBackgroundUpdates = true,
    )
  }

  private fun feedGeofence(lat: Double, lon: Double, accuracy: Double, elapsedRealtimeMs: Long, timeMs: Long) =
    geofenceHook { it.onFix(GeofenceFix(lat, lon, accuracy, elapsedRealtimeMs, timeMs)) }

  /** What a geofence record needs from the committed state (safe from any thread). */
  fun geofenceRecordContext(): GeofenceRecordContext {
    val snap = state
    return GeofenceRecordContext(snap.normalizedConfig, snap.enabled, snap.isMoving, snap.odometer)
  }

  /** Why this process woke for the motion input being reduced; read inside [onMotionEffects]. */
  @Volatile override var currentWakeSource: LaunchSource? = null
    private set

  private var odometerState = OdometerState()
  private val locationFilter = LocationFilter()
  private var elasticityTracker = ElasticityTracker(ElasticitySettings.from(ConfigNormalizer.defaults(platform)))
  private var motionState = MotionState()
  @Volatile private var motionEnvironment = MotionEnvironment()
  private var configuredStartMoving = false
  private var emittedSyntheticTransitionId: Long? = null
  private val watchesByBridge = mutableMapOf<String, MutableSet<String>>()
  private val watchOwner = mutableMapOf<String, String>()
  private val activeWatches = mutableMapOf<String, ActiveWatch>()
  private val shell =
    RuntimeShell(queue) {
      restoreFromStoreLocked().also { geofenceHook { hooks -> hooks.onForce() } }
    }

  fun restore(reason: EntryReason): CompletableFuture<RuntimeState> = shell.restore(reason)

  fun activeWatchIds(): Set<String> = queue.runBlocking { watchOwner.keys.toSet() }

  fun attachBridge(bridgeId: String, sink: (TrackingEvent<Any?>) -> Unit) {
    events.attach(bridgeId, ready = false, sink = sink)
  }

  /** Cleans up bridge-owned watches and detaches the event sink without stopping native tracking. */
  fun detachBridge(bridgeId: String) {
    val wasActive = events.activeBridgeId == bridgeId
    events.detach(bridgeId)
    queue.submit {
      if (wasActive && events.activeBridgeId == null) {
        state = state.copy(ready = false)
      }
      val owned = watchesByBridge.remove(bridgeId)
      if (owned != null) {
        for (watchId in owned) {
          if (watchOwner[watchId] == bridgeId) {
            watchOwner.remove(watchId)
            activeWatches.remove(watchId)?.stop(locationHub)
          }
        }
      }
    }
  }

  override fun emitEvent(name: String, payload: Any?, watchId: String?) {
    events.emit(TrackingEvent(name, payload, watchId))
  }

  fun ready(bridgeId: String, config: Map<String, Any?> = emptyMap()): CompletableFuture<RuntimeState> {
    val safeConfig = MapCopier.deepCopy(config)
    return queue.submit {
      if (events.activeBridgeId != bridgeId) {
        return@submit snapshotLocked()
      }
      if (!hasRestored && configStore != null) {
        restoreFromStoreLocked()
      }
      val resetFlag = (safeConfig["reset"] as? Boolean) ?: true
      when {
        state.isFirstBoot -> {
          commitConfigLocked(safeConfig, reset = true)
          state = state.copy(isFirstBoot = false)
        }
        resetFlag -> {
          commitConfigLocked(safeConfig, reset = true)
        }
      }
      state = state.copy(ready = true)
      events.markReady(bridgeId)
      geofenceHook { it.onForce() }
      snapshotLocked()
    }
  }

  fun setConfig(config: Map<String, Any?>): CompletableFuture<RuntimeState> {
    val safeConfig = MapCopier.deepCopy(config)
    return queue.submit {
      commitConfigLocked(safeConfig, reset = false)
      snapshotLocked()
    }
  }

  /**
   * Stores refreshed authorization tokens only if the committed `authorization.accessToken` and `refreshToken` still
   * equal the expected full values, as one step on the runtime queue (slice 8.3). On a match the three keys are
   * committed like [setConfig] (saved to the encrypted store) and the future completes true; on a mismatch nothing
   * changes and it completes false. The queue never waits on the caller, so a thread that blocks on the future
   * cannot deadlock it. Nothing here logs a token.
   */
  fun compareAndSwapAuthorization(
    expectedAccessToken: String,
    expectedRefreshToken: String,
    accessToken: String,
    refreshToken: String,
    expiresAtSeconds: Long,
  ): CompletableFuture<Boolean> =
    queue.submit {
      val current = state.normalizedConfig
      val storedAccess = current.valueAt("authorization.accessToken") as? String ?: ""
      val storedRefresh = current.valueAt("authorization.refreshToken") as? String ?: ""
      if (storedAccess != expectedAccessToken || storedRefresh != expectedRefreshToken) return@submit false
      commitConfigLocked(
        mapOf(
          "authorization" to
            mapOf("accessToken" to accessToken, "refreshToken" to refreshToken, "expires" to expiresAtSeconds),
        ),
        reset = false,
      )
      true
    }

  fun reset(config: Map<String, Any?> = emptyMap()): CompletableFuture<RuntimeState> {
    val safeConfig = MapCopier.deepCopy(config)
    return queue.submit {
      commitConfigLocked(safeConfig, reset = true)
      snapshotLocked()
    }
  }

  fun getState(): CompletableFuture<RuntimeState> = queue.submit { snapshotLocked() }

  fun start(): CompletableFuture<RuntimeState> =
    queue.submit {
      applyMotionInputLocked(MotionInput.Start)
      snapshotLocked()
    }

  fun startGeofences(): CompletableFuture<RuntimeState> =
    queue.submit {
      // The new mode's wake sources first, then the old mode's are released (design section 6).
      syncGeofenceHighAccuracyLocked(assumeGeofencesOn = true)
      applyMotionInputLocked(MotionInput.StartGeofences)
      snapshotLocked()
    }

  override fun stop(): CompletableFuture<RuntimeState> =
    queue.submit {
      odometerState = odometerState.onStop()
      locationFilter.reset()
      state = state.copy(odometer = odometerState.total)
      persistOdometerStateLocked()
      applyMotionInputLocked(MotionInput.Stop)
      snapshotLocked()
    }

  fun setMotionEnvironment(env: MotionEnvironment) {
    if (env.authorization != motionEnvironment.authorization) {
      val from = motionEnvironment.authorization.wireValue
      EngineLog.info("auth") { "location $from->${env.authorization.wireValue}" }
    }
    motionEnvironment = env
  }

  fun motionStateSnapshot(): CompletableFuture<MotionState> = queue.submit { motionState }

  /** The motion state as last reduced. Read it on the runtime queue or from `onMotionEffects`. */
  override val currentMotionState: MotionState
    get() = motionState

  /** The committed normalized config. */
  override val currentConfig: NormalizedConfig
    get() = state.normalizedConfig

  override fun submitMotionInput(input: MotionInput, wakeSource: LaunchSource?): CompletableFuture<MotionReduction> =
    queue.submit {
      currentWakeSource = wakeSource
      try {
        applyMotionInputLocked(input)
      } finally {
        currentWakeSource = null
      }
    }

  override fun activeDistanceFilterMeters(): Double = queue.runBlocking { elasticityTracker.activeDistanceFilter }

  fun getOdometer(): CompletableFuture<Double> = queue.submit { odometerState.total }

  fun setOdometer(value: Double): CompletableFuture<Map<String, Any?>> {
    if (!value.isFinite() || value < 0.0) {
      return CompletableFuture<Map<String, Any?>>().apply {
        completeExceptionally(IllegalArgumentException("INVALID_ARGUMENT"))
      }
    }
    val out = CompletableFuture<Map<String, Any?>>()
    val request = queue.submit {
      val hub = locationHub
      val canRequestPosition = state.enabled && hub != null && hub.hasForegroundPermission
      if (!canRequestPosition) {
        // Tracking off, location off, or permission missing: never turn location on
        // and never use the synthetic (0, 0) coordinate as an anchor.
        odometerState = odometerState.resetTo(value = value, anchorFix = null, currentBootId = null)
        state = state.copy(odometer = odometerState.total)
        persistOdometerStateLocked()
        val nowWallMs = System.currentTimeMillis()
        val nowElapsedMs = clock.nowMs()
        val synthetic =
          LocationFix(
            latitude = 0.0,
            longitude = 0.0,
            accuracy = 0.0,
            timestampMs = nowWallMs,
            elapsedRealtimeMs = nowElapsedMs,
            isMock = false,
            isMoving = state.isMoving,
            odometer = odometerState.total,
            odometerError = odometerState.error,
            sample = false,
            extras = emptyMap(),
          )
        out.complete(synthetic.toRecordMap(nowElapsedMs = nowElapsedMs))
        return@submit
      }

      val odoSettings = OdometerSettings.from(state.normalizedConfig)
      val targetAcc = if (odoSettings.safeAccuracyThreshold > 0.0) odoSettings.safeAccuracyThreshold else 20.0
      getCurrentPosition(
          mapOf(
            "samples" to 3,
            "desiredAccuracy" to targetAcc,
            "persist" to false,
          )
        )
        .whenComplete { payload, err ->
          if (err != null) {
            out.completeExceptionally(err)
            return@whenComplete
          }
          val anchor = queue.submit {
            // Re-check enabled: if stop() ran while getCurrentPosition was in flight,
            // do NOT anchor the odometer to a late fix while stopped.
            val anchorFix = if (state.enabled) locationFixFromMap(payload) else null
            odometerState =
              odometerState.resetTo(
                value = value,
                anchorFix = anchorFix,
                currentBootId = if (anchorFix != null) bootIdProvider() else null,
              )
            state = state.copy(odometer = odometerState.total)
            persistOdometerStateLocked()
            val updated = LinkedHashMap(payload)
            updated["odometer"] = odometerState.total
            updated["odometer_error"] = odometerState.error
            out.complete(updated)
          }
          failOnError(anchor, out)
        }
    }
    failOnError(request, out)
    return out
  }

  /** A throw inside a queued step must fail [out]; otherwise its caller (the RPC worker) waits forever. */
  private fun failOnError(step: CompletableFuture<*>, out: CompletableFuture<*>) {
    step.whenComplete { _, err -> if (err != null) out.completeExceptionally(err) }
  }

  fun resetOdometer(): CompletableFuture<Map<String, Any?>> = setOdometer(0.0)

  /** The foreground service for geofences-only high accuracy was accepted (or already runs): the updates may start. */
  fun geofenceServiceAccepted(): CompletableFuture<Unit> =
    queue.submit {
      geofenceServiceReady = true
      syncGeofenceHighAccuracyLocked()
    }

  /** The service start was refused: high accuracy stays off (or stops) until a later acceptance. */
  fun geofenceServiceRefused(): CompletableFuture<Unit> =
    queue.submit {
      geofenceServiceReady = false
      if (geofenceHighAccuracyNeedsService && highAccuracyWanted()) diag?.log("geofence high accuracy: refused")
      syncGeofenceHighAccuracyLocked()
    }

  /**
   * A fix from a geofences-only wake source: it feeds the geofence coordinator and nothing else (no filter, motion input,
   * odometer, record or event). Resolves true when it was fed.
   */
  fun processGeofenceSourceFix(raw: LocationFix): CompletableFuture<Boolean> =
    queue.submit {
      if (!raw.isValid || !state.enabled) return@submit false
      feedGeofence(raw.latitude, raw.longitude, raw.accuracy, raw.elapsedRealtimeMs, raw.timestampMs)
      true
    }

  /**
   * Processes a raw continuous-tracking fix through elasticity, multi-policy location filter,
   * and cross-platform Kalman odometer (active only in continuous location tracking mode).
   */
  override fun processTrackingFix(raw: LocationFix): CompletableFuture<LocationFilterDecision> =
    queue.submit {
      if (!raw.isValid) return@submit LocationFilterDecision.Ignore("invalid").also { logFixDecision(it) }
      if (!state.enabled) return@submit LocationFilterDecision.Ignore("disabled").also { logFixDecision(it) }
      // Spec §4.3: raw locations reach motion detection BEFORE LocationFilter.
      applyMotionInputLocked(MotionInput.StreamLocation(MotionAnchor.from(raw)))
      val elasticitySettings = ElasticitySettings.from(state.normalizedConfig)
      val elasticityResult =
        elasticityTracker.update(speed = raw.speed, accuracy = raw.accuracy, settings = elasticitySettings)
      if (elasticityResult.changed) {
        onElasticityChanged?.invoke(elasticityResult.effectiveDistanceFilter)
      }

      val filterSettings = LocationFilterSettings.effective(state.normalizedConfig)
      val decision =
        locationFilter.evaluate(
          fix = raw,
          settings = filterSettings,
          activeDistanceFilter = elasticityTracker.activeDistanceFilter,
        )
      // Accepted or rejected, the fix is where the device is (decision 8).
      if (decision !is LocationFilterDecision.Ignore) feedGeofence(raw.latitude, raw.longitude, raw.accuracy, raw.elapsedRealtimeMs, raw.timestampMs)
      logFixDecision(decision)
      when (decision) {
        is LocationFilterDecision.Ignore -> decision
        is LocationFilterDecision.Reject -> {
          events.emit(TrackingEvent("locationfilter", decision.toEventMap(nowElapsedMs = clock.nowMs())))
          decision
        }
        is LocationFilterDecision.Accept -> {
          val useSlc = (state.normalizedConfig.valueAt("geolocation.useSignificantChangesOnly") as? Boolean) ?: false
          val continuousTracking = state.enabled && state.trackingMode == "location" && !useSlc
          var atomicOdometerJson: String? = null
          if (continuousTracking) {
            val odoSettings = OdometerSettings.from(state.normalizedConfig)
            odometerState =
              odometerState.accept(
                fix = decision.original,
                settings = odoSettings,
                isMoving = state.isMoving,
                currentBootId = bootIdProvider(),
              )
            state = state.copy(odometer = odometerState.total)
            atomicOdometerJson = odometerState.toJson()
          }
          val enriched = decision.original.copy(odometer = odometerState.total, odometerError = odometerState.error)
          val payload =
            buildAndMaybePersistFix(
              raw = enriched,
              source = InsertSource.TRACKING,
              requestedPersist = null,
              callExtras = emptyMap(),
              odometerStateJson = atomicOdometerJson,
            )
          events.emit(TrackingEvent("location", payload))
          decision
        }
      }
    }

  fun changePace(isMoving: Boolean): CompletableFuture<RuntimeState> =
    queue.submit {
      val beforeTid = motionState.transitionId
      applyMotionInputLocked(MotionInput.ChangePace(isMoving))
      if (motionState.transitionId != beforeTid && locationHub == null) {
        emittedSyntheticTransitionId = motionState.transitionId
        val syntheticLocation = mapOf("is_moving" to isMoving)
        val motionPayload = mapOf("isMoving" to isMoving, "location" to syntheticLocation)
        events.emitMotionTransition(location = syntheticLocation, motionChange = motionPayload)
      }
      snapshotLocked()
    }

  fun getCurrentPosition(options: Map<String, Any?> = emptyMap()): CompletableFuture<Map<String, Any?>> {
    val safeOptions = MapCopier.deepCopy(options)
    val resultFuture = CompletableFuture<Map<String, Any?>>()
    val hub = locationHub
    if (hub == null) {
      resultFuture.completeExceptionally(LocationRequestException(LocationErrorCode.LOCATION_UNKNOWN))
      return resultFuture
    }

    val request = queue.submit {
      if (!hub.hasForegroundPermission) {
        resultFuture.completeExceptionally(LocationRequestException(LocationErrorCode.PERMISSION_DENIED))
        return@submit
      }
      val parsed = CurrentPositionOptions.parse(safeOptions, state.normalizedConfig)
      val target = parsed.effectiveTargetAccuracy(state.normalizedConfig)
      val startedAtMs = clock.nowMs()

      fun cacheQualifies(fix: LocationFix): Boolean {
        if (parsed.maximumAgeMs <= 0L) return false
        val ageMs = clock.nowMs() - fix.elapsedRealtimeMs
        if (ageMs < 0L || ageMs > parsed.maximumAgeMs) return false
        val explicitAcc = parsed.explicitDesiredAccuracy
        if (explicitAcc != null && (explicitAcc <= 0.0 || fix.accuracy > explicitAcc)) {
          return false
        }
        return true
      }

      val cachedNow = hub.freshestFix
      if (cachedNow != null && cacheQualifies(cachedNow)) {
        resultFuture.complete(finishCurrentPositionLocked(cachedNow, parsed))
        return@submit
      }

      val reqLock = Any()
      val samples = mutableListOf<LocationFix>()
      var finished = false
      var leaseId: String? = null
      var timeoutTimer: CancellableTimer? = null

      // Runs once: frees the lease and timer, then completes the result even if freeing throws.
      fun settle(complete: () -> Unit) {
        val toRelease: String?
        val timerToCancel: CancellableTimer?
        synchronized(reqLock) {
          if (finished) return
          finished = true
          toRelease = leaseId
          leaseId = null
          timerToCancel = timeoutTimer
          timeoutTimer = null
        }
        try {
          timerToCancel?.cancel()
          if (toRelease != null) {
            hub.release(toRelease)
          }
        } finally {
          complete()
        }
      }

      fun completeWith(fix: LocationFix?, error: LocationErrorCode?) = settle {
        if (fix != null) {
          failOnError(queue.submit { resultFuture.complete(finishCurrentPositionLocked(fix, parsed)) }, resultFuture)
        } else {
          resultFuture.completeExceptionally(
            LocationRequestException(error ?: LocationErrorCode.TIMEOUT)
          )
        }
      }

      val lease =
        hub.acquire(
          owner = "getCurrentPosition-${java.util.UUID.randomUUID()}",
          settings =
            LocationStreamSettings(
              accuracy = DesiredAccuracy.HIGH,
              distanceFilterMeters = 0.0,
              intervalMs = 1000L,
              fastestIntervalMs = -1L,
              deferTimeMs = 0L,
              allowsBackgroundUpdates = false,
              allowIdenticalLocations = true,
              enforceClientIntervalThrottle = false,
            ),
          onLocation = { fix ->
            if (!fix.isValid || fix.elapsedRealtimeMs < startedAtMs) return@acquire
            val bestIfDone: LocationFix?
            synchronized(reqLock) {
              if (finished) return@acquire
              samples.add(fix)
              val hitTarget = target > 0.0 && fix.accuracy <= target
              bestIfDone =
                if (hub.isApproximateOnly || hitTarget || samples.size >= parsed.samples) {
                  samples.minByOrNull { it.accuracy }
                } else {
                  null
                }
            }
            val samplePayload =
              fix.copy(sample = true, isMoving = state.isMoving).toRecordMap(nowElapsedMs = clock.nowMs())
            events.emit(TrackingEvent("location", samplePayload))
            if (bestIfDone != null) {
              completeWith(bestIfDone, null)
            }
          },
          onError = { code ->
            val best = synchronized(reqLock) { if (finished) return@acquire else samples.minByOrNull { it.accuracy } }
            if (best != null) completeWith(best, null) else completeWith(null, code)
          },
        )
      synchronized(reqLock) {
        if (finished) {
          hub.release(lease.leaseId)
          return@submit
        }
        leaseId = lease.leaseId
      }

      val delayMs = kotlin.math.round(parsed.timeoutSeconds * 1000.0).toLong()
      val timer =
        try {
          timerScheduler.schedule(delayMs) {
            val best = synchronized(reqLock) { if (finished) return@schedule else samples.minByOrNull { it.accuracy } }
            val cached = hub.freshestFix
            when {
              best != null -> completeWith(best, null)
              cached != null && cacheQualifies(cached) -> completeWith(cached, null)
              else -> completeWith(null, LocationErrorCode.TIMEOUT)
            }
          }
        } catch (t: Throwable) {
          settle { resultFuture.completeExceptionally(t) }
          return@submit
        }
      synchronized(reqLock) {
        if (finished) {
          timer.cancel()
        } else {
          timeoutTimer = timer
        }
      }
    }
    failOnError(request, resultFuture)
    return resultFuture
  }

  fun watchPosition(
    bridgeId: String,
    watchId: String,
    options: Map<String, Any?>,
  ): CompletableFuture<Unit> {
    val safeOptions = MapCopier.deepCopy(options)
    return queue.submit {
      if (events.activeBridgeId != bridgeId) return@submit
      activeWatches.remove(watchId)?.stop(locationHub)
      watchOwner[watchId] = bridgeId
      watchesByBridge.getOrPut(bridgeId) { mutableSetOf() }.add(watchId)

      val hub = locationHub ?: return@submit
      if (!hub.hasForegroundPermission) {
        watchOwner.remove(watchId)
        watchesByBridge[bridgeId]?.remove(watchId)
        if (watchesByBridge[bridgeId]?.isEmpty() == true) {
          watchesByBridge.remove(bridgeId)
        }
        events.emit(TrackingEvent("watchpositionerror", LocationErrorCode.PERMISSION_DENIED.code, watchId))
        return@submit
      }
      val parsed = WatchPositionOptionsParsed.parse(safeOptions)
      val watch = ActiveWatch(watchId, bridgeId, parsed)
      activeWatches[watchId] = watch

      fun armWatchdog() {
        watch.armWatchdog(timerScheduler, parsed.timeoutMs) {
          events.emit(TrackingEvent("watchpositionerror", LocationErrorCode.TIMEOUT.code, watchId))
          // Per-fix timeout NEVER kills the watch stream: re-arm for the next fix.
          armWatchdog()
        }
      }

      val lease =
        hub.acquire(
          owner = "watch-$watchId",
          settings =
            LocationStreamSettings(
              accuracy = parsed.desiredAccuracy,
              distanceFilterMeters = 0.0,
              intervalMs = parsed.intervalMs,
              fastestIntervalMs = -1L,
              deferTimeMs = 0L,
              allowsBackgroundUpdates = false,
              allowIdenticalLocations = false,
            ),
          onLocation = { fix ->
            if (watch.cancelled) return@acquire
            armWatchdog()
            queue.submit {
              if (watch.cancelled) return@submit
              if (state.enabled) feedGeofence(fix.latitude, fix.longitude, fix.accuracy, fix.elapsedRealtimeMs, fix.timestampMs)
              val payload =
                buildAndMaybePersistFix(
                  fix,
                  source = InsertSource.WATCH,
                  requestedPersist = parsed.persist,
                  callExtras = parsed.extras,
                )
              events.emit(TrackingEvent("watchposition", payload, watchId))
            }
          },
          onError = { code ->
            if (watch.cancelled) return@acquire
            events.emit(TrackingEvent("watchpositionerror", code.code, watchId))
          },
        )
      watch.setLease(lease.leaseId, hub)
      armWatchdog()
    }
  }

  fun stopWatchPosition(watchId: String): CompletableFuture<Boolean> =
    queue.submit {
      val owner = watchOwner.remove(watchId) ?: return@submit false
      val set = watchesByBridge[owner]
      set?.remove(watchId)
      if (set != null && set.isEmpty()) {
        watchesByBridge.remove(owner)
      }
      activeWatches.remove(watchId)?.stop(locationHub)
      true
    }

  private fun finishCurrentPositionLocked(
    raw: LocationFix,
    parsed: CurrentPositionOptions,
  ): Map<String, Any?> {
    if (state.enabled) feedGeofence(raw.latitude, raw.longitude, raw.accuracy, raw.elapsedRealtimeMs, raw.timestampMs)
    val payload =
      buildAndMaybePersistFix(
        raw,
        source = InsertSource.CURRENT_POSITION,
        requestedPersist = parsed.persist,
        callExtras = parsed.extras,
      )
    val persisted =
      PersistencePolicy.shouldPersist(
        source = InsertSource.CURRENT_POSITION,
        sample = false,
        requestedPersist = parsed.persist,
        enabled = state.enabled,
        config = state.normalizedConfig,
      )
    if (persisted) {
      events.emit(TrackingEvent("location", payload))
    }
    return payload
  }

  @Suppress("UNCHECKED_CAST")
  internal fun buildAndMaybePersistFix(
    raw: LocationFix,
    source: InsertSource,
    event: String? = null,
    requestedPersist: Boolean?,
    callExtras: Map<String, Any?>,
    odometerStateJson: String? = null,
    enabledOverride: Boolean? = null,
    isMovingOverride: Boolean? = null,
  ): Map<String, Any?> {
    val snap = state
    val mergedExtras = LinkedHashMap<String, Any?>()
    val cfgExtras = snap.normalizedConfig.valueAt("persistence.extras") as? Map<String, Any?>
    if (cfgExtras != null) {
      mergedExtras.putAll(cfgExtras)
    }
    mergedExtras.putAll(callExtras)

    val finalFix = raw.copy(sample = false, isMoving = isMovingOverride ?: snap.isMoving, extras = mergedExtras)
    val payload = finalFix.toRecordMap(nowElapsedMs = clock.nowMs())
    val store = locationStore
    if (store != null) {
      val json = LocationJsonSerializer.serialize(payload)
      val nowWallMs = System.currentTimeMillis()
      // Render once, at insert time: a later template change never touches queued rows.
      val willPersist =
        PersistencePolicy.shouldPersist(
          source = source,
          sample = false,
          requestedPersist = requestedPersist,
          enabled = enabledOverride ?: snap.enabled,
          config = snap.normalizedConfig,
        )
      val rendered =
        if (willPersist) {
          PayloadRenderer.render(source, payload, mergedExtras, snap.normalizedConfig, diag, event)
        } else {
          RenderedPayload(json, null)
        }
      val input =
        LocationRecordInput(
          uuid = finalFix.uuid,
          source = source,
          event = event,
          occurredAtMs = finalFix.timestampMs,
          insertedAtMs = nowWallMs,
          recordJson = json,
          payloadJson = rendered.payloadJson,
          renderError = rendered.renderError,
          sample = false,
          requestedPersist = requestedPersist,
        )
      try {
        store.insertLocationWithOdometerState(
          input = input,
          odometerStateJson = odometerStateJson,
          enabled = enabledOverride ?: snap.enabled,
          config = snap.normalizedConfig,
          nowMs = nowWallMs,
        )
      } catch (_: Exception) {
        // Best-effort persistence on explicit requests
      }
    }
    return payload
  }

  private fun snapshotLocked(): RuntimeState = state.copy(ready = events.isReady, odometer = odometerState.total)

  private fun restoreFromStoreLocked(): RuntimeState {
    // Idempotent once restored from a readable config, so a repeated wake-up (JS reload, service
    // restart) never overwrites live motion phases with the older saved flags.
    if (hasRestored && !lastConfigLoadUnreadable) return snapshotLocked()
    hasRestored = true
    try {
      val snapshot = locationStore?.loadOdometerState()
      if (snapshot != null) {
        OdometerState.fromJson(snapshot.stateJson)?.let { restored ->
          odometerState = restored
          state = state.copy(odometer = restored.total)
        }
      }
    } catch (_: Exception) {
      // Best-effort odometer restore
    }
    val store = configStore ?: return snapshotLocked()
    when (val loaded = store.loadConfig()) {
      is ConfigLoadResult.Loaded -> {
        lastConfigLoadUnreadable = false
        val flags = store.loadRuntimeFlags()
        if (flags != null) ownsRuntimeFlags = true
        elasticityTracker.reset(ElasticitySettings.from(loaded.config))
        state =
          state.copy(
            enabled = flags?.enabled ?: state.enabled,
            isMoving = flags?.isMoving ?: state.isMoving,
            trackingMode = flags?.trackingMode ?: state.trackingMode,
            isFirstBoot = false,
            odometer = odometerState.total,
            normalizedConfig = loaded.config,
            config = RuntimeState.buildConfigMap(loaded.config),
          )
        syncMotionStateFromRuntimeFlagsLocked()
      }
      is ConfigLoadResult.NotFound -> {
        lastConfigLoadUnreadable = false
        ownsRuntimeFlags = true
        val defaults = ConfigNormalizer.defaults(platform)
        elasticityTracker.reset(ElasticitySettings.from(defaults))
        state =
          state.copy(
            isFirstBoot = true,
            odometer = odometerState.total,
            normalizedConfig = defaults,
            config = RuntimeState.buildConfigMap(defaults),
          )
      }
      is ConfigLoadResult.Unreadable -> {
        lastConfigLoadUnreadable = true
        ownsRuntimeFlags = false
        // Safe fallback: start stopped on defaults with isFirstBoot = true,
        // and leave stored config, DB data, geofences, alarms and jobs untouched.
        val defaults = ConfigNormalizer.defaults(platform)
        elasticityTracker.reset(ElasticitySettings.from(defaults))
        state =
          state.copy(
            enabled = false,
            isMoving = false,
            trackingMode = "location",
            isFirstBoot = true,
            odometer = odometerState.total,
            normalizedConfig = defaults,
            config = RuntimeState.buildConfigMap(defaults),
          )
        syncMotionStateFromRuntimeFlagsLocked()
      }
    }
    // An unreadable config says nothing about the level: the persisted one stays until a config can be read.
    if (!lastConfigLoadUnreadable) EngineLog.current.apply(state.normalizedConfig)
    // A restored runtime applies its wake sources once; the first call also stops what a dead process left running.
    syncGeofenceHighAccuracyLocked()
    return snapshotLocked()
  }

  private fun commitConfigLocked(incoming: Map<String, Any?>, reset: Boolean) {
    if (reset) {
      configuredStartMoving = false
    }
    val geoMap = incoming["geolocation"] as? Map<*, *>
    when {
      incoming["isMoving"] is Boolean -> configuredStartMoving = incoming["isMoving"] as Boolean
      geoMap?.get("isMoving") is Boolean -> configuredStartMoving = geoMap["isMoving"] as Boolean
    }
    val prevUseSlc = (state.normalizedConfig.valueAt("geolocation.useSignificantChangesOnly") as? Boolean) ?: false
    val result =
      ConfigNormalizer.commit(
        current = state.normalizedConfig,
        incoming = incoming,
        reset = reset,
        platform = platform,
      )
    configStore?.saveConfig(result.current)
    // A committed config replaces whatever could not be read.
    lastConfigLoadUnreadable = false
    state =
      state.copy(
        normalizedConfig = result.current,
        config = RuntimeState.buildConfigMap(result.current),
      )
    if ("logger.logLevel" in result.changedKeys || "logger.logMaxDays" in result.changedKeys) {
      EngineLog.current.apply(result.current)
    }
    if (result.changedKeys.isNotEmpty()) {
      // Keys only: a value can be a token or a URL.
      EngineLog.info("config") { "changed keys=${result.changedKeys.sorted().joinToString(",")}" }
    }
    val highAccuracyKeys =
      setOf(
        "geolocation.geofenceModeHighAccuracy",
        "geolocation.desiredAccuracy",
        "geolocation.distanceFilter",
        "geolocation.locationUpdateInterval",
        "geolocation.fastestLocationUpdateInterval",
        "geolocation.deferTime",
      )
    val elasticityKeys =
      setOf(
        "geolocation.distanceFilter",
        "geolocation.disableElasticity",
        "geolocation.elasticityMultiplier",
        "geolocation.filter.trackingAccuracyThreshold",
      )
    if (reset || result.changedKeys.any { it in elasticityKeys }) {
      elasticityTracker.reset(ElasticitySettings.from(result.current))
    }
    if ("geolocation.useSignificantChangesOnly" in result.changedKeys) {
      applyMotionInputLocked(MotionInput.ConfigChanged(previousUseSignificantChangesOnly = prevUseSlc))
    }
    if (result.changedKeys.any { it in highAccuracyKeys }) syncGeofenceHighAccuracyLocked()
    if (result.changedKeys.isNotEmpty()) {
      onConfigChanged?.invoke(result)
      onConfigCommitted?.invoke(result, result.current)
    }
  }

  /** One Debug line per fix decision: accuracy and step in whole metres, never a coordinate. */
  private fun logFixDecision(decision: LocationFilterDecision) {
    EngineLog.debug("fix") {
      when (decision) {
        is LocationFilterDecision.Ignore -> "ignored reason=${decision.reason}"
        is LocationFilterDecision.Reject ->
          "rejected reason=${decision.reason.wireName} acc=${EngineLogLines.metres(decision.accuracy)}"
        is LocationFilterDecision.Accept ->
          "accepted acc=${EngineLogLines.metres(decision.original.accuracy)} step=${EngineLogLines.metres(decision.acceptedStepMeters)}"
      }
    }
  }

  private fun syncMotionStateFromRuntimeFlagsLocked() {
    val mode = if (state.trackingMode == "geofences") TrackingMode.GEOFENCES else TrackingMode.LOCATION
    val coercedMoving = if (mode == TrackingMode.GEOFENCES) false else state.isMoving
    val useSlc = (state.normalizedConfig.valueAt("geolocation.useSignificantChangesOnly") as? Boolean) ?: false
    state = state.copy(isMoving = coercedMoving)
    val phase =
      when {
        !state.enabled -> MotionPhase.DISABLED
        mode == TrackingMode.GEOFENCES -> MotionPhase.GEOFENCES_ONLY
        coercedMoving -> MotionPhase.TRACKING
        else -> MotionPhase.STATIONARY
      }
    motionState =
      motionState.copy(
        enabled = state.enabled,
        trackingMode = mode,
        isMoving = coercedMoving,
        phase = phase,
        significantChangesActive = state.enabled && mode == TrackingMode.LOCATION && useSlc,
      )
  }

  private fun applyMotionInputLocked(input: MotionInput): MotionReduction {
    val wasEnabled = state.enabled
    val wasTrackingMode = state.trackingMode
    val wasPhase = motionState.phase
    var env = motionEnvironment
    if (env.nowElapsedMs == 0L) {
      env = env.copy(nowElapsedMs = clock.nowMs())
    }
    if (env.bootId.isEmpty()) {
      env = env.copy(bootId = bootIdProvider())
    }
    val motionCfg = MotionConfig.from(state.normalizedConfig, startMoving = configuredStartMoving)
    val before = motionState
    val reduction = MotionReducer.reduce(motionState, input, motionCfg, env)
    motionState = reduction.state
    if (EngineLog.current.isEnabled(LogLevel.INFO)) {
      for (line in EngineLogLines.motion(before, reduction.state, input, motionCfg)) EngineLog.info("motion") { line }
    }
    state =
      state.copy(
        enabled = motionState.enabled,
        isMoving = motionState.isMoving,
        trackingMode = motionState.trackingMode.wireValue,
      )
    // Start and stop are the app's decision, whatever was saved.
    if (input is MotionInput.Start || input is MotionInput.StartGeofences || input is MotionInput.Stop) ownsRuntimeFlags = true
    if (ownsRuntimeFlags) persistRuntimeFlagsLocked()

    for (effect in reduction.effects) {
      when (effect) {
        is MotionEffect.EmitEnabledChange -> events.emit(TrackingEvent("enabledchange", effect.enabled))
        is MotionEffect.EmitActivityChange ->
          events.emit(
            TrackingEvent(
              "activitychange",
              mapOf("activity" to effect.activity.type.wireValue, "confidence" to effect.activity.confidence),
            )
          )
        is MotionEffect.EmitProviderChange ->
          events.emit(TrackingEvent("providerchange", mapOf("enabled" to false)))
        is MotionEffect.RecordTransitionFix -> {
          val fix =
            LocationFix(
              latitude = effect.fix.latitude,
              longitude = effect.fix.longitude,
              accuracy = effect.fix.accuracy,
              timestampMs = effect.fix.timestampMs,
              elapsedRealtimeMs = effect.fix.elapsedRealtimeMs,
              isMock = effect.fix.isMock,
              isMoving = effect.isMoving,
            )
          val useSlc = (state.normalizedConfig.valueAt("geolocation.useSignificantChangesOnly") as? Boolean) ?: false
          val activeForFix = state.enabled || wasEnabled
          val modeForFix = if (state.enabled) state.trackingMode else wasTrackingMode
          val continuous = activeForFix && modeForFix == "location" && !useSlc
          var atomicOdoJson: String? = null
          if (continuous) {
            val odoSettings = OdometerSettings.from(state.normalizedConfig)
            odometerState =
              odometerState.accept(
                fix = fix,
                settings = odoSettings,
                isMoving = effect.isMoving,
                currentBootId = bootIdProvider(),
              )
            state = state.copy(odometer = odometerState.total)
            atomicOdoJson = odometerState.toJson()
          }
          if (state.enabled) feedGeofence(fix.latitude, fix.longitude, fix.accuracy, fix.elapsedRealtimeMs, fix.timestampMs)
          val enriched = fix.copy(odometer = odometerState.total, odometerError = odometerState.error)
          val locPayload =
            buildAndMaybePersistFix(
              raw = enriched,
              source = InsertSource.MOTIONCHANGE,
              event = "motionchange",
              requestedPersist = null,
              callExtras = emptyMap(),
              odometerStateJson = atomicOdoJson,
              enabledOverride = activeForFix,
              isMovingOverride = effect.isMoving,
            )
          if (emittedSyntheticTransitionId == effect.transitionId) {
            emittedSyntheticTransitionId = null
          } else {
            val motionPayload = mapOf("isMoving" to effect.isMoving, "location" to locPayload)
            events.emitMotionTransition(location = locPayload, motionChange = motionPayload)
          }
        }
        else -> Unit
      }
    }
    // After the effects, so a transition fix reaches the coordinator before the forced evaluation that follows it.
    if (reduction.effects.any { it is MotionEffect.StopGeofencesAndResetEntryState }) {
      geofenceHook { it.onStopped() }
    } else if (
      (!wasEnabled && state.enabled) ||
        state.trackingMode != wasTrackingMode ||
        (motionState.phase == MotionPhase.STATIONARY && wasPhase != MotionPhase.STATIONARY)
    ) {
      geofenceHook { it.onForce() }
    }
    if (reduction.effects.isNotEmpty()) {
      onMotionEffects?.invoke(reduction.effects, motionState, state.normalizedConfig)
    }
    // After the effects: leaving geofences mode releases its wake sources only once the new mode's are running.
    syncGeofenceHighAccuracyLocked()
    return reduction
  }

  private fun persistOdometerStateLocked() {
    try {
      locationStore?.saveOdometerState(odometerState.toJson(), System.currentTimeMillis())
    } catch (_: Exception) {
      // Best-effort odometer persistence
    }
  }

  @Suppress("UNCHECKED_CAST")
  private fun locationFixFromMap(map: Map<String, Any?>): LocationFix? {
    val coords = map["coords"] as? Map<String, Any?> ?: return null
    val lat = (coords["latitude"] as? Number)?.toDouble() ?: return null
    val lon = (coords["longitude"] as? Number)?.toDouble() ?: return null
    val acc = (coords["accuracy"] as? Number)?.toDouble() ?: return null
    val speed = (coords["speed"] as? Number)?.toDouble()
    val elapsedMs = (map["elapsed_realtime_ms"] as? Number)?.toLong() ?: 0L
    return LocationFix(
      latitude = lat,
      longitude = lon,
      accuracy = acc,
      speed = speed,
      timestampMs = System.currentTimeMillis(),
      elapsedRealtimeMs = elapsedMs,
    )
  }

  private fun persistRuntimeFlagsLocked() {
    val flags = RuntimeFlags(enabled = state.enabled, isMoving = state.isMoving, trackingMode = state.trackingMode)
    try {
      configStore?.saveRuntimeFlags(flags)
    } catch (_: Exception) {
      // Best-effort runtime flag persistence
    }
  }

  override fun close() {
    (timerScheduler as? AutoCloseable)?.close()
    queue.close()
  }
}
