import Foundation

/// The 9 internal phases of the WiseTracker motion state machine (spec §3.1, Phase 2 §2.2).
public enum MotionPhase: String, Sendable, Equatable, CaseIterable {
  case disabled
  case settling
  case stationary
  case triggerPending
  case starting
  case tracking
  case stopDelay
  case stopPending
  case geofencesOnly
}

public enum TrackingMode: String, Sendable, Equatable {
  case location
  case geofences
}

public enum LocationAuthLevel: String, Sendable, Equatable {
  case denied
  case whenInUse
  case always
}

public enum MotionActivityType: String, Sendable, Equatable, CaseIterable {
  case still = "still"
  case walking = "walking"
  case running = "running"
  case onFoot = "on_foot"
  case onBicycle = "on_bicycle"
  case inVehicle = "in_vehicle"
  case unknown = "unknown"

  public var isStill: Bool { self == .still }

  public var isMoving: Bool {
    switch self {
    case .walking, .running, .onFoot, .onBicycle, .inVehicle: return true
    case .still, .unknown: return false
    }
  }

  public static let defaultTriggerActivities: Set<MotionActivityType> = [
    .inVehicle, .onBicycle, .onFoot, .running, .walking,
  ]

  public static func fromString(_ raw: String) -> MotionActivityType {
    let normalized = raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    switch normalized {
    case "still": return .still
    case "walking": return .walking
    case "running": return .running
    case "on_foot", "onfoot": return .onFoot
    case "on_bicycle", "onbicycle": return .onBicycle
    case "in_vehicle", "invehicle": return .inVehicle
    default: return .unknown
    }
  }

  public static func parseTriggerList(_ raw: String) -> Set<MotionActivityType> {
    let parts = raw.split(separator: ",").map { String($0) }
    var out: Set<MotionActivityType> = []
    for p in parts {
      let parsed = fromString(p)
      if parsed.isMoving {
        out.insert(parsed)
      }
    }
    return out
  }
}

public struct MotionActivity: Sendable, Equatable {
  public var type: MotionActivityType
  public var confidence: Int
  public var timestampMs: Int64

  public init(type: MotionActivityType, confidence: Int = 100, timestampMs: Int64 = 0) {
    self.type = type
    self.confidence = confidence
    self.timestampMs = timestampMs
  }
}

public struct MotionAnchor: Sendable, Equatable {
  public var latitude: Double
  public var longitude: Double
  public var accuracy: Double
  public var timestampMs: Int64
  public var elapsedRealtimeMs: Int64
  public var isMock: Bool

  public init(
    latitude: Double,
    longitude: Double,
    accuracy: Double,
    timestampMs: Int64 = 0,
    elapsedRealtimeMs: Int64 = 0,
    isMock: Bool = false
  ) {
    self.latitude = latitude
    self.longitude = longitude
    self.accuracy = accuracy
    self.timestampMs = timestampMs
    self.elapsedRealtimeMs = elapsedRealtimeMs
    self.isMock = isMock
  }

  public static func from(fix: LocationFix) -> MotionAnchor {
    MotionAnchor(
      latitude: fix.latitude,
      longitude: fix.longitude,
      accuracy: fix.accuracy,
      timestampMs: fix.timestampMs,
      elapsedRealtimeMs: fix.elapsedRealtimeMs,
      isMock: fix.isMock
    )
  }
}

public struct MotionConfig: Sendable, Equatable {
  public var platform: ConfigPlatform
  public var isMoving: Bool
  public var stationaryRadius: Double
  public var stopTimeoutMinutes: Double
  public var stopDetectionDelayMinutes: Double
  public var motionTriggerDelayMs: Int64
  public var disableStopDetection: Bool
  public var pausesLocationUpdatesAutomatically: Bool
  public var stopOnStationary: Bool
  public var stopAfterElapsedMinutes: Double
  public var triggerActivities: Set<MotionActivityType>
  public var useSignificantChangesOnly: Bool
  public var preventSuspend: Bool
  public var heartbeatIntervalSeconds: Int
  public var notificationSticky: Bool
  public var minimumActivityRecognitionConfidence: Int
  public var schedulerEnabled: Bool

  public init(
    platform: ConfigPlatform = .ios,
    isMoving: Bool = false,
    stationaryRadius: Double = 25.0,
    stopTimeoutMinutes: Double = 5.0,
    stopDetectionDelayMinutes: Double = 0.0,
    motionTriggerDelayMs: Int64 = 0,
    disableStopDetection: Bool = false,
    pausesLocationUpdatesAutomatically: Bool = true,
    stopOnStationary: Bool = false,
    stopAfterElapsedMinutes: Double = 0.0,
    triggerActivities: Set<MotionActivityType> = MotionActivityType.defaultTriggerActivities,
    useSignificantChangesOnly: Bool = false,
    preventSuspend: Bool = false,
    heartbeatIntervalSeconds: Int = -1,
    notificationSticky: Bool = false,
    minimumActivityRecognitionConfidence: Int = 75,
    schedulerEnabled: Bool = false
  ) {
    self.platform = platform
    self.isMoving = isMoving
    self.stationaryRadius = stationaryRadius
    self.stopTimeoutMinutes = stopTimeoutMinutes
    self.stopDetectionDelayMinutes = stopDetectionDelayMinutes
    self.motionTriggerDelayMs = motionTriggerDelayMs
    self.pausesLocationUpdatesAutomatically = pausesLocationUpdatesAutomatically
    self.disableStopDetection = pausesLocationUpdatesAutomatically ? disableStopDetection : true
    self.stopOnStationary = stopOnStationary
    self.stopAfterElapsedMinutes = stopAfterElapsedMinutes
    self.triggerActivities = triggerActivities
    self.useSignificantChangesOnly = useSignificantChangesOnly
    self.preventSuspend = pausesLocationUpdatesAutomatically ? preventSuspend : false
    self.heartbeatIntervalSeconds = heartbeatIntervalSeconds
    self.notificationSticky = notificationSticky
    self.minimumActivityRecognitionConfidence = minimumActivityRecognitionConfidence
    self.schedulerEnabled = schedulerEnabled
  }

  public var effectiveDisableStopDetection: Bool {
    pausesLocationUpdatesAutomatically ? disableStopDetection : true
  }

  public var effectivePreventSuspend: Bool {
    pausesLocationUpdatesAutomatically ? preventSuspend : false
  }

  public static func defaults(platform: ConfigPlatform) -> MotionConfig {
    MotionConfig(platform: platform)
  }

  public static func from(config: NormalizedConfig, startMoving: Bool = false, schedulerEnabled: Bool = false) -> MotionConfig {
    func num(_ key: String, default def: Double) -> Double {
      switch config.value(at: key) {
      case .int(let i): return Double(i)
      case .double(let d) where d.isFinite: return d
      default: return def
      }
    }
    func bool(_ key: String, default def: Bool) -> Bool {
      if case .bool(let b) = config.value(at: key) { return b }
      return def
    }
    func int(_ key: String, default def: Int) -> Int {
      if case .int(let i) = config.value(at: key) { return i }
      if case .double(let d) = config.value(at: key), d.isFinite {
        return MotionEvaluators.clampToInt(d)
      }
      return def
    }

    let triggers: Set<MotionActivityType>
    if case .string(let s) = config.value(at: "activity.triggerActivities") {
      triggers = MotionActivityType.parseTriggerList(s)
    } else if case .array(let arr) = config.value(at: "activity.triggerActivities") {
      let joined = arr.compactMap { if case .string(let s) = $0 { return s } else { return nil } }.joined(separator: ",")
      triggers = MotionActivityType.parseTriggerList(joined)
    } else {
      triggers = MotionActivityType.defaultTriggerActivities
    }

    var sticky = false
    if case .object(let notif) = config.value(at: "app.notification"),
      case .bool(let s) = notif["sticky"]
    {
      sticky = s
    }

    return MotionConfig(
      platform: config.platform,
      isMoving: startMoving,
      stationaryRadius: num("geolocation.stationaryRadius", default: 25.0),
      stopTimeoutMinutes: num("activity.stopTimeout", default: 5.0),
      stopDetectionDelayMinutes: num("activity.stopDetectionDelay", default: 0.0),
      motionTriggerDelayMs: MotionEvaluators.clampToInt64(max(0.0, num("activity.motionTriggerDelay", default: 0.0))),
      disableStopDetection: bool("activity.disableStopDetection", default: false),
      pausesLocationUpdatesAutomatically: bool("geolocation.pausesLocationUpdatesAutomatically", default: true),
      stopOnStationary: bool("activity.stopOnStationary", default: false),
      stopAfterElapsedMinutes: num("geolocation.stopAfterElapsedMinutes", default: 0.0),
      triggerActivities: triggers,
      useSignificantChangesOnly: bool("geolocation.useSignificantChangesOnly", default: false),
      preventSuspend: bool("app.preventSuspend", default: false),
      heartbeatIntervalSeconds: int("app.heartbeatInterval", default: -1),
      notificationSticky: sticky,
      minimumActivityRecognitionConfidence: int("activity.minimumActivityRecognitionConfidence", default: 75),
      schedulerEnabled: schedulerEnabled
    )
  }
}

public struct MotionEnvironment: Sendable, Equatable {
  public var authorization: LocationAuthLevel
  public var isForeground: Bool
  public var motionPermissionGranted: Bool
  public var nowElapsedMs: Int64
  public var bootId: String

  public init(
    authorization: LocationAuthLevel = .always,
    isForeground: Bool = true,
    motionPermissionGranted: Bool = true,
    nowElapsedMs: Int64 = 0,
    bootId: String = "boot-1"
  ) {
    self.authorization = authorization
    self.isForeground = isForeground
    self.motionPermissionGranted = motionPermissionGranted
    self.nowElapsedMs = nowElapsedMs
    self.bootId = bootId
  }
}

public struct MotionState: Sendable, Equatable {
  public var enabled: Bool
  public var trackingMode: TrackingMode
  public var isMoving: Bool
  public var phase: MotionPhase
  public var transitionId: Int64
  public var pendingStopTransitionId: Int64?
  public var stationaryAnchor: MotionAnchor?
  public var lastValidLocation: MotionAnchor?
  public var stopAnchor: MotionAnchor?
  public var stopTimerToken: Int64?
  public var stopDeadlineMs: Int64?
  public var stopBootId: String?
  public var motionDelayToken: Int64?
  public var motionDelayDeadlineMs: Int64?
  public var elapsedLimitToken: Int64?
  public var lastActivity: MotionActivity?
  public var lastActivityTimeMs: Int64?
  public var significantChangesActive: Bool
  public var foregroundReady: Bool
  public var pendingExitVerificationTransitionId: Int64?
  public var nextToken: Int64

  public init(
    enabled: Bool = false,
    trackingMode: TrackingMode = .location,
    isMoving: Bool = false,
    phase: MotionPhase = .disabled,
    transitionId: Int64 = 0,
    pendingStopTransitionId: Int64? = nil,
    stationaryAnchor: MotionAnchor? = nil,
    lastValidLocation: MotionAnchor? = nil,
    stopAnchor: MotionAnchor? = nil,
    stopTimerToken: Int64? = nil,
    stopDeadlineMs: Int64? = nil,
    stopBootId: String? = nil,
    motionDelayToken: Int64? = nil,
    motionDelayDeadlineMs: Int64? = nil,
    elapsedLimitToken: Int64? = nil,
    lastActivity: MotionActivity? = nil,
    lastActivityTimeMs: Int64? = nil,
    significantChangesActive: Bool = false,
    foregroundReady: Bool = false,
    pendingExitVerificationTransitionId: Int64? = nil,
    nextToken: Int64 = 1
  ) {
    self.enabled = enabled
    self.trackingMode = trackingMode
    self.isMoving = isMoving
    self.phase = phase
    self.transitionId = transitionId
    self.pendingStopTransitionId = pendingStopTransitionId
    self.stationaryAnchor = stationaryAnchor
    self.lastValidLocation = lastValidLocation
    self.stopAnchor = stopAnchor
    self.stopTimerToken = stopTimerToken
    self.stopDeadlineMs = stopDeadlineMs
    self.stopBootId = stopBootId
    self.motionDelayToken = motionDelayToken
    self.motionDelayDeadlineMs = motionDelayDeadlineMs
    self.elapsedLimitToken = elapsedLimitToken
    self.lastActivity = lastActivity
    self.lastActivityTimeMs = lastActivityTimeMs
    self.significantChangesActive = significantChangesActive
    self.foregroundReady = foregroundReady
    self.pendingExitVerificationTransitionId = pendingExitVerificationTransitionId
    self.nextToken = nextToken
  }
}

public enum MotionInput: Sendable, Equatable {
  case start
  case startGeofences
  case stop
  case changePace(moving: Bool)
  case configChanged(previousUseSignificantChangesOnly: Bool)
  case activityUpdate(MotionActivity)
  case motionTriggerDelayFired(token: Int64)
  case stopDelayFired(token: Int64)
  case stopTimeoutFired(token: Int64)
  case elapsedLimitFired(token: Int64)
  case transitionFixResult(transitionId: Int64, fix: MotionAnchor?)
  case stationaryRegionArmed(transitionId: Int64, success: Bool, anchor: MotionAnchor?)
  case stationaryExit(location: MotionAnchor?, isCurrentRegion: Bool)
  case exitVerificationFixResult(transitionId: Int64, fix: MotionAnchor?)
  case streamLocation(MotionAnchor)
  case systemDidPauseLocationUpdates
  case foregroundReady(transitionId: Int64)
  case foregroundDenied(transitionId: Int64)
  case permissionRevoked
}

public enum MotionEffect: Sendable, Equatable {
  case emitEnabledChange(Bool)
  case emitActivityChange(MotionActivity)
  case recordTransitionFix(fix: MotionAnchor, isMoving: Bool, transitionId: Int64)
  case emitProviderChange
  case startMotionRecognition
  case stopMotionRecognition
  case startTrackingStream(holdRegularDelivery: Bool)
  case releaseHeldDelivery
  case applyTrackingConfig
  case keepUpdatesAtLowPrecision
  case keepAliveForSettlement
  case stopTrackingStreamIfNoOtherClients
  case requestTransitionFix(transitionId: Int64)
  case cancelTransitionFix
  case requestExitVerificationFix(transitionId: Int64)
  case armStationaryRegion(transitionId: Int64, anchor: MotionAnchor, radiusMeters: Double)
  case removeStationaryRegion(ifOwnedBeforeTransitionId: Int64)
  case ensureStationaryRegionActive
  case retryStationaryAnchor(transitionId: Int64, keepWakeSource: Bool)
  case scheduleStopDelay(token: Int64, delayMs: Int64)
  case scheduleStopTimeout(token: Int64, delayMs: Int64)
  case cancelStopTimer
  case scheduleMotionTriggerDelay(token: Int64, delayMs: Int64)
  case cancelMotionTriggerDelay
  case scheduleElapsedLimit(token: Int64, delayMs: Int64)
  case cancelElapsedLimit
  case startSignificantChanges
  case stopSignificantChanges(keepForScheduler: Bool)
  case startPreventSuspendAndHeartbeat
  case stopPreventSuspendAndHeartbeat
  case requestForegroundService(transitionId: Int64)
  case stopForegroundServiceIfNotSticky
  case ensureDepartureWakeSources
  case restoreGeofencesOnly
  case stopGeofencesAndResetEntryState

  public var kind: String {
    switch self {
    case .emitEnabledChange(let v): return "emitEnabledChange:\(v)"
    case .emitActivityChange(let a): return "emitActivityChange:\(a.type.rawValue)"
    case .recordTransitionFix(_, let moving, _): return "recordTransitionFix:\(moving)"
    case .emitProviderChange: return "emitProviderChange"
    case .startMotionRecognition: return "startMotionRecognition"
    case .stopMotionRecognition: return "stopMotionRecognition"
    case .startTrackingStream: return "startTrackingStream"
    case .releaseHeldDelivery: return "releaseHeldDelivery"
    case .applyTrackingConfig: return "applyTrackingConfig"
    case .keepUpdatesAtLowPrecision: return "keepUpdatesAtLowPrecision"
    case .keepAliveForSettlement: return "keepAliveForSettlement"
    case .stopTrackingStreamIfNoOtherClients: return "stopTrackingStreamIfNoOtherClients"
    case .requestTransitionFix: return "requestTransitionFix"
    case .cancelTransitionFix: return "cancelTransitionFix"
    case .requestExitVerificationFix: return "requestExitVerificationFix"
    case .armStationaryRegion: return "armStationaryRegion"
    case .removeStationaryRegion: return "removeStationaryRegion"
    case .ensureStationaryRegionActive: return "ensureStationaryRegionActive"
    case .retryStationaryAnchor: return "retryStationaryAnchor"
    case .scheduleStopDelay: return "scheduleStopDelay"
    case .scheduleStopTimeout: return "scheduleStopTimeout"
    case .cancelStopTimer: return "cancelStopTimer"
    case .scheduleMotionTriggerDelay: return "scheduleMotionTriggerDelay"
    case .cancelMotionTriggerDelay: return "cancelMotionTriggerDelay"
    case .scheduleElapsedLimit: return "scheduleElapsedLimit"
    case .cancelElapsedLimit: return "cancelElapsedLimit"
    case .startSignificantChanges: return "startSignificantChanges"
    case .stopSignificantChanges(let keep): return keep ? "stopSignificantChanges:keep" : "stopSignificantChanges:release"
    case .startPreventSuspendAndHeartbeat: return "startPreventSuspendAndHeartbeat"
    case .stopPreventSuspendAndHeartbeat: return "stopPreventSuspendAndHeartbeat"
    case .requestForegroundService: return "requestForegroundService"
    case .stopForegroundServiceIfNotSticky: return "stopForegroundServiceIfNotSticky"
    case .ensureDepartureWakeSources: return "ensureDepartureWakeSources"
    case .restoreGeofencesOnly: return "restoreGeofencesOnly"
    case .stopGeofencesAndResetEntryState: return "stopGeofencesAndResetEntryState"
    }
  }
}

public struct MotionReduction: Sendable, Equatable {
  public let state: MotionState
  public let effects: [MotionEffect]

  public init(state: MotionState, effects: [MotionEffect]) {
    self.state = state
    self.effects = effects
  }
}

public enum StationaryExitVerdict: String, Sendable, Equatable {
  case outside
  case inside
  case unclear
}

/// Pure departure & stop-detection evaluators shared identically between Swift and Kotlin.
public enum MotionEvaluators {
  public static let androidStationaryGeofenceRadiusMeters: Double = 150.0
  public static let iosMinStationaryRadiusMeters: Double = 25.0
  public static let androidSlcMinStopTimeoutMinutes: Double = 20.0

  public static func effectiveStationaryRadius(config: MotionConfig) -> Double {
    switch config.platform {
    case .ios:
      let r = config.stationaryRadius.isFinite ? config.stationaryRadius : iosMinStationaryRadiusMeters
      return max(iosMinStationaryRadiusMeters, r)
    case .android:
      return androidStationaryGeofenceRadiusMeters
    }
  }

  public static func clampToInt64(_ value: Double) -> Int64 {
    guard value.isFinite else { return 0 }
    if value <= 0.0 { return 0 }
    let maxSafe = Double(Int64.max / 2)
    if value >= maxSafe { return Int64.max / 2 }
    return Int64(value.rounded())
  }

  public static func clampToInt(_ value: Double) -> Int {
    guard value.isFinite else { return 0 }
    let minSafe = Double(Int.min / 2)
    let maxSafe = Double(Int.max / 2)
    if value <= minSafe { return Int.min / 2 }
    if value >= maxSafe { return Int.max / 2 }
    return Int(value)
  }

  public static func effectiveStopTimeoutMs(config: MotionConfig) -> Int64 {
    let raw = config.stopTimeoutMinutes.isFinite ? max(0.0, config.stopTimeoutMinutes) : 5.0
    if config.platform == .android && config.useSignificantChangesOnly {
      if raw == 0.0 { return 0 }
      return clampToInt64(max(androidSlcMinStopTimeoutMinutes, raw) * 60_000.0)
    }
    return clampToInt64(raw * 60_000.0)
  }

  public static func evaluateStationaryExit(
    anchor: MotionAnchor?,
    location: MotionAnchor?,
    radiusMeters: Double
  ) -> StationaryExitVerdict {
    guard let anchor, let location else { return .unclear }
    let acc = location.accuracy.isFinite ? max(0.0, location.accuracy) : 0.0
    let dist = haversineMeters(
      anchor.latitude,
      anchor.longitude,
      location.latitude,
      location.longitude
    )
    if dist - acc > radiusMeters { return .outside }
    if dist + acc < radiusMeters { return .inside }
    return .unclear
  }

  /// `still`, `unknown`, missing activity, or missing motion permission NEVER denies a geofence exit.
  public static func isExitDeniedByTriggerActivities(
    activity: MotionActivity?,
    motionPermissionGranted: Bool,
    triggerActivities: Set<MotionActivityType>
  ) -> Bool {
    guard motionPermissionGranted, let activity, activity.type.isMoving else {
      return false
    }
    return !triggerActivities.contains(activity.type)
  }

  /// Simulated fixes never drive motion, except in a desk-test build (-D WT_DESK_TEST), where a route played into a
  /// real phone from the Mac has to move it like a walk.
  #if WT_DESK_TEST
    static let ignoresMockLocations = false
  #else
    static let ignoresMockLocations = true
  #endif

  public static func hasMovedBeyondStopAnchor(
    stopAnchor: MotionAnchor?,
    location: MotionAnchor,
    thresholdMeters: Double
  ) -> Bool {
    guard let stopAnchor, !(location.isMock && ignoresMockLocations) else { return false }
    let acc = location.accuracy.isFinite ? max(0.0, location.accuracy) : 0.0
    let dist = haversineMeters(
      stopAnchor.latitude,
      stopAnchor.longitude,
      location.latitude,
      location.longitude
    )
    return (dist - acc) > thresholdMeters
  }

  public static func allowsMovingStart(env: MotionEnvironment) -> Bool {
    switch env.authorization {
    case .always: return true
    case .whenInUse: return env.isForeground
    case .denied: return false
    }
  }
}

private enum TransitionReason {
  case start
  case manual
  case activity
  case regionExit
  case stopTimeout
  case triggerDenied
  case systemPause
  case configSwap
}

/// Pure, deterministic 2-state / 9-phase motion state machine reducer (spec §3, Phase 2).
public enum MotionReducer {
  /// The accuracy of an iOS exit-verification fix good enough to count a position past the radius as a departure.
  public static let accurateExitFixMeters: Double = 20.0

  /// The worst accuracy of a fix that may become the anchor when none is known.
  public static let newAnchorMeters: Double = 100.0

  public static func reduce(
    state: MotionState,
    input: MotionInput,
    config: MotionConfig,
    env: MotionEnvironment
  ) -> MotionReduction {
    var s = state
    var effects: [MotionEffect] = []

    switch input {
    case .start:
      if s.enabled && s.trackingMode == .location {
        return MotionReduction(state: s, effects: [])
      }
      let wasEnabled = s.enabled
      if wasEnabled {
        _ = beginTransition(&s, effects: &effects)
      }
      s.enabled = true
      s.trackingMode = .location
      if !wasEnabled {
        effects.append(.emitEnabledChange(true))
        armElapsedLimitIfConfigured(&s, config: config, effects: &effects)
      }
      if config.useSignificantChangesOnly {
        s.significantChangesActive = true
        s.isMoving = false
        s.phase = .stationary
        effects.append(.startSignificantChanges)
        return MotionReduction(state: s, effects: effects)
      }
      if config.platform == .android {
        effects.append(.stopSignificantChanges(keepForScheduler: false))
      }
      if env.motionPermissionGranted {
        effects.append(.startMotionRecognition)
      }
      if config.isMoving {
        let beforeTid = s.transitionId
        enterMoving(&s, reason: .start, config: config, env: env, effects: &effects)
        // If authorization refused moving start, fall back to stationary so tracking isn't stranded.
        if s.transitionId == beforeTid {
          enterStationary(&s, reason: .start, config: config, effects: &effects)
        }
      } else {
        enterStationary(&s, reason: .start, config: config, effects: &effects)
      }
      return MotionReduction(state: s, effects: effects)

    case .startGeofences:
      let wasEnabled = s.enabled
      let wasLocationMode = s.enabled && s.trackingMode == .location
      let id = beginTransition(&s, effects: &effects)
      if wasLocationMode {
        effects.append(.stopPreventSuspendAndHeartbeat)
        effects.append(.stopMotionRecognition)
        effects.append(.stopTrackingStreamIfNoOtherClients)
        effects.append(.removeStationaryRegion(ifOwnedBeforeTransitionId: id))
        effects.append(.stopSignificantChanges(keepForScheduler: false))
        if config.platform == .android {
          effects.append(.stopForegroundServiceIfNotSticky)
        }
      } else if config.platform == .android {
        effects.append(.stopSignificantChanges(keepForScheduler: false))
      }
      s.enabled = true
      s.trackingMode = .geofences
      s.isMoving = false
      s.phase = .geofencesOnly
      s.significantChangesActive = false
      s.foregroundReady = false
      effects.append(.restoreGeofencesOnly)
      if !wasEnabled {
        effects.append(.emitEnabledChange(true))
      }
      return MotionReduction(state: s, effects: effects)

    case .stop:
      performStop(&s, config: config, effects: &effects)
      return MotionReduction(state: s, effects: effects)

    case .changePace(let moving):
      guard usesNormalMotionCycle(s) else { return MotionReduction(state: s, effects: []) }
      guard moving != s.isMoving else { return MotionReduction(state: s, effects: []) }
      if moving {
        enterMoving(&s, reason: .manual, config: config, env: env, effects: &effects)
      } else {
        enterStationary(&s, reason: .manual, config: config, effects: &effects)
      }
      return MotionReduction(state: s, effects: effects)

    case .configChanged(let previousUseSlc):
      guard s.enabled && s.trackingMode == .location else {
        return MotionReduction(state: s, effects: [])
      }
      guard previousUseSlc != config.useSignificantChangesOnly else {
        return MotionReduction(state: s, effects: [])
      }
      // Runtime swap: replace only the location mechanism without stop()/start() or enabledchange.
      if config.useSignificantChangesOnly {
        _ = beginTransition(&s, effects: &effects)
        s.significantChangesActive = true
        s.foregroundReady = false
        s.phase = s.isMoving ? .tracking : .stationary
        effects.append(.stopMotionRecognition)
        effects.append(.stopTrackingStreamIfNoOtherClients)
        if config.platform == .android {
          effects.append(.stopForegroundServiceIfNotSticky)
        }
        effects.append(.startSignificantChanges)
      } else {
        s.significantChangesActive = false
        effects.append(.stopSignificantChanges(keepForScheduler: false))
        if env.motionPermissionGranted {
          effects.append(.startMotionRecognition)
        }
        if s.isMoving {
          let beforeTid = s.transitionId
          enterMoving(&s, reason: .configSwap, config: config, env: env, effects: &effects)
          if s.transitionId == beforeTid {
            enterStationary(&s, reason: .configSwap, config: config, effects: &effects)
          }
        } else {
          enterStationary(&s, reason: .configSwap, config: config, effects: &effects)
        }
      }
      return MotionReduction(state: s, effects: effects)

    case .activityUpdate(let activity):
      if let prevTs = s.lastActivityTimeMs, activity.timestampMs < prevTs {
        return MotionReduction(state: s, effects: [])
      }
      let changed = s.lastActivity?.type != activity.type
      s.lastActivity = activity
      s.lastActivityTimeMs = activity.timestampMs
      if changed {
        effects.append(.emitActivityChange(activity))
      }
      guard usesNormalMotionCycle(s) else {
        return MotionReduction(state: s, effects: effects)
      }

      switch s.phase {
      case .tracking:
        if activity.type.isStill && !config.effectiveDisableStopDetection {
          beginStopDetection(&s, config: config, env: env, effects: &effects)
        }
      case .stopDelay:
        if activity.type.isMoving {
          resumeTracking(&s, effects: &effects)
        }
      case .stopPending:
        if activity.type.isMoving {
          resumeTracking(&s, effects: &effects)
        } else if let deadline = s.stopDeadlineMs,
          s.stopBootId == env.bootId,
          env.nowElapsedMs >= deadline
        {
          enterStationary(&s, reason: .stopTimeout, config: config, effects: &effects)
        }
      case .triggerPending:
        if activity.type.isStill {
          cancelMotionDelay(&s, effects: &effects)
        } else if activity.type.isMoving && !config.triggerActivities.contains(activity.type) {
          cancelMotionDelay(&s, effects: &effects)
          enterStationary(&s, reason: .triggerDenied, config: config, effects: &effects)
        }
      case .stationary:
        if activity.type.isMoving {
          if !config.triggerActivities.contains(activity.type) {
            if config.platform == .android {
              enterStationary(&s, reason: .triggerDenied, config: config, effects: &effects)
            }
          } else if config.platform == .android && config.motionTriggerDelayMs > 0 {
            armMotionDelay(&s, config: config, env: env, effects: &effects)
          } else if config.platform == .ios && config.effectivePreventSuspend {
            // Under preventSuspend, departure requires confirmed movement outside stationaryRadius.
            let radius = MotionEvaluators.effectiveStationaryRadius(config: config)
            let verdict = MotionEvaluators.evaluateStationaryExit(
              anchor: s.stationaryAnchor,
              location: s.lastValidLocation,
              radiusMeters: radius
            )
            if verdict == .outside {
              enterMoving(&s, reason: .activity, config: config, env: env, effects: &effects)
            } else {
              let verifyId = allocateToken(&s)
              s.pendingExitVerificationTransitionId = verifyId
              effects.append(.requestExitVerificationFix(transitionId: verifyId))
            }
          } else {
            enterMoving(&s, reason: .activity, config: config, env: env, effects: &effects)
          }
        }
      default:
        break
      }
      return MotionReduction(state: s, effects: effects)

    case .motionTriggerDelayFired(let token):
      guard s.phase == .triggerPending, s.motionDelayToken == token else {
        return MotionReduction(state: s, effects: [])
      }
      s.motionDelayToken = nil
      s.motionDelayDeadlineMs = nil
      if let act = s.lastActivity, act.type.isMoving, config.triggerActivities.contains(act.type) {
        enterMoving(&s, reason: .activity, config: config, env: env, effects: &effects)
      } else {
        s.phase = .stationary
      }
      return MotionReduction(state: s, effects: effects)

    case .stopDelayFired(let token):
      guard s.phase == .stopDelay, s.stopTimerToken == token else {
        return MotionReduction(state: s, effects: [])
      }
      if s.lastActivity?.type.isMoving == true {
        resumeTracking(&s, effects: &effects)
        return MotionReduction(state: s, effects: effects)
      }
      beginStopPending(&s, config: config, env: env, effects: &effects)
      return MotionReduction(state: s, effects: effects)

    case .stopTimeoutFired(let token):
      guard s.phase == .stopPending, s.stopTimerToken == token else {
        return MotionReduction(state: s, effects: [])
      }
      if s.lastActivity?.type.isMoving == true {
        resumeTracking(&s, effects: &effects)
        return MotionReduction(state: s, effects: effects)
      }
      if let stopBoot = s.stopBootId, stopBoot != env.bootId {
        // Reboot invalidated elapsedRealtime deadline: re-arm from now.
        beginStopPending(&s, config: config, env: env, effects: &effects)
        return MotionReduction(state: s, effects: effects)
      }
      if let deadline = s.stopDeadlineMs, env.nowElapsedMs < deadline {
        let remaining = deadline - env.nowElapsedMs
        effects.append(.scheduleStopTimeout(token: token, delayMs: remaining))
        return MotionReduction(state: s, effects: effects)
      }
      enterStationary(&s, reason: .stopTimeout, config: config, effects: &effects)
      return MotionReduction(state: s, effects: effects)

    case .elapsedLimitFired(let token):
      guard s.enabled, s.elapsedLimitToken == token else {
        return MotionReduction(state: s, effects: [])
      }
      performStop(&s, config: config, effects: &effects)
      return MotionReduction(state: s, effects: effects)

    case .foregroundReady(let tid):
      guard s.phase == .starting, s.transitionId == tid else {
        return MotionReduction(state: s, effects: [])
      }
      s.foregroundReady = true
      effects.append(.removeStationaryRegion(ifOwnedBeforeTransitionId: tid))
      if env.motionPermissionGranted {
        effects.append(.startMotionRecognition)
      }
      effects.append(.requestTransitionFix(transitionId: tid))
      return MotionReduction(state: s, effects: effects)

    case .foregroundDenied(let tid):
      guard s.phase == .starting, s.transitionId == tid else {
        return MotionReduction(state: s, effects: [])
      }
      effects.append(.ensureDepartureWakeSources)
      return MotionReduction(state: s, effects: effects)

    case .transitionFixResult(let tid, let fix):
      guard s.transitionId == tid, (s.phase == .starting || s.phase == .settling) else {
        return MotionReduction(state: s, effects: [])
      }
      if let fix {
        s.lastValidLocation = fix
        effects.append(.recordTransitionFix(fix: fix, isMoving: s.isMoving, transitionId: tid))
      }

      if s.phase == .starting {
        s.phase = .tracking
        if config.platform == .ios {
          effects.append(.releaseHeldDelivery)
        } else {
          effects.append(.startTrackingStream(holdRegularDelivery: false))
        }
        if s.lastActivity?.type.isStill == true && !config.effectiveDisableStopDetection {
          beginStopDetection(&s, config: config, env: env, effects: &effects)
        }
        return MotionReduction(state: s, effects: effects)
      }

      // Settling path
      if s.pendingStopTransitionId == tid {
        performStop(&s, config: config, effects: &effects)
        return MotionReduction(state: s, effects: effects)
      }

      guard let anchor = fix ?? s.lastValidLocation else {
        effects.append(.retryStationaryAnchor(transitionId: tid, keepWakeSource: true))
        return MotionReduction(state: s, effects: effects)
      }
      let radius = MotionEvaluators.effectiveStationaryRadius(config: config)
      effects.append(.armStationaryRegion(transitionId: tid, anchor: anchor, radiusMeters: radius))
      return MotionReduction(state: s, effects: effects)

    case .stationaryRegionArmed(let tid, let success, let anchor):
      if config.platform == .ios, s.transitionId == tid, s.phase == .stationary {
        // Completion of a re-arm at a wake fix. The anchor is already set; a failure left no region around it, so ask
        // for one again (the executor has dropped the stale region and its identifier).
        if !success { effects.append(.ensureStationaryRegionActive) }
        return MotionReduction(state: s, effects: effects)
      }
      guard s.transitionId == tid, s.phase == .settling else {
        return MotionReduction(state: s, effects: [])
      }
      guard success else {
        effects.append(.retryStationaryAnchor(transitionId: tid, keepWakeSource: true))
        return MotionReduction(state: s, effects: effects)
      }
      s.phase = .stationary
      s.stationaryAnchor = anchor ?? s.lastValidLocation
      effects.append(.stopTrackingStreamIfNoOtherClients)
      if config.platform == .android {
        effects.append(.stopForegroundServiceIfNotSticky)
      }
      if (config.platform == .ios && config.effectivePreventSuspend)
        || (config.platform == .android && config.heartbeatIntervalSeconds >= 60)
      {
        effects.append(.startPreventSuspendAndHeartbeat)
      }
      return MotionReduction(state: s, effects: effects)

    case .stationaryExit(let location, let isCurrentRegion):
      guard usesNormalMotionCycle(s), !s.isMoving, isCurrentRegion else {
        return MotionReduction(state: s, effects: [])
      }
      guard s.phase == .stationary || s.phase == .triggerPending else {
        return MotionReduction(state: s, effects: [])
      }
      let radius = MotionEvaluators.effectiveStationaryRadius(config: config)
      let verdict = MotionEvaluators.evaluateStationaryExit(
        anchor: s.stationaryAnchor,
        location: location,
        radiusMeters: radius
      )
      switch verdict {
      case .outside:
        handleConfirmedStationaryExit(&s, config: config, env: env, effects: &effects)
      case .inside:
        effects.append(.ensureStationaryRegionActive)
      case .unclear:
        let verifyId = allocateToken(&s)
        s.pendingExitVerificationTransitionId = verifyId
        effects.append(.requestExitVerificationFix(transitionId: verifyId))
      }
      return MotionReduction(state: s, effects: effects)

    case .exitVerificationFixResult(let verifyId, let fix):
      guard s.pendingExitVerificationTransitionId == verifyId else {
        return MotionReduction(state: s, effects: [])
      }
      s.pendingExitVerificationTransitionId = nil
      guard usesNormalMotionCycle(s), !s.isMoving,
        (s.phase == .stationary || s.phase == .triggerPending)
      else {
        return MotionReduction(state: s, effects: [])
      }
      if let fix {
        s.lastValidLocation = fix
      }
      let radius = MotionEvaluators.effectiveStationaryRadius(config: config)
      let verdict = MotionEvaluators.evaluateStationaryExit(
        anchor: s.stationaryAnchor,
        location: fix,
        radiusMeters: radius
      )
      // iOS: this fix was asked for at high accuracy after the phone left its region. An accurate fix beyond the radius
      // is a departure; re-anchoring there instead moved the region along with the walker and a short walk never
      // departed (distance less accuracy only clears the radius once the walk is radius plus accuracy away).
      let accurateBeyondRadius =
        config.platform == .ios && verdict == .unclear && fix.map { f in
          let acc = f.accuracy.isFinite ? max(0.0, f.accuracy) : .infinity
          guard acc <= Self.accurateExitFixMeters, let anchor = s.stationaryAnchor else { return false }
          return haversineMeters(anchor.latitude, anchor.longitude, f.latitude, f.longitude) > radius
        } == true
      switch accurateBeyondRadius ? .outside : verdict {
      case .outside:
        handleConfirmedStationaryExit(&s, config: config, env: env, effects: &effects)
      case .inside, .unclear:
        if config.platform == .ios, let fix {
          // iOS reports a region exit once and not again until the phone re-enters the region, so after any wake the
          // phone must end up with a region armed around its current fix (or moving). A fix that does not clearly put
          // the phone outside (distance - accuracy > radius) is no proof of a departure: poor fixes (about 65 m or
          // worse from significant changes, indoors) would otherwise start minutes of GPS on nearly every wake.
          // Re-anchor at the fix and arm a fresh region, wide enough to cover the fix's own uncertainty.
          s.stationaryAnchor = fix
          s.transitionId += 1  // a fresh region identifier: the old region is replaced only once the new one is armed
          let fixAccuracy = fix.accuracy.isFinite ? max(0.0, fix.accuracy) : 0.0
          effects.append(
            .armStationaryRegion(transitionId: s.transitionId, anchor: fix, radiusMeters: max(radius, fixAccuracy)))
        } else {
          // A restarted process knows no anchor (coordinates are not saved), and without one no fix could ever prove a
          // departure: the first usable fix becomes the anchor for the next check.
          if s.stationaryAnchor == nil, let fix, fix.accuracy.isFinite, fix.accuracy <= Self.newAnchorMeters {
            s.stationaryAnchor = fix
          }
          effects.append(.ensureStationaryRegionActive)
        }
      }
      return MotionReduction(state: s, effects: effects)

    case .streamLocation(let location):
      s.lastValidLocation = location
      if config.platform == .ios, usesNormalMotionCycle(s), s.phase == .stationary, !s.isMoving,
        s.pendingExitVerificationTransitionId == nil, let anchor = s.stationaryAnchor
      {
        // A significant-change fix (the stream is off while stationary) is a wake source too: far from the anchor
        // is a departure, in doubt asks for a fresh fix.
        let radius = MotionEvaluators.effectiveStationaryRadius(config: config)
        switch MotionEvaluators.evaluateStationaryExit(anchor: anchor, location: location, radiusMeters: radius) {
        case .outside:
          handleConfirmedStationaryExit(&s, config: config, env: env, effects: &effects)
        case .unclear:
          let verifyId = allocateToken(&s)
          s.pendingExitVerificationTransitionId = verifyId
          effects.append(.requestExitVerificationFix(transitionId: verifyId))
        case .inside:
          effects.append(.ensureStationaryRegionActive)
        }
        return MotionReduction(state: s, effects: effects)
      }
      guard usesNormalMotionCycle(s), s.phase == .stopPending else {
        return MotionReduction(state: s, effects: [])
      }
      let threshold = MotionEvaluators.effectiveStationaryRadius(config: config)
      if MotionEvaluators.hasMovedBeyondStopAnchor(
        stopAnchor: s.stopAnchor,
        location: location,
        thresholdMeters: threshold
      ) {
        resumeTracking(&s, effects: &effects)
      } else if let deadline = s.stopDeadlineMs,
        s.stopBootId == env.bootId,
        env.nowElapsedMs >= deadline
      {
        enterStationary(&s, reason: .stopTimeout, config: config, effects: &effects)
      }
      return MotionReduction(state: s, effects: effects)

    case .systemDidPauseLocationUpdates:
      guard config.platform == .ios, usesNormalMotionCycle(s), s.isMoving, config.effectiveDisableStopDetection else {
        return MotionReduction(state: s, effects: [])
      }
      enterStationary(&s, reason: .systemPause, config: config, effects: &effects)
      return MotionReduction(state: s, effects: effects)

    case .permissionRevoked:
      // Keep user's `enabled` intent so tracking can recover when permission returns,
      // but stop work that permission no longer allows and normalize out of transient phases.
      if s.enabled {
        _ = beginTransition(&s, effects: &effects)
        s.foregroundReady = false
        if s.trackingMode == .geofences {
          s.isMoving = false
          s.phase = .geofencesOnly
        } else {
          s.isMoving = false
          s.phase = .stationary
        }
        effects.append(.stopTrackingStreamIfNoOtherClients)
        if config.platform == .android {
          effects.append(.stopForegroundServiceIfNotSticky)
        }
      }
      effects.append(.emitProviderChange)
      return MotionReduction(state: s, effects: effects)
    }
  }

  private static func usesNormalMotionCycle(_ s: MotionState) -> Bool {
    s.enabled && s.trackingMode == .location && !s.significantChangesActive
  }

  private static func allocateToken(_ s: inout MotionState) -> Int64 {
    let t = s.nextToken
    s.nextToken += 1
    return t
  }

  @discardableResult
  private static func beginTransition(_ s: inout MotionState, effects: inout [MotionEffect]) -> Int64 {
    if s.stopTimerToken != nil {
      effects.append(.cancelStopTimer)
    }
    if s.motionDelayToken != nil {
      effects.append(.cancelMotionTriggerDelay)
    }
    if s.phase == .starting || s.phase == .settling {
      effects.append(.cancelTransitionFix)
    }
    s.stopTimerToken = nil
    s.stopDeadlineMs = nil
    s.stopBootId = nil
    s.stopAnchor = nil
    s.motionDelayToken = nil
    s.motionDelayDeadlineMs = nil
    s.pendingStopTransitionId = nil
    s.pendingExitVerificationTransitionId = nil
    s.transitionId += 1
    return s.transitionId
  }

  private static func armElapsedLimitIfConfigured(
    _ s: inout MotionState,
    config: MotionConfig,
    effects: inout [MotionEffect]
  ) {
    guard config.stopAfterElapsedMinutes.isFinite, config.stopAfterElapsedMinutes > 0.0 else { return }
    let token = allocateToken(&s)
    s.elapsedLimitToken = token
    let delayMs = MotionEvaluators.clampToInt64(config.stopAfterElapsedMinutes * 60_000.0)
    effects.append(.scheduleElapsedLimit(token: token, delayMs: delayMs))
  }

  private static func enterMoving(
    _ s: inout MotionState,
    reason: TransitionReason,
    config: MotionConfig,
    env: MotionEnvironment,
    effects: inout [MotionEffect]
  ) {
    guard s.enabled && s.trackingMode == .location else { return }
    guard MotionEvaluators.allowsMovingStart(env: env) else { return }
    let id = beginTransition(&s, effects: &effects)
    s.isMoving = true
    s.phase = .starting
    s.foregroundReady = false
    effects.append(.stopPreventSuspendAndHeartbeat)
    if config.platform == .ios {
      effects.append(.startTrackingStream(holdRegularDelivery: true))
      effects.append(.removeStationaryRegion(ifOwnedBeforeTransitionId: id))
      effects.append(.requestTransitionFix(transitionId: id))
    } else {
      // Android keeps stationary geofence until ForegroundReady.
      effects.append(.requestForegroundService(transitionId: id))
    }
  }

  private static func enterStationary(
    _ s: inout MotionState,
    reason: TransitionReason,
    config: MotionConfig,
    effects: inout [MotionEffect]
  ) {
    guard s.enabled && s.trackingMode == .location else { return }
    let id = beginTransition(&s, effects: &effects)
    s.isMoving = false
    s.phase = .settling
    s.foregroundReady = false
    if reason == .stopTimeout && config.stopOnStationary {
      s.pendingStopTransitionId = id
    }
    if config.platform == .ios {
      effects.append(.keepAliveForSettlement)
    }
    effects.append(.requestTransitionFix(transitionId: id))
  }

  private static func beginStopDetection(
    _ s: inout MotionState,
    config: MotionConfig,
    env: MotionEnvironment,
    effects: inout [MotionEffect]
  ) {
    guard !config.effectiveDisableStopDetection else { return }
    if s.lastValidLocation?.isMock == true && MotionEvaluators.ignoresMockLocations { return }
    if config.platform == .ios && config.stopDetectionDelayMinutes.isFinite && config.stopDetectionDelayMinutes > 0.0 {
      let token = allocateToken(&s)
      s.phase = .stopDelay
      s.stopTimerToken = token
      s.stopAnchor = s.lastValidLocation
      let delayMs = MotionEvaluators.clampToInt64(config.stopDetectionDelayMinutes * 60_000.0)
      effects.append(.scheduleStopDelay(token: token, delayMs: delayMs))
    } else {
      beginStopPending(&s, config: config, env: env, effects: &effects)
    }
  }

  private static func beginStopPending(
    _ s: inout MotionState,
    config: MotionConfig,
    env: MotionEnvironment,
    effects: inout [MotionEffect]
  ) {
    let token = allocateToken(&s)
    let timeoutMs = MotionEvaluators.effectiveStopTimeoutMs(config: config)
    s.phase = .stopPending
    s.stopTimerToken = token
    s.stopAnchor = s.stopAnchor ?? s.lastValidLocation
    s.stopDeadlineMs = env.nowElapsedMs + timeoutMs
    s.stopBootId = env.bootId
    if config.platform == .ios {
      effects.append(.keepUpdatesAtLowPrecision)
    }
    effects.append(.scheduleStopTimeout(token: token, delayMs: timeoutMs))
  }

  private static func resumeTracking(_ s: inout MotionState, effects: inout [MotionEffect]) {
    if s.stopTimerToken != nil {
      effects.append(.cancelStopTimer)
    }
    s.stopTimerToken = nil
    s.stopDeadlineMs = nil
    s.stopBootId = nil
    s.stopAnchor = nil
    s.phase = .tracking
    effects.append(.applyTrackingConfig)
  }

  private static func armMotionDelay(
    _ s: inout MotionState,
    config: MotionConfig,
    env: MotionEnvironment,
    effects: inout [MotionEffect]
  ) {
    let token = allocateToken(&s)
    s.phase = .triggerPending
    s.motionDelayToken = token
    s.motionDelayDeadlineMs = env.nowElapsedMs + config.motionTriggerDelayMs
    effects.append(.scheduleMotionTriggerDelay(token: token, delayMs: config.motionTriggerDelayMs))
  }

  private static func cancelMotionDelay(_ s: inout MotionState, effects: inout [MotionEffect]) {
    if s.motionDelayToken != nil {
      effects.append(.cancelMotionTriggerDelay)
    }
    s.motionDelayToken = nil
    s.motionDelayDeadlineMs = nil
    s.phase = .stationary
  }

  private static func handleConfirmedStationaryExit(
    _ s: inout MotionState,
    config: MotionConfig,
    env: MotionEnvironment,
    effects: inout [MotionEffect]
  ) {
    let denied = MotionEvaluators.isExitDeniedByTriggerActivities(
      activity: s.lastActivity,
      motionPermissionGranted: env.motionPermissionGranted,
      triggerActivities: config.triggerActivities
    )
    if denied {
      enterStationary(&s, reason: .triggerDenied, config: config, effects: &effects)
    } else {
      enterMoving(&s, reason: .regionExit, config: config, env: env, effects: &effects)
    }
  }

  private static func performStop(
    _ s: inout MotionState,
    config: MotionConfig,
    effects: inout [MotionEffect]
  ) {
    let wasEnabled = s.enabled
    _ = beginTransition(&s, effects: &effects)
    if s.elapsedLimitToken != nil {
      effects.append(.cancelElapsedLimit)
      s.elapsedLimitToken = nil
    }
    s.enabled = false
    s.isMoving = false
    s.phase = .disabled
    s.significantChangesActive = false
    s.foregroundReady = false
    s.stationaryAnchor = nil
    effects.append(.stopPreventSuspendAndHeartbeat)
    effects.append(.stopMotionRecognition)
    effects.append(.stopTrackingStreamIfNoOtherClients)
    effects.append(.stopSignificantChanges(keepForScheduler: config.schedulerEnabled))
    if config.platform == .android {
      effects.append(.stopForegroundServiceIfNotSticky)
    }
    effects.append(.stopGeofencesAndResetEntryState)
    if wasEnabled {
      effects.append(.emitEnabledChange(false))
    }
  }
}
