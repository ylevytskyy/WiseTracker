import Foundation

/// `accuracy` in metres; `monotonicMs` is the monotonic time of the fix (0 when unused).
public struct GeofenceFix: Sendable, Equatable {
  public let lat: Double
  public let lon: Double
  public let accuracy: Double
  public let monotonicMs: Int64
  /// Wall time of the fix in ms; 0 when unknown (the transition service then uses its own clock).
  public let timeMs: Int64

  public init(lat: Double, lon: Double, accuracy: Double, monotonicMs: Int64 = 0, timeMs: Int64 = 0) {
    self.lat = lat
    self.lon = lon
    self.accuracy = accuracy
    self.monotonicMs = monotonicMs
    self.timeMs = timeMs
  }

  /// Finite coordinates in range and a finite accuracy above 0.
  var isUsable: Bool {
    accuracy.isFinite && accuracy > 0 && lat.isFinite && lon.isFinite && lat >= -90 && lat <= 90 && lon >= -180
      && lon <= 180
  }
}

public struct GeofenceLast: Sendable, Equatable {
  public let lat: Double
  public let lon: Double
  public let monotonicMs: Int64

  public init(lat: Double, lon: Double, monotonicMs: Int64) {
    self.lat = lat
    self.lon = lon
    self.monotonicMs = monotonicMs
  }
}

public enum GeofenceSelector {
  public static func searchRadius(proximityRadius: Double, accuracy: Double) -> Double {
    max(1000, proximityRadius) + max(0, accuracy)
  }

  public static func boxDistance(searchRadius: Double, maxStoredRadius: Double) -> Double { searchRadius + maxStoredRadius }

  /// `candidates` are the store's box rows plus every row with a non-zero entry state; duplicates are allowed.
  public static func select(
    location: GeofenceFix, candidates: [StoredGeofence], capacity: Int, proximityRadius: Double,
    maxRegisterableRadius: Double?
  ) -> [StoredGeofence] {
    let search = searchRadius(proximityRadius: proximityRadius, accuracy: location.accuracy)
    struct Ranked {
      let row: StoredGeofence
      let edge: Double
      let centre: Double
    }
    var seen = Set<Int64>()
    var ranked: [Ranked] = []
    for row in candidates where seen.insert(row.id).inserted {
      if let limit = maxRegisterableRadius, row.definition.radius > limit { continue }
      let centre = GeoMath.haversineMeters(location.lat, location.lon, row.definition.latitude, row.definition.longitude)
      let edge = max(0, centre - row.definition.radius)
      if row.entryState != 0 || edge <= search { ranked.append(Ranked(row: row, edge: edge, centre: centre)) }
    }
    ranked.sort { a, b in
      let ao = a.row.entryState == 0
      let bo = b.row.entryState == 0
      if ao != bo { return !ao }
      if a.edge != b.edge { return a.edge < b.edge }
      if a.centre != b.centre { return a.centre < b.centre }
      return a.row.id < b.row.id
    }
    return ranked.prefix(max(0, capacity)).map { $0.row }
  }

  /// The geofences-mode rule when everything fits: drop too-large rows, keep the rest in id order.
  public static func selectAll(_ all: [StoredGeofence], capacity: Int, maxRegisterableRadius: Double?) -> [StoredGeofence] {
    Array(
      all.filter { maxRegisterableRadius == nil || $0.definition.radius <= maxRegisterableRadius! }
        .sorted { $0.id < $1.id }
        .prefix(max(0, capacity)))
  }
}

public enum GeofenceSlots {
  public static func ios(foreignRegionCount: Int) -> Int { max(0, 20 - 1 - foreignRegionCount) }

  public static func android(lowered: Int?) -> Int { max(0, min(96, lowered ?? 96)) }

  public static func lowerAfterTooMany(currentRegistered: Int) -> Int { max(0, currentRegistered) }
}

public enum GeofenceTrigger {
  public static func shouldEvaluate(last: GeofenceLast?, fix: GeofenceFix, proximityRadius: Double) -> Bool {
    if !fix.isUsable { return false }
    guard let last else { return true }
    let (diff, overflow) = fix.monotonicMs.subtractingReportingOverflow(last.monotonicMs)
    if overflow || max(0, diff) >= 60_000 { return true }
    return GeoMath.haversineMeters(last.lat, last.lon, fix.lat, fix.lon) >= max(1000, proximityRadius) / 2
  }
}

public enum GeofenceRequestId {
  private static let prefix = "wisetracker.geofence."

  public static func of(_ id: Int64) -> String { prefix + String(id) }

  /// The id of a request id made by `of`; nil for anything else.
  public static func parse(_ requestId: String) -> Int64? {
    guard requestId.hasPrefix(prefix) else { return nil }
    let digits = requestId.dropFirst(prefix.count)
    guard !digits.isEmpty, digits.utf8.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }), let v = Int64(digits), v > 0 else { return nil }
    return v
  }
}
