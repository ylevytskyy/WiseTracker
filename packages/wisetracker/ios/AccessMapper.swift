import CoreLocation
import Foundation

/// While Using access cannot start location updates from the background, so tracking in limited
/// mode is only turned on while the app is open. The core retries until it works.
enum TrackingGate {
  static func allows(mode: Mode, appIsActive: Bool) -> Bool {
    return mode == .full || appIsActive
  }
}

/// Turns the system's authorization and accuracy setting into the core's access level.
/// Approximate location is its own level because the core refuses to track on it.
enum AccessMapper {
  static func level(_ status: CLAuthorizationStatus, precise: Bool) -> AccessLevel {
    switch status {
    case .authorizedAlways: return precise ? .always : .approximate
    case .authorizedWhenInUse: return precise ? .whileUsing : .approximate
    default: return .noAccess
    }
  }
}
