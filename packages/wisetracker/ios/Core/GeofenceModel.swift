import Foundation

/// A validated geofence. `loiteringDelayMs` is 0 when absent; `extras` is nil when none.
public struct GeofenceDefinition: Sendable, Equatable {
  public let identifier: String
  public let latitude: Double
  public let longitude: Double
  public let radius: Double
  public let notifyOnEntry: Bool
  public let notifyOnExit: Bool
  public let notifyOnDwell: Bool
  public let loiteringDelayMs: Int64
  public let extras: [String: RuntimePayload]?

  public init(
    identifier: String, latitude: Double, longitude: Double, radius: Double, notifyOnEntry: Bool, notifyOnExit: Bool,
    notifyOnDwell: Bool, loiteringDelayMs: Int64, extras: [String: RuntimePayload]?
  ) {
    self.identifier = identifier
    self.latitude = latitude
    self.longitude = longitude
    self.radius = radius
    self.notifyOnEntry = notifyOnEntry
    self.notifyOnExit = notifyOnExit
    self.notifyOnDwell = notifyOnDwell
    self.loiteringDelayMs = loiteringDelayMs
    self.extras = extras
  }
}

public enum GeofenceValidationResult: Sendable, Equatable {
  case valid(GeofenceDefinition)
  case invalid(field: String, reason: String)
}

/// `entryState`: 0 outside, 1 inside, 2 pending exit.
public struct StoredGeofence: Sendable, Equatable {
  public let id: Int64
  public let definition: GeofenceDefinition
  public let entryState: Int
  public let hits: Int
  public let stateUpdatedAt: Int64?

  public init(id: Int64, definition: GeofenceDefinition, entryState: Int, hits: Int, stateUpdatedAt: Int64?) {
    self.id = id
    self.definition = definition
    self.entryState = entryState
    self.hits = hits
    self.stateUpdatedAt = stateUpdatedAt
  }
}

/// Checks a bridge payload map in a fixed order; the first failure wins (slice 10.1a design section 1).
/// `RuntimePayload` keeps booleans and numbers apart, so a boolean is never a number here.
public enum GeofenceValidator {
  private static let maxDelay: Int64 = 9_007_199_254_740_991

  public static func validate(_ input: [String: RuntimePayload]) -> GeofenceValidationResult {
    if let v = input["vertices"], v != .null {
      return .invalid(field: "vertices", reason: "polygon geofences not supported yet")
    }
    guard case .string(let identifier)? = input["identifier"], !identifier.isEmpty else {
      return .invalid(field: "identifier", reason: "must be a non-empty string")
    }
    guard let latitude = number(input["latitude"]), latitude.isFinite, latitude >= -90, latitude <= 90 else {
      return .invalid(field: "latitude", reason: "must be a number from -90 to 90")
    }
    guard let longitude = number(input["longitude"]), longitude.isFinite, longitude >= -180, longitude <= 180 else {
      return .invalid(field: "longitude", reason: "must be a number from -180 to 180")
    }
    guard let radius = number(input["radius"]), radius.isFinite, radius > 0 else {
      return .invalid(field: "radius", reason: "must be a number above 0")
    }
    var flags: [Bool] = []
    for key in ["notifyOnEntry", "notifyOnExit", "notifyOnDwell"] {
      switch input[key] {
      case nil, .null?: flags.append(false)
      case .bool(let b)?: flags.append(b)
      default: return .invalid(field: key, reason: "must be a boolean")
      }
    }
    guard let delay = delay(input["loiteringDelay"]) else {
      return .invalid(field: "loiteringDelay", reason: "must be an integer from 0 to 9007199254740991")
    }
    var extras: [String: RuntimePayload]?
    switch input["extras"] {
    case nil, .null?: extras = nil
    case .object(let m)?: extras = m
    default: return .invalid(field: "extras", reason: "must be an object")
    }
    return .valid(
      GeofenceDefinition(
        identifier: identifier, latitude: latitude, longitude: longitude, radius: radius, notifyOnEntry: flags[0],
        notifyOnExit: flags[1], notifyOnDwell: flags[2], loiteringDelayMs: delay, extras: extras))
  }

  private static func number(_ v: RuntimePayload?) -> Double? {
    switch v {
    case .int(let i)?: return Double(i)
    case .double(let d)?: return d
    default: return nil
    }
  }

  /// Nil means invalid. An absent delay is 0.
  private static func delay(_ v: RuntimePayload?) -> Int64? {
    switch v {
    case nil, .null?: return 0
    case .int(let i)?: return i >= 0 && Int64(i) <= maxDelay ? Int64(i) : nil
    case .double(let d)?:
      guard d.isFinite, d == d.rounded(.down), d >= 0, d <= Double(maxDelay) else { return nil }
      return Int64(d)
    default: return nil
    }
  }
}
