import Foundation

/// How the first state of a newly registered geofence is learned (slice 10.2c design section 4).
public enum InitialCheckMode: String, Sendable {
  /// Android: the OS initial trigger delivers ENTER; with the option off the service checks one fresh fix.
  case OS_TRIGGER
  /// iOS: `requestState(for:)` per registered region, answered through `onInitialState`.
  case REQUEST_STATE
}

public enum GeofenceInitialState: String, Sendable { case INSIDE, OUTSIDE, UNKNOWN }

/// Asks the platform for the current state of these regions; the answers come back as `onInitialState`.
public protocol InitialStatePort: AnyObject, Sendable {
  func request(_ requestIds: [String])
}

public final class NoInitialState: InitialStatePort, @unchecked Sendable {
  public init() {}
  public func request(_ requestIds: [String]) {}
}

/// Keeps location updates and a due-time timer alive while a dwell is pending (TIMER mode only, decision 9 choice A).
/// `earliestDueAtMs` nil: release everything. Called by the service after every commit, `check()` and `onStopped()`.
public protocol DwellKeepAlive: AnyObject, Sendable {
  func update(earliestDueAtMs: Int64?)
}
