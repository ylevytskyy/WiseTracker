import Foundation

/// Two owners share one significant-location-change monitor: the motion side and the geofence side (slice 10.2d
/// design section 5). Monitoring is on while either wants it. Each setter returns the call to make, if any: a start
/// when monitoring was off, a stop whenever nobody wants it (stop is idempotent and also removes a leftover of a dead
/// process).
public struct SignificantChangeOwners: Sendable, Equatable {
  public enum Action: Sendable, Equatable { case start, stop }

  private var motion = false
  private var geofence = false

  public init() {}

  public mutating func setMotion(_ on: Bool) -> Action? { change { $0.motion = on } }

  public mutating func setGeofence(_ on: Bool) -> Action? { change { $0.geofence = on } }

  private mutating func change(_ apply: (inout SignificantChangeOwners) -> Void) -> Action? {
    let wasOn = motion || geofence
    apply(&self)
    let isOn = motion || geofence
    if isOn { return wasOn ? nil : .start }
    return .stop
  }
}
