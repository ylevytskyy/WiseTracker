import Foundation

public enum SaveReason: String { case first, moved, stillInterval, last }
public enum Movement: String { case moving, still }
public enum Decision: Equatable {
  case save(SaveReason)
  case skip
  case reject(RejectReason)
}
public struct SamplerEvent: Equatable {
  public enum Kind: String { case delayed, gap }
  public var kind: Kind
  /// When the unbroken stretch began: the last accepted location's arrival, or the journey start.
  public var sinceMs: Int64
}

/// Mean earth radius in metres used for every distance.
public let earthRadiusMeters = 6_371_008.8

public func haversineMeters(_ lat1: Double, _ lon1: Double, _ lat2: Double, _ lon2: Double) -> Double {
  let p1 = lat1 * .pi / 180, p2 = lat2 * .pi / 180
  let dp = p2 - p1, dl = (lon2 - lon1) * .pi / 180
  let a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
  return 2 * earthRadiusMeters * asin(min(1, sqrt(a)))
}

/// Decides which accepted locations to save, tracks moving or still, and reports delays and gaps.
/// Pure: all times are protected-clock ms passed in. One instance per journey.
public final class Sampler {
  public static let minDistanceM = 30.0
  public static let minIntervalMs: Int64 = 5_000
  public static let stillAfterMs: Int64 = 300_000
  public static let stillIntervalMs: Int64 = 300_000
  public static let delayedAfterMs: Int64 = 120_000

  public private(set) var movement: Movement = .moving
  private var journey: GateJourney
  private var lastSaved: RawFix?
  private var savedKeys = Set<String>()
  private var pendingLast: RawFix?
  private var anchor: RawFix?
  private var lastArrivalMs: Int64
  private var delayedReported = false
  private var gapReported = false

  public init(startedAtProtectedMs: Int64, limitAtProtectedMs: Int64) {
    journey = GateJourney(
      startedAtProtectedMs: startedAtProtectedMs, limitAtProtectedMs: limitAtProtectedMs)
    lastArrivalMs = startedAtProtectedMs
  }

  /// From now on, locations recorded or received at or after this time are rejected.
  /// Repeated calls keep the earliest time.
  public func endCalled(atProtectedMs: Int64) {
    journey.endCalledAtProtectedMs = min(journey.endCalledAtProtectedMs ?? atProtectedMs, atProtectedMs)
  }

  /// Same recorded time and position. Negative zero counts as zero.
  private func key(_ f: RawFix) -> String {
    let lat = f.lat == 0 ? 0.0 : f.lat, lon = f.lon == 0 ? 0.0 : f.lon
    return "\(f.recordedWallMs)|\(lat)|\(lon)"
  }

  private func isDuplicate(_ fix: RawFix) -> Bool {
    let k = key(fix)
    if savedKeys.contains(k) { return true }
    if let p = pendingLast { return key(p) == k }
    return false
  }

  public func accept(_ fix: RawFix) -> Decision {
    if let reason = LocationGate.check(fix, journey: journey, isDuplicate: isDuplicate(fix)) {
      return .reject(reason)
    }
    updateMovement(fix)
    lastArrivalMs = fix.receivedProtectedMs
    delayedReported = false
    guard let saved = lastSaved else { return save(fix, .first) }
    let sinceSaved = fix.recordedProtectedMs - saved.recordedProtectedMs
    switch movement {
    case .moving:
      let d = haversineMeters(saved.lat, saved.lon, fix.lat, fix.lon)
      if d >= Sampler.minDistanceM && sinceSaved >= Sampler.minIntervalMs { return save(fix, .moved) }
    case .still:
      if sinceSaved >= Sampler.stillIntervalMs { return save(fix, .stillInterval) }
    }
    // Keep only a fix recorded later than the last saved one and any other pending one.
    if fix.recordedProtectedMs > saved.recordedProtectedMs
      && fix.recordedProtectedMs > (pendingLast?.recordedProtectedMs ?? Int64.min)
    {
      pendingLast = fix
    }
    return .skip
  }

  /// The last fresh location, when it was skipped. The caller saves it when the journey ends.
  public func finish() -> (fix: RawFix, reason: SaveReason)? {
    guard let f = pendingLast else { return nil }
    pendingLast = nil
    return (f, .last)
  }

  /// Call periodically. recordingKnown false means the recording state can't be told: a gap.
  public func tick(nowMs: Int64, recordingKnown: Bool) -> [SamplerEvent] {
    if !recordingKnown {
      if gapReported { return [] }
      gapReported = true
      return [SamplerEvent(kind: .gap, sinceMs: lastArrivalMs)]
    }
    gapReported = false
    if movement == .moving && !delayedReported && nowMs - lastArrivalMs >= Sampler.delayedAfterMs {
      delayedReported = true
      return [SamplerEvent(kind: .delayed, sinceMs: lastArrivalMs)]
    }
    return []
  }

  private func save(_ fix: RawFix, _ reason: SaveReason) -> Decision {
    lastSaved = fix
    savedKeys.insert(key(fix))
    pendingLast = nil
    return .save(reason)
  }

  /// Still after 5 minutes without clear movement; clear movement means the distance minus both
  /// accuracies is at least 30 m from where the phone last clearly moved.
  private func updateMovement(_ fix: RawFix) {
    guard let a = anchor else {
      anchor = fix
      return
    }
    let d = haversineMeters(a.lat, a.lon, fix.lat, fix.lon) - a.accuracyM - fix.accuracyM
    if d >= Sampler.minDistanceM {
      movement = .moving
      anchor = fix
    } else if movement == .moving && fix.recordedProtectedMs - a.recordedProtectedMs >= Sampler.stillAfterMs {
      movement = .still
    }
  }
}
