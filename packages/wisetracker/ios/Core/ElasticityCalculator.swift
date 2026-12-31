import Foundation

/// Rounding strategy for speed buckets (5 m/s) in distance-filter elasticity.
public enum ElasticityRoundingStrategy: String, Sendable, Equatable {
  /// Default: rounds speed up to the next 5 m/s multiple (`ceil(speed / 5) * 5`),
  /// matching published examples (7.7 m/s -> 10, 27 m/s -> 30).
  case roundUp
  /// Rounds to nearest 5 m/s multiple using half-up (`floor(speed / 5 + 0.5) * 5`).
  case nearest

  public func roundSpeed(_ speedMetersPerSecond: Double) -> Double {
    switch self {
    case .roundUp:
      return ceil(speedMetersPerSecond / 5.0) * 5.0
    case .nearest:
      return floor(speedMetersPerSecond / 5.0 + 0.5) * 5.0
    }
  }
}

public struct ElasticitySettings: Sendable, Equatable {
  public var distanceFilter: Double
  public var disableElasticity: Bool
  public var elasticityMultiplier: Double
  public var trackingAccuracyThreshold: Double
  public var roundingStrategy: ElasticityRoundingStrategy

  public init(
    distanceFilter: Double = 10.0,
    disableElasticity: Bool = false,
    elasticityMultiplier: Double = 1.0,
    trackingAccuracyThreshold: Double = 100.0,
    roundingStrategy: ElasticityRoundingStrategy = .roundUp
  ) {
    self.distanceFilter = distanceFilter
    self.disableElasticity = disableElasticity
    self.elasticityMultiplier = elasticityMultiplier
    self.trackingAccuracyThreshold = trackingAccuracyThreshold
    self.roundingStrategy = roundingStrategy
  }

  public static func from(
    config: NormalizedConfig,
    roundingStrategy: ElasticityRoundingStrategy = .roundUp
  ) -> ElasticitySettings {
    let base = numeric(config.value(at: "geolocation.distanceFilter")) ?? 10.0
    let disabled: Bool
    if case .bool(let b) = config.value(at: "geolocation.disableElasticity") {
      disabled = b
    } else {
      disabled = false
    }
    let mult = numeric(config.value(at: "geolocation.elasticityMultiplier")) ?? 1.0
    let accThreshold = numeric(config.value(at: "geolocation.filter.trackingAccuracyThreshold")) ?? 100.0
    return ElasticitySettings(
      distanceFilter: base,
      disableElasticity: disabled,
      elasticityMultiplier: mult,
      trackingAccuracyThreshold: accThreshold,
      roundingStrategy: roundingStrategy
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

public struct ElasticityUpdateResult: Sendable, Equatable {
  public let effectiveDistanceFilter: Double
  public let changed: Bool

  public init(effectiveDistanceFilter: Double, changed: Bool) {
    self.effectiveDistanceFilter = effectiveDistanceFilter
    self.changed = changed
  }
}

/// Pure distance-filter elasticity calculator per spec §4.2 / Phase 3 §3.6.
public enum ElasticityCalculator {
  public static let fallbackAccuracyThresholdMeters: Double = 100.0

  public static func compute(
    speed: Double?,
    accuracy: Double,
    currentDistanceFilter: Double,
    settings: ElasticitySettings
  ) -> Double {
    let base = settings.distanceFilter.isFinite && settings.distanceFilter > 0.0 ? settings.distanceFilter : 0.0
    if base <= 0.0
      || settings.disableElasticity
      || !settings.elasticityMultiplier.isFinite
      || settings.elasticityMultiplier <= 0.0
    {
      return base
    }

    let accuracyLimit =
      settings.trackingAccuracyThreshold.isFinite && settings.trackingAccuracyThreshold > 0.0
      ? settings.trackingAccuracyThreshold
      : fallbackAccuracyThresholdMeters

    if !accuracy.isFinite || accuracy < 0.0 || accuracy > accuracyLimit {
      return currentDistanceFilter
    }

    guard let speed, speed.isFinite, speed >= 0.0 else {
      return currentDistanceFilter
    }

    let roundedSpeed = settings.roundingStrategy.roundSpeed(speed)
    let scaled = (roundedSpeed / 5.0) * base * settings.elasticityMultiplier
    return max(base, scaled)
  }
}

/// Stateful tracker that remembers the active effective distance filter and reports only real changes
/// so native location requests are not re-issued redundantly.
public struct ElasticityTracker: Sendable, Equatable {
  public private(set) var activeDistanceFilter: Double

  public init(settings: ElasticitySettings) {
    self.activeDistanceFilter =
      settings.distanceFilter.isFinite && settings.distanceFilter > 0.0 ? settings.distanceFilter : 0.0
  }

  public mutating func reset(to settings: ElasticitySettings) -> ElasticityUpdateResult {
    let next =
      settings.distanceFilter.isFinite && settings.distanceFilter > 0.0 ? settings.distanceFilter : 0.0
    let changed = next != activeDistanceFilter
    activeDistanceFilter = next
    return ElasticityUpdateResult(effectiveDistanceFilter: next, changed: changed)
  }

  public mutating func update(
    speed: Double?,
    accuracy: Double,
    settings: ElasticitySettings
  ) -> ElasticityUpdateResult {
    let next = ElasticityCalculator.compute(
      speed: speed,
      accuracy: accuracy,
      currentDistanceFilter: activeDistanceFilter,
      settings: settings
    )
    let changed = next != activeDistanceFilter
    activeDistanceFilter = next
    return ElasticityUpdateResult(effectiveDistanceFilter: next, changed: changed)
  }
}
