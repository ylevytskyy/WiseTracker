import Foundation

/// A raw location fix as the platform reports it. No ID yet. Never log these values.
public struct RawFix: Equatable {
  public var lat: Double
  public var lon: Double
  public var accuracyM: Double
  public var recordedWallMs: Int64
  public var recordedProtectedMs: Int64
  public var receivedProtectedMs: Int64
  public var simulated: Bool

  public init(
    lat: Double, lon: Double, accuracyM: Double, recordedWallMs: Int64,
    recordedProtectedMs: Int64, receivedProtectedMs: Int64, simulated: Bool
  ) {
    self.lat = lat
    self.lon = lon
    self.accuracyM = accuracyM
    self.recordedWallMs = recordedWallMs
    self.recordedProtectedMs = recordedProtectedMs
    self.receivedProtectedMs = receivedProtectedMs
    self.simulated = simulated
  }
}

public enum RejectReason: String {
  case invalid, duplicate, tooOld, beforeStart, afterTimeLimit, receivedAfterEnd, recordedAfterEnd
}

public struct GateJourney: Equatable {
  public var startedAtProtectedMs: Int64
  public var limitAtProtectedMs: Int64
  public var endCalledAtProtectedMs: Int64?

  public init(startedAtProtectedMs: Int64, limitAtProtectedMs: Int64, endCalledAtProtectedMs: Int64? = nil) {
    self.startedAtProtectedMs = startedAtProtectedMs
    self.limitAtProtectedMs = limitAtProtectedMs
    self.endCalledAtProtectedMs = endCalledAtProtectedMs
  }
}

/// Accepts or rejects one raw fix against the journey. Pure. The first matching reason wins,
/// in this order: invalid, recordedAfterEnd, receivedAfterEnd, afterTimeLimit, beforeStart,
/// tooOld, duplicate. Poor accuracy is never a reason to reject.
public enum LocationGate {
  /// A fix older than this (received minus recorded, protected clock) when it arrives is too old.
  public static let maxAgeMs: Int64 = 60_000

  public static func check(_ fix: RawFix, journey: GateJourney, isDuplicate: Bool) -> RejectReason? {
    let values = [fix.lat, fix.lon, fix.accuracyM]
    if values.contains(where: { !$0.isFinite }) || abs(fix.lat) > 90 || abs(fix.lon) > 180
      || fix.accuracyM < 0 || fix.recordedProtectedMs > fix.receivedProtectedMs
    {
      return .invalid
    }
    if let end = journey.endCalledAtProtectedMs {
      if fix.recordedProtectedMs >= end { return .recordedAfterEnd }
      if fix.receivedProtectedMs >= end { return .receivedAfterEnd }
    }
    if fix.recordedProtectedMs > journey.limitAtProtectedMs { return .afterTimeLimit }
    if fix.recordedProtectedMs < journey.startedAtProtectedMs { return .beforeStart }
    if fix.receivedProtectedMs - fix.recordedProtectedMs > maxAgeMs { return .tooOld }
    if isDuplicate { return .duplicate }
    return nil
  }
}
