import Foundation

public enum KalmanProfile: String, Sendable, Equatable, CaseIterable {
  case aggressive = "Aggressive"
  case `default` = "Default"
  case conservative = "Conservative"

  public static func fromString(_ raw: String) -> KalmanProfile {
    switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
    case "aggressive": return .aggressive
    case "conservative": return .conservative
    default: return .default
    }
  }
}

public struct OdometerCoordinate: Sendable, Equatable {
  public var latitude: Double
  public var longitude: Double

  public init(latitude: Double, longitude: Double) {
    self.latitude = latitude
    self.longitude = longitude
  }
}

public struct OdometerSettings: Sendable, Equatable {
  public var accuracyThreshold: Double
  public var useKalmanFilter: Bool
  public var kalmanProfile: KalmanProfile
  public var policy: LocationFilterPolicy
  public var maxImpliedSpeed: Double

  public init(
    accuracyThreshold: Double = 20.0,
    useKalmanFilter: Bool = true,
    kalmanProfile: KalmanProfile = .default,
    policy: LocationFilterPolicy = .adjust,
    maxImpliedSpeed: Double = 60.0
  ) {
    self.accuracyThreshold = accuracyThreshold.isFinite && accuracyThreshold >= 0.0 ? accuracyThreshold : 20.0
    self.useKalmanFilter = useKalmanFilter
    self.kalmanProfile = kalmanProfile
    self.policy = policy
    self.maxImpliedSpeed = maxImpliedSpeed.isFinite && maxImpliedSpeed > 0.0 ? maxImpliedSpeed : 60.0
  }

  public static func from(config: NormalizedConfig) -> OdometerSettings {
    let accThreshold = numeric(config.value(at: "geolocation.filter.odometerAccuracyThreshold")) ?? 20.0
    let useKalman: Bool
    if case .bool(let b) = config.value(at: "geolocation.filter.odometerUseKalmanFilter") {
      useKalman = b
    } else {
      useKalman = true
    }
    let profile: KalmanProfile
    if case .string(let s) = config.value(at: "geolocation.filter.kalmanProfile") {
      profile = KalmanProfile.fromString(s)
    } else {
      profile = .default
    }
    let policy: LocationFilterPolicy
    if case .string(let s) = config.value(at: "geolocation.filter.odometerPolicy") {
      policy = LocationFilterPolicy.fromString(s)
    } else {
      policy = .adjust
    }
    let maxSpeed = numeric(config.value(at: "geolocation.filter.maxImpliedSpeed")) ?? 60.0
    return OdometerSettings(
      accuracyThreshold: accThreshold,
      useKalmanFilter: useKalman,
      kalmanProfile: profile,
      policy: policy,
      maxImpliedSpeed: maxSpeed
    )
  }

  private static func numeric(_ payload: RuntimePayload?) -> Double? {
    guard let payload else { return nil }
    switch payload {
    case .int(let i): return Double(i)
    case .double(let d): return d.isFinite ? d : nil
    default: return nil
    }
  }
}

/// Pure, cross-platform Kalman odometer state machine per spec §4.4 / Phase 3 §3.8.
/// Produces identical results in Swift and Kotlin for identical inputs.
public struct OdometerState: Sendable, Equatable {
  public static let minPositiveVariance: Double = 1.0
  public static let gapThresholdSeconds: Double = 60.0

  public var total: Double
  public var error: Double
  public var anchor: OdometerCoordinate?
  public var estimate: OdometerCoordinate?
  public var variance: Double?
  public var lastElapsedTimeMs: Int64?
  public var bootId: String?
  public var anchorElapsedTimeMs: Int64?
  public var anchorBootId: String?

  public init(
    total: Double = 0.0,
    error: Double = 0.0,
    anchor: OdometerCoordinate? = nil,
    estimate: OdometerCoordinate? = nil,
    variance: Double? = nil,
    lastElapsedTimeMs: Int64? = nil,
    bootId: String? = nil,
    anchorElapsedTimeMs: Int64? = nil,
    anchorBootId: String? = nil
  ) {
    self.total = total.isFinite && total >= 0.0 ? total : 0.0
    self.error = error.isFinite && error >= 0.0 ? error : 0.0
    self.anchor = anchor
    self.estimate = estimate
    self.variance = variance
    self.lastElapsedTimeMs = lastElapsedTimeMs
    self.bootId = bootId
    self.anchorElapsedTimeMs = anchorElapsedTimeMs ?? lastElapsedTimeMs
    self.anchorBootId = anchorBootId ?? bootId
  }

  public func accept(
    fix: LocationFix,
    settings: OdometerSettings,
    isMoving: Bool,
    currentBootId: String
  ) -> OdometerState {
    guard fix.isValid else { return self }
    if settings.accuracyThreshold > 0.0 && fix.accuracy > settings.accuracyThreshold {
      return self
    }

    let fixCoord = OdometerCoordinate(latitude: fix.latitude, longitude: fix.longitude)
    let measurementVariance = max(fix.accuracy * fix.accuracy, Self.minPositiveVariance)

    guard let currentAnchor = anchor, let currentEstimate = estimate, let currentVariance = variance else {
      return OdometerState(
        total: total,
        error: error,
        anchor: fixCoord,
        estimate: fixCoord,
        variance: measurementVariance,
        lastElapsedTimeMs: fix.elapsedRealtimeMs,
        bootId: currentBootId,
        anchorElapsedTimeMs: fix.elapsedRealtimeMs,
        anchorBootId: currentBootId
      )
    }

    let sameBoot = (bootId != nil && bootId == currentBootId)
    let seconds: Double?
    if sameBoot, let prevElapsed = lastElapsedTimeMs {
      seconds = Double(fix.elapsedRealtimeMs - prevElapsed) / 1000.0
    } else {
      seconds = nil
    }
    if let s = seconds, s <= 0.0 {
      return self
    }

    let isGap = seconds == nil || seconds! > Self.gapThresholdSeconds
    let position: OdometerCoordinate
    let nextVariance: Double

    if !settings.useKalmanFilter || isGap {
      position = fixCoord
      nextVariance = measurementVariance
    } else {
      let dt = seconds!
      let q = Self.processNoise(speed: fix.speed, profile: settings.kalmanProfile)
      let predicted = currentVariance + q * dt
      let gain = predicted / (predicted + measurementVariance)
      position = Self.interpolateInLocalMeters(from: currentEstimate, to: fixCoord, gain: gain)
      nextVariance = max((1.0 - gain) * predicted, Self.minPositiveVariance)
    }

    let rawStep = LocationDistance.meters(
      lat1: currentAnchor.latitude,
      lon1: currentAnchor.longitude,
      lat2: position.latitude,
      lon2: position.longitude
    )

    // Compute anomaly cap over elapsed time since the anchor (not just the last held fix).
    let sameAnchorBoot = (anchorBootId != nil && anchorBootId == currentBootId)
    let anchorSeconds: Double?
    if sameAnchorBoot, let aElapsed = anchorElapsedTimeMs {
      let dt = Double(fix.elapsedRealtimeMs - aElapsed) / 1000.0
      anchorSeconds = dt > 0.0 ? dt : nil
    } else {
      anchorSeconds = nil
    }

    let anomalyCap: Double
    let isUnusual: Bool
    if let s = anchorSeconds, s > 0.0 {
      anomalyCap = settings.maxImpliedSpeed * s
      isUnusual = rawStep > anomalyCap
    } else {
      anomalyCap = rawStep
      isUnusual = false
    }

    if isUnusual && settings.policy == .conservative {
      return self
    }

    let updated = OdometerState(
      total: total,
      error: error,
      anchor: currentAnchor,
      estimate: position,
      variance: nextVariance,
      lastElapsedTimeMs: fix.elapsedRealtimeMs,
      bootId: currentBootId,
      anchorElapsedTimeMs: anchorElapsedTimeMs,
      anchorBootId: anchorBootId
    )

    if !isGap && Self.shouldHold(rawStep: rawStep, fix: fix, isMoving: isMoving) {
      return updated
    }

    let step: Double
    if isUnusual && settings.policy == .adjust {
      step = min(rawStep, anomalyCap)
    } else {
      step = rawStep
    }

    let nextError = Self.updateError(currentError: error, rawStep: rawStep, fix: fix, isGap: isGap)
    return OdometerState(
      total: total + step,
      error: nextError,
      anchor: position,
      estimate: position,
      variance: nextVariance,
      lastElapsedTimeMs: fix.elapsedRealtimeMs,
      bootId: currentBootId,
      anchorElapsedTimeMs: fix.elapsedRealtimeMs,
      anchorBootId: currentBootId
    )
  }

  /// Keeps total and error, clears reference and Kalman state so untracked movement is never added.
  public func onStop() -> OdometerState {
    OdometerState(
      total: total,
      error: error,
      anchor: nil,
      estimate: nil,
      variance: nil,
      lastElapsedTimeMs: nil,
      bootId: nil
    )
  }

  /// Resets total to `value`, zeroes `error`, clears Kalman/hold state, and optionally anchors to a real fix.
  /// Never pass a synthetic `(0, 0)` fix as `anchorFix`.
  public func resetTo(value: Double, anchorFix: LocationFix?, currentBootId: String?) -> OdometerState {
    let safeTotal = value.isFinite && value >= 0.0 ? value : 0.0
    if let fix = anchorFix, fix.isValid {
      let coord = OdometerCoordinate(latitude: fix.latitude, longitude: fix.longitude)
      let variance = max(fix.accuracy * fix.accuracy, Self.minPositiveVariance)
      return OdometerState(
        total: safeTotal,
        error: 0.0,
        anchor: coord,
        estimate: coord,
        variance: variance,
        lastElapsedTimeMs: fix.elapsedRealtimeMs,
        bootId: currentBootId
      )
    }
    return OdometerState(
      total: safeTotal,
      error: 0.0,
      anchor: nil,
      estimate: nil,
      variance: nil,
      lastElapsedTimeMs: nil,
      bootId: nil
    )
  }

  public func toJson() -> String {
    var dict: [String: Any] = [
      "version": 1,
      "total": total,
      "error": error,
    ]
    if let anchor {
      dict["anchorLat"] = anchor.latitude
      dict["anchorLon"] = anchor.longitude
    }
    if let estimate {
      dict["estimateLat"] = estimate.latitude
      dict["estimateLon"] = estimate.longitude
    }
    if let variance {
      dict["variance"] = variance
    }
    if let lastElapsedTimeMs {
      dict["lastElapsedTimeMs"] = lastElapsedTimeMs
    }
    if let bootId {
      dict["bootId"] = bootId
    }
    if let anchorElapsedTimeMs {
      dict["anchorElapsedTimeMs"] = anchorElapsedTimeMs
    }
    if let anchorBootId {
      dict["anchorBootId"] = anchorBootId
    }
    guard
      let data = try? JSONSerialization.data(withJSONObject: dict, options: [.sortedKeys]),
      let text = String(data: data, encoding: .utf8)
    else {
      return "{}"
    }
    return text
  }

  private static func strictDouble(_ raw: Any?) -> Double? {
    guard let n = raw as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID() else { return nil }
    let d = n.doubleValue
    return d.isFinite ? d : nil
  }

  private static func strictInt64(_ raw: Any?) -> Int64? {
    guard let n = raw as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID() else { return nil }
    return n.int64Value
  }

  public static func fromJson(_ json: String) -> OdometerState? {
    guard
      let data = json.data(using: .utf8),
      let dict = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let total = strictDouble(dict["total"]),
      total >= 0.0
    else {
      return nil
    }
    let error = max(0.0, strictDouble(dict["error"]) ?? 0.0)
    let anchor: OdometerCoordinate?
    if let lat = strictDouble(dict["anchorLat"]),
      let lon = strictDouble(dict["anchorLon"])
    {
      anchor = OdometerCoordinate(latitude: lat, longitude: lon)
    } else {
      anchor = nil
    }
    let estimate: OdometerCoordinate?
    if let lat = strictDouble(dict["estimateLat"]),
      let lon = strictDouble(dict["estimateLon"])
    {
      estimate = OdometerCoordinate(latitude: lat, longitude: lon)
    } else {
      estimate = nil
    }
    let variance = strictDouble(dict["variance"])
    let lastElapsedTimeMs = strictInt64(dict["lastElapsedTimeMs"])
    let bootId = dict["bootId"] as? String
    let anchorElapsedTimeMs = strictInt64(dict["anchorElapsedTimeMs"]) ?? lastElapsedTimeMs
    let anchorBootId = (dict["anchorBootId"] as? String) ?? bootId
    return OdometerState(
      total: total,
      error: error,
      anchor: anchor,
      estimate: estimate,
      variance: variance,
      lastElapsedTimeMs: lastElapsedTimeMs,
      bootId: bootId,
      anchorElapsedTimeMs: anchorElapsedTimeMs,
      anchorBootId: anchorBootId
    )
  }

  // MARK: - Deterministic Cross-Platform Models

  static func processNoise(speed: Double?, profile: KalmanProfile) -> Double {
    let s = (speed != nil && speed!.isFinite && speed! >= 0.0) ? speed! : 0.0
    switch profile {
    case .aggressive:
      return max(4.0, (s * 2.0) * (s * 2.0))
    case .default:
      return max(1.0, s * s)
    case .conservative:
      return max(0.25, (s * 0.5) * (s * 0.5))
    }
  }

  static func interpolateInLocalMeters(
    from: OdometerCoordinate,
    to: OdometerCoordinate,
    gain: Double
  ) -> OdometerCoordinate {
    let g = min(1.0, max(0.0, gain))
    let metersPerDegLat = 111_320.0
    let metersPerDegLon = 111_320.0 * cos(from.latitude * .pi / 180.0)
    let dy = (to.latitude - from.latitude) * metersPerDegLat
    var dLon = to.longitude - from.longitude
    if dLon > 180.0 { dLon -= 360.0 }
    if dLon < -180.0 { dLon += 360.0 }
    let dx = dLon * metersPerDegLon
    let nextLat = from.latitude + (dy * g) / metersPerDegLat
    var nextLon: Double
    if abs(metersPerDegLon) > 1e-9 {
      nextLon = from.longitude + (dx * g) / metersPerDegLon
      if nextLon > 180.0 { nextLon -= 360.0 }
      if nextLon < -180.0 { nextLon += 360.0 }
    } else {
      nextLon = from.longitude
    }
    return OdometerCoordinate(latitude: nextLat, longitude: nextLon)
  }

  static func shouldHold(rawStep: Double, fix: LocationFix, isMoving: Bool) -> Bool {
    if !isMoving {
      let stationaryHold = max(25.0, fix.accuracy * 2.5)
      if rawStep < stationaryHold { return true }
    }
    let hasValidSpeed = fix.speed != nil && fix.speed!.isFinite && fix.speed! >= 0.5
    if !hasValidSpeed {
      let noSpeedHold = max(15.0, fix.accuracy * 4.5)
      if rawStep < noSpeedHold { return true }
    }
    return false
  }

  static func updateError(currentError: Double, rawStep: Double, fix: LocationFix, isGap: Bool) -> Double {
    if isGap {
      return currentError + fix.accuracy * 2.0 + rawStep * 0.05
    }
    return currentError + fix.accuracy * 0.1
  }
}
