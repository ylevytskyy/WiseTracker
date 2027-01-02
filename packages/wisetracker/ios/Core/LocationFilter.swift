import Foundation

public enum LocationFilterPolicy: String, Sendable, Equatable {
  case conservative = "Conservative"
  case adjust = "Adjust"
  case passThrough = "PassThrough"

  public static func fromString(_ raw: String) -> LocationFilterPolicy {
    switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
    case "conservative": return .conservative
    case "adjust": return .adjust
    case "passthrough", "pass_through": return .passThrough
    default: return .conservative
    }
  }
}

public enum LocationFilterRejectionReason: String, Sendable, Equatable {
  case lowAccuracy = "low-accuracy"
  case impliedSpeed = "implied-speed"
  case outlierCapped = "outlier-capped"
}

public struct LocationFilterSettings: Sendable, Equatable {
  public var policy: LocationFilterPolicy
  public var trackingAccuracyThreshold: Double
  public var maxImpliedSpeed: Double
  public var burstWindowSeconds: Double
  public var maxBurstDistanceMeters: Double
  public var rollingWindow: Int
  public var filterDebug: Bool

  public init(
    policy: LocationFilterPolicy = .conservative,
    trackingAccuracyThreshold: Double = 100.0,
    maxImpliedSpeed: Double = 60.0,
    burstWindowSeconds: Double = 10.0,
    maxBurstDistanceMeters: Double = 300.0,
    rollingWindow: Int = 5,
    filterDebug: Bool = false
  ) {
    self.policy = policy
    self.trackingAccuracyThreshold =
      trackingAccuracyThreshold.isFinite && trackingAccuracyThreshold >= 0.0 ? trackingAccuracyThreshold : 100.0
    self.maxImpliedSpeed = maxImpliedSpeed.isFinite && maxImpliedSpeed > 0.0 ? maxImpliedSpeed : 60.0
    self.burstWindowSeconds = burstWindowSeconds.isFinite && burstWindowSeconds > 0.0 ? burstWindowSeconds : 10.0
    self.maxBurstDistanceMeters =
      maxBurstDistanceMeters.isFinite && maxBurstDistanceMeters > 0.0 ? maxBurstDistanceMeters : 300.0
    self.rollingWindow = min(20, max(3, rollingWindow))
    self.filterDebug = filterDebug
  }

  public static func effective(from config: NormalizedConfig) -> LocationFilterSettings {
    var policy: LocationFilterPolicy = .conservative
    if case .string(let s) = config.value(at: "geolocation.filter.policy") {
      policy = LocationFilterPolicy.fromString(s)
    }
    if !config.explicitFilterPolicy {
      let isBelowHigh: Bool
      switch config.value(at: "geolocation.desiredAccuracy") {
      case .int(let v): isBelowHigh = v > 10
      case .double(let d): isBelowHigh = d > 10.0
      case .string(let s):
        let lower = s.lowercased()
        isBelowHigh = lower == "medium" || lower == "low" || lower == "verylow" || lower == "very_low" || lower == "lowest"
      default:
        isBelowHigh = false
      }
      if isBelowHigh {
        policy = .passThrough
      }
    }

    let accThreshold = numeric(config.value(at: "geolocation.filter.trackingAccuracyThreshold")) ?? 100.0
    let maxSpeed = numeric(config.value(at: "geolocation.filter.maxImpliedSpeed")) ?? 60.0
    let burstWin = numeric(config.value(at: "geolocation.filter.burstWindow")) ?? 10.0
    let maxBurst = numeric(config.value(at: "geolocation.filter.maxBurstDistance")) ?? 300.0
    let rolling = intVal(config.value(at: "geolocation.filter.rollingWindow")) ?? 5
    let debug: Bool
    if case .bool(let b) = config.value(at: "geolocation.filter.filterDebug") {
      debug = b
    } else {
      debug = false
    }

    return LocationFilterSettings(
      policy: policy,
      trackingAccuracyThreshold: accThreshold,
      maxImpliedSpeed: maxSpeed,
      burstWindowSeconds: burstWin,
      maxBurstDistanceMeters: maxBurst,
      rollingWindow: rolling,
      filterDebug: debug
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

  private static func intVal(_ payload: RuntimePayload?) -> Int? {
    guard let payload else { return nil }
    switch payload {
    case .int(let i): return i
    case .double(let d): return d.isFinite ? Int(d) : nil
    default: return nil
    }
  }
}

public enum LocationFilterDecision: Sendable, Equatable {
  /// Fix accepted with its original coordinates untouched and an internal step distance in metres.
  case accept(original: LocationFix, acceptedStepMeters: Double)
  /// Fix rejected without mutating filter reference or burst state.
  case reject(original: LocationFix, reason: LocationFilterRejectionReason, accuracy: Double, threshold: Double)
  /// Malformed or out-of-order fix ignored silently (logged only, no `locationfilter` event).
  case ignore(reason: String)

  public func rejectionEventPayload(nowElapsedMs: Int64? = nil) -> RuntimePayload? {
    guard case .reject(let original, let reason, let accuracy, let threshold) = self else {
      return nil
    }
    return .object([
      "location": original.toRecordPayload(nowElapsedMs: nowElapsedMs),
      "reason": .string(reason.rawValue),
      "accuracy": .double(accuracy),
      "trackingAccuracyThreshold": .double(threshold),
    ])
  }
}

private struct BurstMetrics: Sendable, Equatable {
  let startElapsedMs: Int64
  let anchorLat: Double
  let anchorLon: Double
  let sumLat: Double
  let sumLon: Double
  let count: Int

  var averageLat: Double { sumLat / Double(count) }
  var averageLon: Double { sumLon / Double(count) }

  static func startingAt(_ fix: LocationFix) -> BurstMetrics {
    BurstMetrics(
      startElapsedMs: fix.elapsedRealtimeMs,
      anchorLat: fix.latitude,
      anchorLon: fix.longitude,
      sumLat: fix.latitude,
      sumLon: fix.longitude,
      count: 1
    )
  }

  func addCandidate(
    _ fix: LocationFix,
    burstWindowSeconds: Double,
    maxBurstDistanceMeters: Double
  ) -> BurstMetrics {
    let dt = Double(fix.elapsedRealtimeMs - startElapsedMs) / 1000.0
    let dist = LocationDistance.meters(
      lat1: anchorLat,
      lon1: anchorLon,
      lat2: fix.latitude,
      lon2: fix.longitude
    )
    if dt >= 0.0 && dt <= burstWindowSeconds && dist <= maxBurstDistanceMeters {
      return BurstMetrics(
        startElapsedMs: startElapsedMs,
        anchorLat: anchorLat,
        anchorLon: anchorLon,
        sumLat: sumLat + fix.latitude,
        sumLon: sumLon + fix.longitude,
        count: count + 1
      )
    }
    return BurstMetrics.startingAt(fix)
  }
}

/// Multi-policy tracking location filter per spec §4.3 / Phase 3 §3.7.
/// Never mutates delivered coordinates; rejected fixes never mutate reference or burst state.
public final class LocationFilter {
  private struct AcceptedSample {
    let impliedSpeed: Double
  }

  private var reference: LocationFix?

  /// False until the first fix of a track is accepted.
  var hasReference: Bool { reference != nil }
  private var recent: [AcceptedSample] = []
  private var burst: BurstMetrics?

  public init() {}

  public func reset() {
    reference = nil
    recent.removeAll()
    burst = nil
  }

  public func evaluate(
    _ fix: LocationFix,
    settings: LocationFilterSettings,
    activeDistanceFilter: Double = 0.0
  ) -> LocationFilterDecision {
    guard fix.isValid else {
      return .ignore(reason: "invalid")
    }

    let limit = settings.trackingAccuracyThreshold
    if limit > 0.0 && fix.accuracy > limit {
      return .reject(original: fix, reason: .lowAccuracy, accuracy: fix.accuracy, threshold: limit)
    }

    guard let previous = reference else {
      return accept(fix: fix, step: 0.0, seconds: 0.0, nextBurst: nil, rollingWindow: settings.rollingWindow)
    }

    let seconds = Double(fix.elapsedRealtimeMs - previous.elapsedRealtimeMs) / 1000.0
    if seconds <= 0.0 {
      return .ignore(reason: "out-of-order")
    }

    let rawStep = LocationDistance.meters(
      lat1: previous.latitude,
      lon1: previous.longitude,
      lat2: fix.latitude,
      lon2: fix.longitude
    )
    let impliedSpeed = rawStep / seconds
    let speedLimit = settings.maxImpliedSpeed * seconds
    let jumpSpike = seconds <= settings.burstWindowSeconds && rawStep > settings.maxBurstDistanceMeters
    let speedSpike = impliedSpeed > settings.maxImpliedSpeed

    let currentBurst = burst ?? BurstMetrics.startingAt(previous)
    let candidateBurst = currentBurst.addCandidate(
      fix,
      burstWindowSeconds: settings.burstWindowSeconds,
      maxBurstDistanceMeters: settings.maxBurstDistanceMeters
    )
    let expectedLimit = expectedTravelLimit(
      previous: previous,
      fix: fix,
      seconds: seconds,
      candidateBurst: candidateBurst,
      settings: settings
    )
    let outlier = expectedLimit != nil && rawStep > expectedLimit!

    if settings.policy == .conservative {
      if jumpSpike || speedSpike {
        return .reject(original: fix, reason: .impliedSpeed, accuracy: fix.accuracy, threshold: limit)
      }
      if outlier {
        return .reject(original: fix, reason: .outlierCapped, accuracy: fix.accuracy, threshold: limit)
      }
    }

    var acceptedStep = rawStep
    if settings.policy == .adjust {
      if jumpSpike {
        acceptedStep = min(acceptedStep, settings.maxBurstDistanceMeters)
      }
      if outlier, let expectedLimit {
        let safeDF = activeDistanceFilter.isFinite && activeDistanceFilter > 0.0 ? activeDistanceFilter : 0.0
        let cap = max(safeDF, expectedLimit)
        acceptedStep = min(acceptedStep, cap)
      }
    }

    // Final step-speed clamp applies under every policy.
    acceptedStep = min(acceptedStep, speedLimit)
    return accept(
      fix: fix,
      step: acceptedStep,
      seconds: seconds,
      nextBurst: candidateBurst,
      rollingWindow: settings.rollingWindow
    )
  }

  private func expectedTravelLimit(
    previous: LocationFix,
    fix: LocationFix,
    seconds: Double,
    candidateBurst: BurstMetrics,
    settings: LocationFilterSettings
  ) -> Double? {
    if settings.policy == .passThrough || recent.count < 3 {
      return nil
    }
    let medianSpeed = Self.median(recent.map { $0.impliedSpeed })
    let prevSpeed = Self.validSpeed(previous.speed) ?? 0.0
    let fixSpeed = Self.validSpeed(fix.speed) ?? 0.0
    let referenceSpeed = max(medianSpeed, max(prevSpeed, fixSpeed))
    let burstOffset: Double
    if candidateBurst.count > 1 {
      burstOffset = LocationDistance.meters(
        lat1: previous.latitude,
        lon1: previous.longitude,
        lat2: candidateBurst.averageLat,
        lon2: candidateBurst.averageLon
      )
    } else {
      burstOffset = 0.0
    }
    return max(referenceSpeed * seconds, burstOffset) + previous.accuracy + fix.accuracy
  }

  private func accept(
    fix: LocationFix,
    step: Double,
    seconds: Double,
    nextBurst: BurstMetrics?,
    rollingWindow: Int
  ) -> LocationFilterDecision {
    reference = fix
    burst = nextBurst ?? BurstMetrics.startingAt(fix)
    if seconds > 0.0 {
      recent.append(AcceptedSample(impliedSpeed: step / seconds))
      while recent.count > rollingWindow {
        recent.removeFirst()
      }
    }
    return .accept(original: fix, acceptedStepMeters: step)
  }

  private static func validSpeed(_ s: Double?) -> Double? {
    guard let s, s.isFinite, s >= 0.0 else { return nil }
    return s
  }

  private static func median(_ values: [Double]) -> Double {
    guard !values.isEmpty else { return 0.0 }
    let sorted = values.sorted()
    let mid = sorted.count / 2
    if sorted.count % 2 == 1 {
      return sorted[mid]
    }
    return (sorted[mid - 1] + sorted[mid]) / 2.0
  }
}
