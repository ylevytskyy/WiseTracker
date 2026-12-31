import Foundation

@testable import WiseTrackerCore

private func mDouble(_ v: Any?) -> Double? {
  guard let v, !(v is NSNull) else { return nil }
  if let s = v as? String { return Double(s) }
  return (v as? NSNumber)?.doubleValue
}

private func mInt64(_ v: Any?) -> Int64? {
  guard let v, !(v is NSNull) else { return nil }
  return (v as? NSNumber)?.int64Value
}

private func mInt(_ v: Any?) -> Int? {
  guard let v, !(v is NSNull) else { return nil }
  return (v as? NSNumber)?.intValue
}

private func parseMotionConfig(_ raw: [String: Any], platform: ConfigPlatform) -> MotionConfig {
  var cfg = MotionConfig.defaults(platform: platform)
  if let b = raw["isMoving"] as? Bool { cfg.isMoving = b }
  if let d = mDouble(raw["stationaryRadius"]) { cfg.stationaryRadius = d }
  if let d = mDouble(raw["stopTimeout"]) { cfg.stopTimeoutMinutes = d }
  if let d = mDouble(raw["stopDetectionDelay"]) { cfg.stopDetectionDelayMinutes = d }
  if let i = mInt64(raw["motionTriggerDelay"]) { cfg.motionTriggerDelayMs = i }
  if let b = raw["disableStopDetection"] as? Bool { cfg.disableStopDetection = b }
  if let b = raw["pausesLocationUpdatesAutomatically"] as? Bool {
    cfg.pausesLocationUpdatesAutomatically = b
    if !b {
      cfg.disableStopDetection = true
      cfg.preventSuspend = false
    }
  }
  if let b = raw["stopOnStationary"] as? Bool { cfg.stopOnStationary = b }
  if let d = mDouble(raw["stopAfterElapsedMinutes"]) { cfg.stopAfterElapsedMinutes = d }
  if let s = raw["triggerActivities"] as? String {
    cfg.triggerActivities = MotionActivityType.parseTriggerList(s)
  } else if let arr = raw["triggerActivities"] as? [String] {
    cfg.triggerActivities = MotionActivityType.parseTriggerList(arr.joined(separator: ","))
  }
  if let b = raw["useSignificantChangesOnly"] as? Bool { cfg.useSignificantChangesOnly = b }
  if let b = raw["preventSuspend"] as? Bool { cfg.preventSuspend = b && cfg.pausesLocationUpdatesAutomatically }
  if let i = mInt(raw["heartbeatInterval"]) { cfg.heartbeatIntervalSeconds = i }
  if let b = raw["notificationSticky"] as? Bool { cfg.notificationSticky = b }
  if let b = raw["schedulerEnabled"] as? Bool { cfg.schedulerEnabled = b }
  return cfg
}

private func parseMotionEnv(_ raw: [String: Any], base: MotionEnvironment? = nil) -> MotionEnvironment {
  var env = base ?? MotionEnvironment()
  if let auth = raw["authorization"] as? String {
    switch auth {
    case "always": env.authorization = .always
    case "whenInUse": env.authorization = .whenInUse
    default: env.authorization = .denied
    }
  }
  if let b = raw["isForeground"] as? Bool { env.isForeground = b }
  if let b = raw["motionPermissionGranted"] as? Bool { env.motionPermissionGranted = b }
  if let t = mInt64(raw["nowElapsedMs"]) { env.nowElapsedMs = t }
  if let boot = raw["bootId"] as? String { env.bootId = boot }
  return env
}

private func parseMotionAnchor(_ raw: [String: Any]?) -> MotionAnchor? {
  guard let raw else { return nil }
  let tMs = mInt64(raw["tMs"]) ?? 0
  return MotionAnchor(
    latitude: mDouble(raw["lat"]) ?? 0.0,
    longitude: mDouble(raw["lon"]) ?? 0.0,
    accuracy: mDouble(raw["acc"]) ?? 0.0,
    timestampMs: 1_700_000_000_000 + tMs,
    elapsedRealtimeMs: tMs,
    isMock: raw["isMock"] as? Bool ?? false
  )
}

private func parseMotionActivity(_ raw: [String: Any]) -> MotionActivity {
  let type = MotionActivityType.fromString(raw["type"] as? String ?? "unknown")
  let confidence = mInt(raw["confidence"]) ?? 100
  let tMs = mInt64(raw["tMs"]) ?? 0
  return MotionActivity(type: type, confidence: confidence, timestampMs: tMs)
}

func runMotionTransitionCase(_ json: [String: Any]) -> [String] {
  var failures: [String] = []
  guard let cases = json["motionTransitionCases"] as? [[String: Any]], !cases.isEmpty else {
    return ["no motionTransitionCases"]
  }
  for c in cases {
    let id = c["id"] as? String ?? "?"
    let platform: ConfigPlatform = (c["platform"] as? String) == "android" ? .android : .ios
    var currentRawConfig = c["config"] as? [String: Any] ?? [:]
    var config = parseMotionConfig(currentRawConfig, platform: platform)
    var env = parseMotionEnv(c["env"] as? [String: Any] ?? [:])
    var state = MotionState()
    let steps = c["steps"] as? [[String: Any]] ?? []

    for (idx, step) in steps.enumerated() {
      let op = step["op"] as? String ?? "?"
      let label = "\(id) step \(idx + 1) (\(op))"
      if let t = mInt64(step["nowElapsedMs"]) {
        env.nowElapsedMs = t
      }
      if op == "setEnv" {
        env = parseMotionEnv(step, base: env)
        continue
      }

      let input: MotionInput
      switch op {
      case "start":
        input = .start
      case "startGeofences":
        input = .startGeofences
      case "stop":
        input = .stop
      case "changePace":
        input = .changePace(moving: step["moving"] as? Bool ?? false)
      case "setConfig":
        let prevSlc = config.useSignificantChangesOnly
        for (k, v) in (step["config"] as? [String: Any] ?? [:]) { currentRawConfig[k] = v }
        config = parseMotionConfig(currentRawConfig, platform: platform)
        input = .configChanged(previousUseSignificantChangesOnly: prevSlc)
      case "activityUpdate":
        input = .activityUpdate(parseMotionActivity(step["activity"] as? [String: Any] ?? [:]))
      case "motionTriggerDelayFired":
        let token = (step["useCurrentMotionDelayToken"] as? Bool == true)
          ? (state.motionDelayToken ?? -1)
          : (mInt64(step["token"]) ?? -1)
        input = .motionTriggerDelayFired(token: token)
      case "stopDelayFired":
        let token = (step["useCurrentStopToken"] as? Bool == true)
          ? (state.stopTimerToken ?? -1)
          : (mInt64(step["token"]) ?? -1)
        input = .stopDelayFired(token: token)
      case "stopTimeoutFired":
        let token = (step["useCurrentStopToken"] as? Bool == true)
          ? (state.stopTimerToken ?? -1)
          : (mInt64(step["token"]) ?? -1)
        input = .stopTimeoutFired(token: token)
      case "elapsedLimitFired":
        let token = (step["useCurrentElapsedToken"] as? Bool == true)
          ? (state.elapsedLimitToken ?? -1)
          : (mInt64(step["token"]) ?? -1)
        input = .elapsedLimitFired(token: token)
      case "transitionFixResult":
        let tid = mInt64(step["transitionId"]) ?? state.transitionId
        let fix = parseMotionAnchor(step["fix"] as? [String: Any])
        input = .transitionFixResult(transitionId: tid, fix: fix)
      case "stationaryRegionArmed":
        let tid = mInt64(step["transitionId"]) ?? state.transitionId
        let ok = step["success"] as? Bool ?? true
        let anchor = parseMotionAnchor(step["anchor"] as? [String: Any])
        input = .stationaryRegionArmed(transitionId: tid, success: ok, anchor: anchor)
      case "stationaryExit":
        let loc = parseMotionAnchor(step["location"] as? [String: Any])
        let isCurrent = step["isCurrentRegion"] as? Bool ?? true
        input = .stationaryExit(location: loc, isCurrentRegion: isCurrent)
      case "exitVerificationFixResult":
        let tid = mInt64(step["transitionId"]) ?? (state.pendingExitVerificationTransitionId ?? state.transitionId)
        let fix = parseMotionAnchor(step["fix"] as? [String: Any])
        input = .exitVerificationFixResult(transitionId: tid, fix: fix)
      case "streamLocation":
        guard let loc = parseMotionAnchor(step["location"] as? [String: Any]) else {
          failures.append("\(label): missing location")
          continue
        }
        input = .streamLocation(loc)
      case "systemDidPauseLocationUpdates":
        input = .systemDidPauseLocationUpdates
      case "foregroundReady":
        let tid = mInt64(step["transitionId"]) ?? state.transitionId
        input = .foregroundReady(transitionId: tid)
      case "foregroundDenied":
        let tid = mInt64(step["transitionId"]) ?? state.transitionId
        input = .foregroundDenied(transitionId: tid)
      case "permissionRevoked":
        input = .permissionRevoked
      default:
        failures.append("\(label): unknown op")
        continue
      }

      let reduction = MotionReducer.reduce(state: state, input: input, config: config, env: env)
      state = reduction.state
      let effectKinds = reduction.effects.map(\.kind)

      guard let expect = step["expect"] as? [String: Any] else { continue }

      if let expEnabled = expect["enabled"] as? Bool, state.enabled != expEnabled {
        failures.append("\(label): expected enabled=\(expEnabled), got \(state.enabled)")
      }
      if let expMoving = expect["isMoving"] as? Bool, state.isMoving != expMoving {
        failures.append("\(label): expected isMoving=\(expMoving), got \(state.isMoving)")
      }
      if let expMode = expect["trackingMode"] as? String, state.trackingMode.rawValue != expMode {
        failures.append("\(label): expected trackingMode=\(expMode), got \(state.trackingMode.rawValue)")
      }
      if let expPhase = expect["phase"] as? String, state.phase.rawValue != expPhase {
        failures.append("\(label): expected phase=\(expPhase), got \(state.phase.rawValue)")
      }
      if let expTid = mInt64(expect["transitionId"]), state.transitionId != expTid {
        failures.append("\(label): expected transitionId=\(expTid), got \(state.transitionId)")
      }
      if expect.keys.contains("pendingStopTransitionId") {
        let expPending = mInt64(expect["pendingStopTransitionId"])
        if state.pendingStopTransitionId != expPending {
          failures.append(
            "\(label): expected pendingStopTransitionId=\(String(describing: expPending)), got \(String(describing: state.pendingStopTransitionId))"
          )
        }
      }
      if let expSlc = expect["significantChangesActive"] as? Bool, state.significantChangesActive != expSlc {
        failures.append("\(label): expected significantChangesActive=\(expSlc), got \(state.significantChangesActive)")
      }
      if let expAnchor = expect["stationaryAnchor"] as? [String: Any] {
        let lat = mDouble(expAnchor["lat"]), lon = mDouble(expAnchor["lon"])
        if state.stationaryAnchor?.latitude != lat || state.stationaryAnchor?.longitude != lon {
          failures.append("\(label): expected stationaryAnchor=(\(String(describing: lat)), \(String(describing: lon))), got \(String(describing: state.stationaryAnchor))")
        }
      }
      if let expRadius = mDouble(expect["armRegionRadiusMeters"]) {
        let armed = reduction.effects.compactMap { effect -> Double? in
          if case .armStationaryRegion(_, _, let radius) = effect { return radius }
          return nil
        }
        if armed != [expRadius] {
          failures.append("\(label): expected one armStationaryRegion with radius \(expRadius), got \(armed)")
        }
      }
      if let mustContain = expect["effectsContains"] as? [String] {
        for kind in mustContain where !effectKinds.contains(kind) {
          failures.append("\(label): missing effect '\(kind)' in \(effectKinds)")
        }
      }
      if let mustAbsent = expect["effectsAbsent"] as? [String] {
        for kind in mustAbsent where effectKinds.contains(kind) {
          failures.append("\(label): unexpected effect '\(kind)' in \(effectKinds)")
        }
      }
      if let ordered = expect["effectsOrder"] as? [String] {
        var cursor = -1
        for kind in ordered {
          guard let found = effectKinds.firstIndex(of: kind), found > cursor else {
            failures.append("\(label): expected effect order \(ordered), got \(effectKinds)")
            break
          }
          cursor = found
        }
      }
    }
  }
  return failures
}
