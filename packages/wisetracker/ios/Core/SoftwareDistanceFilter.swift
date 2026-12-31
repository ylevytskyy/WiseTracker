import Foundation

/// The distance filter, applied to delivered fixes instead of by Core Location.
///
/// iOS 27 releases a backgrounded app's keep-alive when its CLLocationManager has a distance filter set: locationd logs
/// "#provisional force intermediation - high dF or acc(#cblsPowerSaver)", drops the "Location subscription"
/// assertion and the app is suspended about a second after it stops being in use (iPhone 13 Pro, 2026-12-14 and
/// 2026-12-15). With kCLDistanceFilterNone the assertion stays. So the OS filter is always off and this drops every
/// fix closer than the filter to the last fix it let through.
public struct SoftwareDistanceFilter: Sendable {
  private var lastPassed: LocationFix?

  public init() {}

  /// The distance filter to give Core Location for a requested one: always none (0).
  public static func osDistanceFilterMeters(for requestedMeters: Double) -> Double { 0 }

  /// The fixes that are at least `distanceFilterMeters` from the last fix that passed (all of them when it is 0).
  public mutating func admit(_ fixes: [LocationFix], distanceFilterMeters: Double) -> [LocationFix] {
    let limit = distanceFilterMeters.isFinite && distanceFilterMeters > 0 ? distanceFilterMeters : 0
    var passed: [LocationFix] = []
    for fix in fixes {
      if limit > 0, let last = lastPassed,
        LocationDistance.meters(
          lat1: last.latitude, lon1: last.longitude, lat2: fix.latitude, lon2: fix.longitude) < limit
      {
        continue
      }
      lastPassed = fix
      passed.append(fix)
    }
    return passed
  }

  /// Forgets the last fix, so the next one passes (a new stream).
  public mutating func reset() {
    lastPassed = nil
  }
}
