import Foundation

public enum WakePlatform: String, Sendable { case ios = "IOS", android = "ANDROID" }

/// What wakes the app in geofences-only mode (slice 10.2d design section 1). iOS reads `proximity` as "geofence
/// significant changes on" and never has `highAccuracyUpdates`.
public struct GeofenceWake: Sendable, Equatable {
  public let proximity: Bool
  public let highAccuracyUpdates: Bool
}

public enum GeofenceWakePlan {
  public static func of(
    enabled: Bool, mode: GeofenceTrackingMode, storedCount: Int, capacity: Int, highAccuracy: Bool, platform: WakePlatform
  ) -> GeofenceWake {
    let geofences = enabled && mode == .geofences
    return GeofenceWake(
      proximity: geofences && storedCount > capacity, highAccuracyUpdates: geofences && highAccuracy && platform == .android)
  }
}

/// The wake-up trigger of geofences-only mode over capacity (decision 10). Blocking, called on the coordinator worker.
/// `arm` replaces any previous trigger; `disarm` is idempotent and works in a fresh process. Never log the centre.
/// `exitIfOutside`: fire an exit at once when the device is already outside (design review fix 8).
public protocol ProximityTriggerPort: AnyObject, Sendable {
  func arm(centreLat: Double?, centreLon: Double?, radiusM: Double, exitIfOutside: Bool)
  func disarm()
}

public final class NoProximityTrigger: ProximityTriggerPort, @unchecked Sendable {
  public init() {}
  public func arm(centreLat: Double?, centreLon: Double?, radiusM: Double, exitIfOutside: Bool) {}
  public func disarm() {}
}
