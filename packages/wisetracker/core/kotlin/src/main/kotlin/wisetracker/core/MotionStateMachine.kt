package wisetracker.core

import kotlin.math.max
import kotlin.math.roundToLong

/** The 9 internal phases of the WiseTracker motion state machine (spec §3.1, Phase 2 §2.2). */
enum class MotionPhase(val wireValue: String) {
  DISABLED("disabled"),
  SETTLING("settling"),
  STATIONARY("stationary"),
  TRIGGER_PENDING("triggerPending"),
  STARTING("starting"),
  TRACKING("tracking"),
  STOP_DELAY("stopDelay"),
  STOP_PENDING("stopPending"),
  GEOFENCES_ONLY("geofencesOnly"),
}

enum class TrackingMode(val wireValue: String) {
  LOCATION("location"),
  GEOFENCES("geofences"),
}

enum class LocationAuthLevel(val wireValue: String) {
  DENIED("denied"),
  WHEN_IN_USE("whenInUse"),
  ALWAYS("always"),
}

enum class MotionActivityType(val wireValue: String) {
  STILL("still"),
  WALKING("walking"),
  RUNNING("running"),
  ON_FOOT("on_foot"),
  ON_BICYCLE("on_bicycle"),
  IN_VEHICLE("in_vehicle"),
  UNKNOWN("unknown");

  val isStill: Boolean
    get() = this == STILL

  val isMoving: Boolean
    get() =
      when (this) {
        WALKING, RUNNING, ON_FOOT, ON_BICYCLE, IN_VEHICLE -> true
        STILL, UNKNOWN -> false
      }

  companion object {
    val defaultTriggerActivities: Set<MotionActivityType> =
      setOf(IN_VEHICLE, ON_BICYCLE, ON_FOOT, RUNNING, WALKING)

    fun fromString(raw: String): MotionActivityType =
      when (raw.trim().lowercase()) {
        "still" -> STILL
        "walking" -> WALKING
        "running" -> RUNNING
        "on_foot", "onfoot" -> ON_FOOT
        "on_bicycle", "onbicycle" -> ON_BICYCLE
        "in_vehicle", "invehicle" -> IN_VEHICLE
        else -> UNKNOWN
      }

    fun parseTriggerList(raw: String): Set<MotionActivityType> {
      val out = LinkedHashSet<MotionActivityType>()
      for (part in raw.split(",")) {
        val parsed = fromString(part)
        if (parsed.isMoving) out.add(parsed)
      }
      return out
    }
  }
}

data class MotionActivity(
  val type: MotionActivityType,
  val confidence: Int = 100,
  val timestampMs: Long = 0L,
)

data class MotionAnchor(
  val latitude: Double,
  val longitude: Double,
  val accuracy: Double,
  val timestampMs: Long = 0L,
  val elapsedRealtimeMs: Long = 0L,
  val isMock: Boolean = false,
) {
  companion object {
    fun from(fix: LocationFix): MotionAnchor =
      MotionAnchor(
        latitude = fix.latitude,
        longitude = fix.longitude,
        accuracy = fix.accuracy,
        timestampMs = fix.timestampMs,
        elapsedRealtimeMs = fix.elapsedRealtimeMs,
        isMock = fix.isMock,
      )
  }
}

data class MotionConfig(
  val platform: ConfigPlatform = ConfigPlatform.ANDROID,
  val isMoving: Boolean = false,
  val stationaryRadius: Double = 25.0,
  val stopTimeoutMinutes: Double = 5.0,
  val stopDetectionDelayMinutes: Double = 0.0,
  val motionTriggerDelayMs: Long = 0L,
  val disableStopDetection: Boolean = false,
  val pausesLocationUpdatesAutomatically: Boolean = true,
  val stopOnStationary: Boolean = false,
  val stopAfterElapsedMinutes: Double = 0.0,
  val triggerActivities: Set<MotionActivityType> = MotionActivityType.defaultTriggerActivities,
  val useSignificantChangesOnly: Boolean = false,
  val preventSuspend: Boolean = false,
  val heartbeatIntervalSeconds: Int = -1,
  val notificationSticky: Boolean = false,
  val minimumActivityRecognitionConfidence: Int = 75,
  val schedulerEnabled: Boolean = false,
) {
  val effectiveDisableStopDetection: Boolean
    get() = if (pausesLocationUpdatesAutomatically) disableStopDetection else true

  val effectivePreventSuspend: Boolean
    get() = if (pausesLocationUpdatesAutomatically) preventSuspend else false

  companion object {
    fun defaults(platform: ConfigPlatform): MotionConfig = MotionConfig(platform = platform)

    @Suppress("UNCHECKED_CAST")
    fun from(config: NormalizedConfig, startMoving: Boolean = false, schedulerEnabled: Boolean = false): MotionConfig {
      fun num(key: String, def: Double): Double {
        val v = config.valueAt(key) as? Number ?: return def
        val d = v.toDouble()
        return if (d.isFinite()) d else def
      }

      fun bool(key: String, def: Boolean): Boolean = (config.valueAt(key) as? Boolean) ?: def

      fun intVal(key: String, def: Int): Int = (config.valueAt(key) as? Number)?.toInt() ?: def

      val triggers =
        when (val raw = config.valueAt("activity.triggerActivities")) {
          is String -> MotionActivityType.parseTriggerList(raw)
          is List<*> -> MotionActivityType.parseTriggerList(raw.filterIsInstance<String>().joinToString(","))
          else -> MotionActivityType.defaultTriggerActivities
        }

      val notif = config.valueAt("app.notification") as? Map<String, Any?>
      val sticky = (notif?.get("sticky") as? Boolean) ?: false
      val pausesAuto = bool("geolocation.pausesLocationUpdatesAutomatically", true)

      return MotionConfig(
        platform = config.platform,
        isMoving = startMoving,
        stationaryRadius = num("geolocation.stationaryRadius", 25.0),
        stopTimeoutMinutes = num("activity.stopTimeout", 5.0),
        stopDetectionDelayMinutes = num("activity.stopDetectionDelay", 0.0),
        motionTriggerDelayMs = max(0.0, num("activity.motionTriggerDelay", 0.0)).toLong(),
        disableStopDetection = if (pausesAuto) bool("activity.disableStopDetection", false) else true,
        pausesLocationUpdatesAutomatically = pausesAuto,
        stopOnStationary = bool("activity.stopOnStationary", false),
        stopAfterElapsedMinutes = num("geolocation.stopAfterElapsedMinutes", 0.0),
        triggerActivities = triggers,
        useSignificantChangesOnly = bool("geolocation.useSignificantChangesOnly", false),
        preventSuspend = if (pausesAuto) bool("app.preventSuspend", false) else false,
        heartbeatIntervalSeconds = intVal("app.heartbeatInterval", -1),
        notificationSticky = sticky,
        minimumActivityRecognitionConfidence = intVal("activity.minimumActivityRecognitionConfidence", 75),
        schedulerEnabled = schedulerEnabled,
      )
    }
  }
}

data class MotionEnvironment(
  val authorization: LocationAuthLevel = LocationAuthLevel.ALWAYS,
  val isForeground: Boolean = true,
  val motionPermissionGranted: Boolean = true,
  val nowElapsedMs: Long = 0L,
  val bootId: String = "boot-1",
)

data class MotionState(
  val enabled: Boolean = false,
  val trackingMode: TrackingMode = TrackingMode.LOCATION,
  val isMoving: Boolean = false,
  val phase: MotionPhase = MotionPhase.DISABLED,
  val transitionId: Long = 0L,
  val pendingStopTransitionId: Long? = null,
  val stationaryAnchor: MotionAnchor? = null,
  val lastValidLocation: MotionAnchor? = null,
  val stopAnchor: MotionAnchor? = null,
  val stopTimerToken: Long? = null,
  val stopDeadlineMs: Long? = null,
  val stopBootId: String? = null,
  val motionDelayToken: Long? = null,
  val motionDelayDeadlineMs: Long? = null,
  val elapsedLimitToken: Long? = null,
  val lastActivity: MotionActivity? = null,
  val lastActivityTimeMs: Long? = null,
  val significantChangesActive: Boolean = false,
  val foregroundReady: Boolean = false,
  val pendingExitVerificationTransitionId: Long? = null,
  val nextToken: Long = 1L,
)

sealed class MotionInput {
  data object Start : MotionInput()
  data object StartGeofences : MotionInput()
  data object Stop : MotionInput()
  data class ChangePace(val moving: Boolean) : MotionInput()
  data class ConfigChanged(val previousUseSignificantChangesOnly: Boolean) : MotionInput()
  data class ActivityUpdate(val activity: MotionActivity) : MotionInput()
  data class MotionTriggerDelayFired(val token: Long) : MotionInput()
  data class StopDelayFired(val token: Long) : MotionInput()
  data class StopTimeoutFired(val token: Long) : MotionInput()
  data class ElapsedLimitFired(val token: Long) : MotionInput()
  data class TransitionFixResult(val transitionId: Long, val fix: MotionAnchor?) : MotionInput()
  data class StationaryRegionArmed(val transitionId: Long, val success: Boolean, val anchor: MotionAnchor?) :
    MotionInput()
  data class StationaryExit(val location: MotionAnchor?, val isCurrentRegion: Boolean) : MotionInput()
  data class ExitVerificationFixResult(val transitionId: Long, val fix: MotionAnchor?) : MotionInput()
  data class StreamLocation(val location: MotionAnchor) : MotionInput()
  data object SystemDidPauseLocationUpdates : MotionInput()
  data class ForegroundReady(val transitionId: Long) : MotionInput()
  data class ForegroundDenied(val transitionId: Long) : MotionInput()
  data object PermissionRevoked : MotionInput()
}

sealed class MotionEffect {
  abstract val kind: String

  data class EmitEnabledChange(val enabled: Boolean) : MotionEffect() {
    override val kind: String = "emitEnabledChange:$enabled"
  }
  data class EmitActivityChange(val activity: MotionActivity) : MotionEffect() {
    override val kind: String = "emitActivityChange:${activity.type.wireValue}"
  }
  data class RecordTransitionFix(val fix: MotionAnchor, val isMoving: Boolean, val transitionId: Long) :
    MotionEffect() {
    override val kind: String = "recordTransitionFix:$isMoving"
  }
  data object EmitProviderChange : MotionEffect() {
    override val kind: String = "emitProviderChange"
  }
  data object StartMotionRecognition : MotionEffect() {
    override val kind: String = "startMotionRecognition"
  }
  data object StopMotionRecognition : MotionEffect() {
    override val kind: String = "stopMotionRecognition"
  }
  data class StartTrackingStream(val holdRegularDelivery: Boolean) : MotionEffect() {
    override val kind: String = "startTrackingStream"
  }
  data object ReleaseHeldDelivery : MotionEffect() {
    override val kind: String = "releaseHeldDelivery"
  }
  data object ApplyTrackingConfig : MotionEffect() {
    override val kind: String = "applyTrackingConfig"
  }
  data object KeepUpdatesAtLowPrecision : MotionEffect() {
    override val kind: String = "keepUpdatesAtLowPrecision"
  }
  data object KeepAliveForSettlement : MotionEffect() {
    override val kind: String = "keepAliveForSettlement"
  }
  data object StopTrackingStreamIfNoOtherClients : MotionEffect() {
    override val kind: String = "stopTrackingStreamIfNoOtherClients"
  }
  data class RequestTransitionFix(val transitionId: Long) : MotionEffect() {
    override val kind: String = "requestTransitionFix"
  }
  data object CancelTransitionFix : MotionEffect() {
    override val kind: String = "cancelTransitionFix"
  }
  data class RequestExitVerificationFix(val transitionId: Long) : MotionEffect() {
    override val kind: String = "requestExitVerificationFix"
  }
  data class ArmStationaryRegion(val transitionId: Long, val anchor: MotionAnchor, val radiusMeters: Double) :
    MotionEffect() {
    override val kind: String = "armStationaryRegion"
  }
  data class RemoveStationaryRegion(val ifOwnedBeforeTransitionId: Long) : MotionEffect() {
    override val kind: String = "removeStationaryRegion"
  }
  data object EnsureStationaryRegionActive : MotionEffect() {
    override val kind: String = "ensureStationaryRegionActive"
  }
  data class RetryStationaryAnchor(val transitionId: Long, val keepWakeSource: Boolean) : MotionEffect() {
    override val kind: String = "retryStationaryAnchor"
  }
  data class ScheduleStopDelay(val token: Long, val delayMs: Long) : MotionEffect() {
    override val kind: String = "scheduleStopDelay"
  }
  data class ScheduleStopTimeout(val token: Long, val delayMs: Long) : MotionEffect() {
    override val kind: String = "scheduleStopTimeout"
  }
  data object CancelStopTimer : MotionEffect() {
    override val kind: String = "cancelStopTimer"
  }
  data class ScheduleMotionTriggerDelay(val token: Long, val delayMs: Long) : MotionEffect() {
    override val kind: String = "scheduleMotionTriggerDelay"
  }
  data object CancelMotionTriggerDelay : MotionEffect() {
    override val kind: String = "cancelMotionTriggerDelay"
  }
  data class ScheduleElapsedLimit(val token: Long, val delayMs: Long) : MotionEffect() {
    override val kind: String = "scheduleElapsedLimit"
  }
  data object CancelElapsedLimit : MotionEffect() {
    override val kind: String = "cancelElapsedLimit"
  }
  data object StartSignificantChanges : MotionEffect() {
    override val kind: String = "startSignificantChanges"
  }
  data class StopSignificantChanges(val keepForScheduler: Boolean) : MotionEffect() {
    override val kind: String =
      if (keepForScheduler) "stopSignificantChanges:keep" else "stopSignificantChanges:release"
  }
  data object StartPreventSuspendAndHeartbeat : MotionEffect() {
    override val kind: String = "startPreventSuspendAndHeartbeat"
  }
  data object StopPreventSuspendAndHeartbeat : MotionEffect() {
    override val kind: String = "stopPreventSuspendAndHeartbeat"
  }
  data class RequestForegroundService(val transitionId: Long) : MotionEffect() {
    override val kind: String = "requestForegroundService"
  }
  data object StopForegroundServiceIfNotSticky : MotionEffect() {
    override val kind: String = "stopForegroundServiceIfNotSticky"
  }
  data object EnsureDepartureWakeSources : MotionEffect() {
    override val kind: String = "ensureDepartureWakeSources"
  }
  data object RestoreGeofencesOnly : MotionEffect() {
    override val kind: String = "restoreGeofencesOnly"
  }
  data object StopGeofencesAndResetEntryState : MotionEffect() {
    override val kind: String = "stopGeofencesAndResetEntryState"
  }
}

data class MotionReduction(
  val state: MotionState,
  val effects: List<MotionEffect>,
)

enum class StationaryExitVerdict {
  OUTSIDE,
  INSIDE,
  UNCLEAR,
}

/** Pure departure & stop-detection evaluators shared identically between Kotlin and Swift. */
object MotionEvaluators {
  const val ANDROID_STATIONARY_GEOFENCE_RADIUS_METERS: Double = 150.0
  const val IOS_MIN_STATIONARY_RADIUS_METERS: Double = 25.0
  const val ANDROID_SLC_MIN_STOP_TIMEOUT_MINUTES: Double = 20.0

  fun effectiveStationaryRadius(config: MotionConfig): Double =
    when (config.platform) {
      ConfigPlatform.IOS -> {
        val r = if (config.stationaryRadius.isFinite()) config.stationaryRadius else IOS_MIN_STATIONARY_RADIUS_METERS
        max(IOS_MIN_STATIONARY_RADIUS_METERS, r)
      }
      ConfigPlatform.ANDROID -> ANDROID_STATIONARY_GEOFENCE_RADIUS_METERS
    }

  fun effectiveStopTimeoutMs(config: MotionConfig): Long {
    val raw = if (config.stopTimeoutMinutes.isFinite()) max(0.0, config.stopTimeoutMinutes) else 5.0
    if (config.platform == ConfigPlatform.ANDROID && config.useSignificantChangesOnly) {
      if (raw == 0.0) return 0L
      return (max(ANDROID_SLC_MIN_STOP_TIMEOUT_MINUTES, raw) * 60_000.0).roundToLong()
    }
    return (raw * 60_000.0).roundToLong()
  }

  fun evaluateStationaryExit(
    anchor: MotionAnchor?,
    location: MotionAnchor?,
    radiusMeters: Double,
  ): StationaryExitVerdict {
    if (anchor == null || location == null) return StationaryExitVerdict.UNCLEAR
    val acc = if (location.accuracy.isFinite()) max(0.0, location.accuracy) else 0.0
    val dist = haversineMeters(anchor.latitude, anchor.longitude, location.latitude, location.longitude)
    if (dist - acc > radiusMeters) return StationaryExitVerdict.OUTSIDE
    if (dist + acc < radiusMeters) return StationaryExitVerdict.INSIDE
    return StationaryExitVerdict.UNCLEAR
  }

  /** `still`, `unknown`, missing activity, or missing motion permission NEVER denies a geofence exit. */
  fun isExitDeniedByTriggerActivities(
    activity: MotionActivity?,
    motionPermissionGranted: Boolean,
    triggerActivities: Set<MotionActivityType>,
  ): Boolean {
    if (!motionPermissionGranted || activity == null || !activity.type.isMoving) return false
    return !triggerActivities.contains(activity.type)
  }

  fun hasMovedBeyondStopAnchor(
    stopAnchor: MotionAnchor?,
    location: MotionAnchor,
    thresholdMeters: Double,
  ): Boolean {
    if (stopAnchor == null || location.isMock) return false
    val acc = if (location.accuracy.isFinite()) max(0.0, location.accuracy) else 0.0
    val dist = haversineMeters(stopAnchor.latitude, stopAnchor.longitude, location.latitude, location.longitude)
    return (dist - acc) > thresholdMeters
  }

  fun allowsMovingStart(env: MotionEnvironment): Boolean =
    when (env.authorization) {
      LocationAuthLevel.ALWAYS -> true
      LocationAuthLevel.WHEN_IN_USE -> env.isForeground
      LocationAuthLevel.DENIED -> false
    }
}

private enum class TransitionReason {
  START,
  MANUAL,
  ACTIVITY,
  REGION_EXIT,
  STOP_TIMEOUT,
  TRIGGER_DENIED,
  SYSTEM_PAUSE,
  CONFIG_SWAP,
}

/** Pure, deterministic 2-state / 9-phase motion state machine reducer (spec §3, Phase 2). */
object MotionReducer {
  /** The accuracy of an iOS exit-verification fix good enough to count a position past the radius as a departure. */
  const val ACCURATE_EXIT_FIX_METERS = 20.0

  /** The worst accuracy of a fix that may become the anchor when none is known. */
  const val NEW_ANCHOR_METERS = 100.0

  fun reduce(
    state: MotionState,
    input: MotionInput,
    config: MotionConfig,
    env: MotionEnvironment,
  ): MotionReduction {
    var s = state
    val effects = mutableListOf<MotionEffect>()

    fun usesNormalMotionCycle(cur: MotionState): Boolean =
      cur.enabled && cur.trackingMode == TrackingMode.LOCATION && !cur.significantChangesActive

    fun allocateToken(): Long {
      val t = s.nextToken
      s = s.copy(nextToken = t + 1L)
      return t
    }

    fun beginTransition(): Long {
      if (s.stopTimerToken != null) effects.add(MotionEffect.CancelStopTimer)
      if (s.motionDelayToken != null) effects.add(MotionEffect.CancelMotionTriggerDelay)
      if (s.phase == MotionPhase.STARTING || s.phase == MotionPhase.SETTLING) {
        effects.add(MotionEffect.CancelTransitionFix)
      }
      val nextId = s.transitionId + 1L
      s =
        s.copy(
          transitionId = nextId,
          stopTimerToken = null,
          stopDeadlineMs = null,
          stopBootId = null,
          stopAnchor = null,
          motionDelayToken = null,
          motionDelayDeadlineMs = null,
          pendingStopTransitionId = null,
          pendingExitVerificationTransitionId = null,
        )
      return nextId
    }

    fun armElapsedLimitIfConfigured() {
      if (!config.stopAfterElapsedMinutes.isFinite() || config.stopAfterElapsedMinutes <= 0.0) return
      val token = allocateToken()
      s = s.copy(elapsedLimitToken = token)
      val delayMs = (config.stopAfterElapsedMinutes * 60_000.0).roundToLong()
      effects.add(MotionEffect.ScheduleElapsedLimit(token, delayMs))
    }

    fun enterMoving(reason: TransitionReason) {
      if (!s.enabled || s.trackingMode != TrackingMode.LOCATION) return
      if (!MotionEvaluators.allowsMovingStart(env)) return
      val id = beginTransition()
      s = s.copy(isMoving = true, phase = MotionPhase.STARTING, foregroundReady = false)
      effects.add(MotionEffect.StopPreventSuspendAndHeartbeat)
      if (config.platform == ConfigPlatform.IOS) {
        effects.add(MotionEffect.StartTrackingStream(holdRegularDelivery = true))
        effects.add(MotionEffect.RemoveStationaryRegion(ifOwnedBeforeTransitionId = id))
        effects.add(MotionEffect.RequestTransitionFix(id))
      } else {
        effects.add(MotionEffect.RequestForegroundService(id))
      }
    }

    fun enterStationary(reason: TransitionReason) {
      if (!s.enabled || s.trackingMode != TrackingMode.LOCATION) return
      val id = beginTransition()
      val pendingStop = if (reason == TransitionReason.STOP_TIMEOUT && config.stopOnStationary) id else null
      s =
        s.copy(
          isMoving = false,
          phase = MotionPhase.SETTLING,
          foregroundReady = false,
          pendingStopTransitionId = pendingStop,
        )
      if (config.platform == ConfigPlatform.IOS) {
        effects.add(MotionEffect.KeepAliveForSettlement)
      }
      effects.add(MotionEffect.RequestTransitionFix(id))
    }

    fun beginStopPending() {
      val token = allocateToken()
      val timeoutMs = MotionEvaluators.effectiveStopTimeoutMs(config)
      s =
        s.copy(
          phase = MotionPhase.STOP_PENDING,
          stopTimerToken = token,
          stopAnchor = s.stopAnchor ?: s.lastValidLocation,
          stopDeadlineMs = env.nowElapsedMs + timeoutMs,
          stopBootId = env.bootId,
        )
      if (config.platform == ConfigPlatform.IOS) {
        effects.add(MotionEffect.KeepUpdatesAtLowPrecision)
      }
      effects.add(MotionEffect.ScheduleStopTimeout(token, timeoutMs))
    }

    fun beginStopDetection() {
      if (config.effectiveDisableStopDetection) return
      if (s.lastValidLocation?.isMock == true) return
      if (
        config.platform == ConfigPlatform.IOS &&
          config.stopDetectionDelayMinutes.isFinite() &&
          config.stopDetectionDelayMinutes > 0.0
      ) {
        val token = allocateToken()
        s = s.copy(phase = MotionPhase.STOP_DELAY, stopTimerToken = token, stopAnchor = s.lastValidLocation)
        val delayMs = (config.stopDetectionDelayMinutes * 60_000.0).roundToLong()
        effects.add(MotionEffect.ScheduleStopDelay(token, delayMs))
      } else {
        beginStopPending()
      }
    }

    fun resumeTracking() {
      if (s.stopTimerToken != null) effects.add(MotionEffect.CancelStopTimer)
      s =
        s.copy(
          stopTimerToken = null,
          stopDeadlineMs = null,
          stopBootId = null,
          stopAnchor = null,
          phase = MotionPhase.TRACKING,
        )
      effects.add(MotionEffect.ApplyTrackingConfig)
    }

    fun armMotionDelay() {
      val token = allocateToken()
      s =
        s.copy(
          phase = MotionPhase.TRIGGER_PENDING,
          motionDelayToken = token,
          motionDelayDeadlineMs = env.nowElapsedMs + config.motionTriggerDelayMs,
        )
      effects.add(MotionEffect.ScheduleMotionTriggerDelay(token, config.motionTriggerDelayMs))
    }

    fun cancelMotionDelay() {
      if (s.motionDelayToken != null) effects.add(MotionEffect.CancelMotionTriggerDelay)
      s = s.copy(motionDelayToken = null, motionDelayDeadlineMs = null, phase = MotionPhase.STATIONARY)
    }

    fun handleConfirmedStationaryExit() {
      val denied =
        MotionEvaluators.isExitDeniedByTriggerActivities(
          activity = s.lastActivity,
          motionPermissionGranted = env.motionPermissionGranted,
          triggerActivities = config.triggerActivities,
        )
      if (denied) {
        enterStationary(TransitionReason.TRIGGER_DENIED)
      } else {
        enterMoving(TransitionReason.REGION_EXIT)
      }
    }

    fun performStop() {
      val wasEnabled = s.enabled
      beginTransition()
      if (s.elapsedLimitToken != null) {
        effects.add(MotionEffect.CancelElapsedLimit)
      }
      s =
        s.copy(
          enabled = false,
          isMoving = false,
          phase = MotionPhase.DISABLED,
          significantChangesActive = false,
          foregroundReady = false,
          stationaryAnchor = null,
          elapsedLimitToken = null,
        )
      effects.add(MotionEffect.StopPreventSuspendAndHeartbeat)
      effects.add(MotionEffect.StopMotionRecognition)
      effects.add(MotionEffect.StopTrackingStreamIfNoOtherClients)
      effects.add(MotionEffect.StopSignificantChanges(keepForScheduler = config.schedulerEnabled))
      if (config.platform == ConfigPlatform.ANDROID) {
        effects.add(MotionEffect.StopForegroundServiceIfNotSticky)
      }
      effects.add(MotionEffect.StopGeofencesAndResetEntryState)
      if (wasEnabled) {
        effects.add(MotionEffect.EmitEnabledChange(false))
      }
    }

    when (input) {
      is MotionInput.Start -> {
        if (s.enabled && s.trackingMode == TrackingMode.LOCATION) return MotionReduction(s, emptyList())
        val wasEnabled = s.enabled
        if (wasEnabled) beginTransition()
        s = s.copy(enabled = true, trackingMode = TrackingMode.LOCATION)
        if (!wasEnabled) {
          effects.add(MotionEffect.EmitEnabledChange(true))
          armElapsedLimitIfConfigured()
        }
        if (config.useSignificantChangesOnly) {
          s = s.copy(significantChangesActive = true, isMoving = false, phase = MotionPhase.STATIONARY)
          effects.add(MotionEffect.StartSignificantChanges)
          return MotionReduction(s, effects)
        }
        if (config.platform == ConfigPlatform.ANDROID) {
          effects.add(MotionEffect.StopSignificantChanges(keepForScheduler = false))
        }
        if (env.motionPermissionGranted) {
          effects.add(MotionEffect.StartMotionRecognition)
        }
        if (config.isMoving) {
          val beforeTid = s.transitionId
          enterMoving(TransitionReason.START)
          if (s.transitionId == beforeTid) {
            enterStationary(TransitionReason.START)
          }
        } else {
          enterStationary(TransitionReason.START)
        }
        return MotionReduction(s, effects)
      }

      is MotionInput.StartGeofences -> {
        val wasEnabled = s.enabled
        val wasLocationMode = s.enabled && s.trackingMode == TrackingMode.LOCATION
        val id = beginTransition()
        if (wasLocationMode) {
          effects.add(MotionEffect.StopPreventSuspendAndHeartbeat)
          effects.add(MotionEffect.StopMotionRecognition)
          effects.add(MotionEffect.StopTrackingStreamIfNoOtherClients)
          effects.add(MotionEffect.RemoveStationaryRegion(ifOwnedBeforeTransitionId = id))
          effects.add(MotionEffect.StopSignificantChanges(keepForScheduler = false))
          if (config.platform == ConfigPlatform.ANDROID) {
            effects.add(MotionEffect.StopForegroundServiceIfNotSticky)
          }
        } else if (config.platform == ConfigPlatform.ANDROID) {
          effects.add(MotionEffect.StopSignificantChanges(keepForScheduler = false))
        }
        s =
          s.copy(
            enabled = true,
            trackingMode = TrackingMode.GEOFENCES,
            isMoving = false,
            phase = MotionPhase.GEOFENCES_ONLY,
            significantChangesActive = false,
            foregroundReady = false,
          )
        effects.add(MotionEffect.RestoreGeofencesOnly)
        if (!wasEnabled) effects.add(MotionEffect.EmitEnabledChange(true))
        return MotionReduction(s, effects)
      }

      is MotionInput.Stop -> {
        performStop()
        return MotionReduction(s, effects)
      }

      is MotionInput.ChangePace -> {
        if (!usesNormalMotionCycle(s) || input.moving == s.isMoving) {
          return MotionReduction(s, emptyList())
        }
        if (input.moving) enterMoving(TransitionReason.MANUAL) else enterStationary(TransitionReason.MANUAL)
        return MotionReduction(s, effects)
      }

      is MotionInput.ConfigChanged -> {
        if (!s.enabled || s.trackingMode != TrackingMode.LOCATION) return MotionReduction(s, emptyList())
        if (input.previousUseSignificantChangesOnly == config.useSignificantChangesOnly) {
          return MotionReduction(s, emptyList())
        }
        if (config.useSignificantChangesOnly) {
          beginTransition()
          s =
            s.copy(
              significantChangesActive = true,
              foregroundReady = false,
              phase = if (s.isMoving) MotionPhase.TRACKING else MotionPhase.STATIONARY,
            )
          effects.add(MotionEffect.StopMotionRecognition)
          effects.add(MotionEffect.StopTrackingStreamIfNoOtherClients)
          if (config.platform == ConfigPlatform.ANDROID) {
            effects.add(MotionEffect.StopForegroundServiceIfNotSticky)
          }
          effects.add(MotionEffect.StartSignificantChanges)
        } else {
          s = s.copy(significantChangesActive = false)
          effects.add(MotionEffect.StopSignificantChanges(keepForScheduler = false))
          if (env.motionPermissionGranted) {
            effects.add(MotionEffect.StartMotionRecognition)
          }
          if (s.isMoving) {
            val beforeTid = s.transitionId
            enterMoving(TransitionReason.CONFIG_SWAP)
            if (s.transitionId == beforeTid) {
              enterStationary(TransitionReason.CONFIG_SWAP)
            }
          } else {
            enterStationary(TransitionReason.CONFIG_SWAP)
          }
        }
        return MotionReduction(s, effects)
      }

      is MotionInput.ActivityUpdate -> {
        val activity = input.activity
        val prevTs = s.lastActivityTimeMs
        if (prevTs != null && activity.timestampMs < prevTs) {
          return MotionReduction(s, emptyList())
        }
        val changed = s.lastActivity?.type != activity.type
        s = s.copy(lastActivity = activity, lastActivityTimeMs = activity.timestampMs)
        if (changed) effects.add(MotionEffect.EmitActivityChange(activity))
        if (!usesNormalMotionCycle(s)) return MotionReduction(s, effects)

        when (s.phase) {
          MotionPhase.TRACKING -> {
            if (activity.type.isStill && !config.effectiveDisableStopDetection) {
              beginStopDetection()
            }
          }
          MotionPhase.STOP_DELAY -> {
            if (activity.type.isMoving) resumeTracking()
          }
          MotionPhase.STOP_PENDING -> {
            val deadline = s.stopDeadlineMs
            if (activity.type.isMoving) {
              resumeTracking()
            } else if (deadline != null && s.stopBootId == env.bootId && env.nowElapsedMs >= deadline) {
              enterStationary(TransitionReason.STOP_TIMEOUT)
            }
          }
          MotionPhase.TRIGGER_PENDING -> {
            when {
              activity.type.isStill -> cancelMotionDelay()
              activity.type.isMoving && !config.triggerActivities.contains(activity.type) -> {
                cancelMotionDelay()
                enterStationary(TransitionReason.TRIGGER_DENIED)
              }
            }
          }
          MotionPhase.STATIONARY -> {
            if (activity.type.isMoving) {
              when {
                !config.triggerActivities.contains(activity.type) -> {
                  if (config.platform == ConfigPlatform.ANDROID) {
                    enterStationary(TransitionReason.TRIGGER_DENIED)
                  }
                }
                config.platform == ConfigPlatform.ANDROID && config.motionTriggerDelayMs > 0L -> armMotionDelay()
                config.platform == ConfigPlatform.IOS && config.effectivePreventSuspend -> {
                  val radius = MotionEvaluators.effectiveStationaryRadius(config)
                  val verdict =
                    MotionEvaluators.evaluateStationaryExit(
                      anchor = s.stationaryAnchor,
                      location = s.lastValidLocation,
                      radiusMeters = radius,
                    )
                  if (verdict == StationaryExitVerdict.OUTSIDE) {
                    enterMoving(TransitionReason.ACTIVITY)
                  } else {
                    val verifyId = allocateToken()
                    s = s.copy(pendingExitVerificationTransitionId = verifyId)
                    effects.add(MotionEffect.RequestExitVerificationFix(verifyId))
                  }
                }
                else -> enterMoving(TransitionReason.ACTIVITY)
              }
            }
          }
          else -> Unit
        }
        return MotionReduction(s, effects)
      }

      is MotionInput.MotionTriggerDelayFired -> {
        if (s.phase != MotionPhase.TRIGGER_PENDING || s.motionDelayToken != input.token) {
          return MotionReduction(s, emptyList())
        }
        s = s.copy(motionDelayToken = null, motionDelayDeadlineMs = null)
        val act = s.lastActivity
        if (act != null && act.type.isMoving && config.triggerActivities.contains(act.type)) {
          enterMoving(TransitionReason.ACTIVITY)
        } else {
          s = s.copy(phase = MotionPhase.STATIONARY)
        }
        return MotionReduction(s, effects)
      }

      is MotionInput.StopDelayFired -> {
        if (s.phase != MotionPhase.STOP_DELAY || s.stopTimerToken != input.token) {
          return MotionReduction(s, emptyList())
        }
        if (s.lastActivity?.type?.isMoving == true) {
          resumeTracking()
          return MotionReduction(s, effects)
        }
        beginStopPending()
        return MotionReduction(s, effects)
      }

      is MotionInput.StopTimeoutFired -> {
        if (s.phase != MotionPhase.STOP_PENDING || s.stopTimerToken != input.token) {
          return MotionReduction(s, emptyList())
        }
        if (s.lastActivity?.type?.isMoving == true) {
          resumeTracking()
          return MotionReduction(s, effects)
        }
        if (s.stopBootId != null && s.stopBootId != env.bootId) {
          beginStopPending()
          return MotionReduction(s, effects)
        }
        val deadline = s.stopDeadlineMs
        if (deadline != null && env.nowElapsedMs < deadline) {
          effects.add(MotionEffect.ScheduleStopTimeout(input.token, deadline - env.nowElapsedMs))
          return MotionReduction(s, effects)
        }
        enterStationary(TransitionReason.STOP_TIMEOUT)
        return MotionReduction(s, effects)
      }

      is MotionInput.ElapsedLimitFired -> {
        if (!s.enabled || s.elapsedLimitToken != input.token) return MotionReduction(s, emptyList())
        performStop()
        return MotionReduction(s, effects)
      }

      is MotionInput.ForegroundReady -> {
        if (s.phase != MotionPhase.STARTING || s.transitionId != input.transitionId) {
          return MotionReduction(s, emptyList())
        }
        s = s.copy(foregroundReady = true)
        effects.add(MotionEffect.RemoveStationaryRegion(ifOwnedBeforeTransitionId = input.transitionId))
        if (env.motionPermissionGranted) effects.add(MotionEffect.StartMotionRecognition)
        effects.add(MotionEffect.RequestTransitionFix(input.transitionId))
        return MotionReduction(s, effects)
      }

      is MotionInput.ForegroundDenied -> {
        if (s.phase != MotionPhase.STARTING || s.transitionId != input.transitionId) {
          return MotionReduction(s, emptyList())
        }
        effects.add(MotionEffect.EnsureDepartureWakeSources)
        return MotionReduction(s, effects)
      }

      is MotionInput.TransitionFixResult -> {
        if (s.transitionId != input.transitionId || (s.phase != MotionPhase.STARTING && s.phase != MotionPhase.SETTLING)) {
          return MotionReduction(s, emptyList())
        }
        val fix = input.fix
        if (fix != null) {
          s = s.copy(lastValidLocation = fix)
          effects.add(MotionEffect.RecordTransitionFix(fix, s.isMoving, input.transitionId))
        }

        if (s.phase == MotionPhase.STARTING) {
          s = s.copy(phase = MotionPhase.TRACKING)
          if (config.platform == ConfigPlatform.IOS) {
            effects.add(MotionEffect.ReleaseHeldDelivery)
          } else {
            effects.add(MotionEffect.StartTrackingStream(holdRegularDelivery = false))
          }
          if (s.lastActivity?.type?.isStill == true && !config.effectiveDisableStopDetection) {
            beginStopDetection()
          }
          return MotionReduction(s, effects)
        }

        if (s.pendingStopTransitionId == input.transitionId) {
          performStop()
          return MotionReduction(s, effects)
        }

        val anchor = fix ?: s.lastValidLocation
        if (anchor == null) {
          effects.add(MotionEffect.RetryStationaryAnchor(input.transitionId, keepWakeSource = true))
          return MotionReduction(s, effects)
        }
        val radius = MotionEvaluators.effectiveStationaryRadius(config)
        effects.add(MotionEffect.ArmStationaryRegion(input.transitionId, anchor, radius))
        return MotionReduction(s, effects)
      }

      is MotionInput.StationaryRegionArmed -> {
        if (
          config.platform == ConfigPlatform.IOS &&
            s.transitionId == input.transitionId &&
            s.phase == MotionPhase.STATIONARY
        ) {
          // Completion of a re-arm at a wake fix. The anchor is already set; a failure left no region around it, so ask
          // for one again (the executor has dropped the stale region and its identifier).
          if (!input.success) effects.add(MotionEffect.EnsureStationaryRegionActive)
          return MotionReduction(s, effects)
        }
        if (s.transitionId != input.transitionId || s.phase != MotionPhase.SETTLING) {
          return MotionReduction(s, emptyList())
        }
        if (!input.success) {
          effects.add(MotionEffect.RetryStationaryAnchor(input.transitionId, keepWakeSource = true))
          return MotionReduction(s, effects)
        }
        s = s.copy(phase = MotionPhase.STATIONARY, stationaryAnchor = input.anchor ?: s.lastValidLocation)
        effects.add(MotionEffect.StopTrackingStreamIfNoOtherClients)
        if (config.platform == ConfigPlatform.ANDROID) {
          effects.add(MotionEffect.StopForegroundServiceIfNotSticky)
        }
        if (
          (config.platform == ConfigPlatform.IOS && config.effectivePreventSuspend) ||
            (config.platform == ConfigPlatform.ANDROID && config.heartbeatIntervalSeconds >= 60)
        ) {
          effects.add(MotionEffect.StartPreventSuspendAndHeartbeat)
        }
        return MotionReduction(s, effects)
      }

      is MotionInput.StationaryExit -> {
        if (!usesNormalMotionCycle(s) || s.isMoving || !input.isCurrentRegion) {
          return MotionReduction(s, emptyList())
        }
        if (s.phase != MotionPhase.STATIONARY && s.phase != MotionPhase.TRIGGER_PENDING) {
          return MotionReduction(s, emptyList())
        }
        val radius = MotionEvaluators.effectiveStationaryRadius(config)
        when (MotionEvaluators.evaluateStationaryExit(s.stationaryAnchor, input.location, radius)) {
          StationaryExitVerdict.OUTSIDE -> handleConfirmedStationaryExit()
          StationaryExitVerdict.INSIDE -> effects.add(MotionEffect.EnsureStationaryRegionActive)
          StationaryExitVerdict.UNCLEAR -> {
            val verifyId = allocateToken()
            s = s.copy(pendingExitVerificationTransitionId = verifyId)
            effects.add(MotionEffect.RequestExitVerificationFix(verifyId))
          }
        }
        return MotionReduction(s, effects)
      }

      is MotionInput.ExitVerificationFixResult -> {
        if (s.pendingExitVerificationTransitionId != input.transitionId) {
          return MotionReduction(s, emptyList())
        }
        s = s.copy(pendingExitVerificationTransitionId = null)
        if (!usesNormalMotionCycle(s) || s.isMoving) return MotionReduction(s, emptyList())
        if (s.phase != MotionPhase.STATIONARY && s.phase != MotionPhase.TRIGGER_PENDING) {
          return MotionReduction(s, emptyList())
        }
        if (input.fix != null) {
          s = s.copy(lastValidLocation = input.fix)
        }
        val radius = MotionEvaluators.effectiveStationaryRadius(config)
        val verdict = MotionEvaluators.evaluateStationaryExit(s.stationaryAnchor, input.fix, radius)
        // iOS: this fix was asked for at high accuracy after the phone left its region. An accurate fix beyond the radius
        // is a departure; re-anchoring there instead moved the region along with the walker and a short walk never
        // departed (distance less accuracy only clears the radius once the walk is radius plus accuracy away).
        val verifyFix = input.fix
        val verifyAnchor = s.stationaryAnchor
        val accurateBeyondRadius =
          config.platform == ConfigPlatform.IOS && verdict == StationaryExitVerdict.UNCLEAR &&
            verifyFix != null && verifyAnchor != null &&
            verifyFix.accuracy.isFinite() && maxOf(0.0, verifyFix.accuracy) <= ACCURATE_EXIT_FIX_METERS &&
            haversineMeters(verifyAnchor.latitude, verifyAnchor.longitude, verifyFix.latitude, verifyFix.longitude) > radius
        when (if (accurateBeyondRadius) StationaryExitVerdict.OUTSIDE else verdict) {
          StationaryExitVerdict.OUTSIDE -> handleConfirmedStationaryExit()
          StationaryExitVerdict.INSIDE,
          StationaryExitVerdict.UNCLEAR -> {
            val fix = input.fix
            if (config.platform == ConfigPlatform.IOS && fix != null) {
              // iOS reports a region exit once and not again until the phone re-enters the region, so after any wake the
              // phone must end up with a region armed around its current fix (or moving). A fix that does not clearly
              // put the phone outside (distance - accuracy > radius) is no proof of a departure: poor fixes (about 65 m
              // or worse from significant changes, indoors) would otherwise start minutes of GPS on nearly every wake.
              // Re-anchor at the fix and arm a fresh region, wide enough to cover the fix's own uncertainty.
              // A fresh transition id gives a fresh region identifier: the old region is replaced once the new one is armed.
              val fixAccuracy = if (fix.accuracy.isFinite()) maxOf(0.0, fix.accuracy) else 0.0
              s = s.copy(stationaryAnchor = fix, transitionId = s.transitionId + 1)
              effects.add(MotionEffect.ArmStationaryRegion(s.transitionId, fix, maxOf(radius, fixAccuracy)))
            } else {
              // A restarted process knows no anchor (coordinates are not saved), and without one no fix could ever
              // prove a departure: the first usable fix becomes the anchor for the next check.
              if (s.stationaryAnchor == null && fix != null && fix.accuracy.isFinite() && fix.accuracy <= NEW_ANCHOR_METERS) {
                s = s.copy(stationaryAnchor = fix)
              }
              effects.add(MotionEffect.EnsureStationaryRegionActive)
            }
          }
        }
        return MotionReduction(s, effects)
      }

      is MotionInput.StreamLocation -> {
        s = s.copy(lastValidLocation = input.location)
        val stationaryAnchor = s.stationaryAnchor
        if (
          config.platform == ConfigPlatform.IOS &&
            usesNormalMotionCycle(s) &&
            s.phase == MotionPhase.STATIONARY &&
            !s.isMoving &&
            s.pendingExitVerificationTransitionId == null &&
            stationaryAnchor != null
        ) {
          // A significant-change fix (the stream is off while stationary) is a wake source too: far from the anchor is a
          // departure, in doubt asks for a fresh fix.
          val radius = MotionEvaluators.effectiveStationaryRadius(config)
          when (MotionEvaluators.evaluateStationaryExit(stationaryAnchor, input.location, radius)) {
            StationaryExitVerdict.OUTSIDE -> handleConfirmedStationaryExit()
            StationaryExitVerdict.UNCLEAR -> {
              val verifyId = allocateToken()
              s = s.copy(pendingExitVerificationTransitionId = verifyId)
              effects.add(MotionEffect.RequestExitVerificationFix(verifyId))
            }
            StationaryExitVerdict.INSIDE -> effects.add(MotionEffect.EnsureStationaryRegionActive)
          }
          return MotionReduction(s, effects)
        }
        if (!usesNormalMotionCycle(s) || s.phase != MotionPhase.STOP_PENDING) {
          return MotionReduction(s, emptyList())
        }
        val threshold = MotionEvaluators.effectiveStationaryRadius(config)
        val deadline = s.stopDeadlineMs
        if (MotionEvaluators.hasMovedBeyondStopAnchor(s.stopAnchor, input.location, threshold)) {
          resumeTracking()
        } else if (deadline != null && s.stopBootId == env.bootId && env.nowElapsedMs >= deadline) {
          enterStationary(TransitionReason.STOP_TIMEOUT)
        }
        return MotionReduction(s, effects)
      }

      is MotionInput.SystemDidPauseLocationUpdates -> {
        if (
          config.platform != ConfigPlatform.IOS ||
            !usesNormalMotionCycle(s) ||
            !s.isMoving ||
            !config.effectiveDisableStopDetection
        ) {
          return MotionReduction(s, emptyList())
        }
        enterStationary(TransitionReason.SYSTEM_PAUSE)
        return MotionReduction(s, effects)
      }

      is MotionInput.PermissionRevoked -> {
        if (s.enabled) {
          beginTransition()
          val nextPhase =
            if (s.trackingMode == TrackingMode.GEOFENCES) MotionPhase.GEOFENCES_ONLY else MotionPhase.STATIONARY
          s = s.copy(isMoving = false, phase = nextPhase, foregroundReady = false)
          effects.add(MotionEffect.StopTrackingStreamIfNoOtherClients)
          if (config.platform == ConfigPlatform.ANDROID) {
            effects.add(MotionEffect.StopForegroundServiceIfNotSticky)
          }
        }
        effects.add(MotionEffect.EmitProviderChange)
        return MotionReduction(s, effects)
      }
    }
  }
}
