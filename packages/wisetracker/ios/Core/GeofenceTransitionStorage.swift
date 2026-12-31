import Foundation

/// A geofence row with the transition columns (slice 10.2b). `stored` is what the 10.1 readers see.
public struct GeofenceTransitionRow: Sendable, Equatable {
  public let stored: StoredGeofence
  public let pendingExitAtMs: Int64?
  public let pendingExitFix: TFix?
  public let dwellDueAtMs: Int64?
  public let initialCheckPending: Bool

  public init(
    stored: StoredGeofence, pendingExitAtMs: Int64?, pendingExitFix: TFix?, dwellDueAtMs: Int64?, initialCheckPending: Bool
  ) {
    self.stored = stored
    self.pendingExitAtMs = pendingExitAtMs
    self.pendingExitFix = pendingExitFix
    self.dwellDueAtMs = dwellDueAtMs
    self.initialCheckPending = initialCheckPending
  }

  /// Invariant guard (10.2a design section 1): state 2 needs both pending values, otherwise the row counts as INSIDE
  /// with no pending, so its EXIT can never be lost on timeout or wait forever.
  public func toTGeofence(log: GeofenceLog? = nil) -> TGeofence {
    let d = stored.definition
    var state = stored.entryState
    var at = pendingExitAtMs
    var fix = pendingExitFix
    if state == 2 && (at == nil || fix == nil) {
      log?.line("geofence pending repaired: id=\(stored.id)")
      state = 1
      at = nil
      fix = nil
    }
    return TGeofence(
      lat: d.latitude, lon: d.longitude, radius: d.radius, notifyOnEntry: d.notifyOnEntry, notifyOnExit: d.notifyOnExit,
      notifyOnDwell: d.notifyOnDwell, loiteringDelayMs: d.loiteringDelayMs, entryState: state, pendingExitAtMs: at,
      pendingExitFix: fix, dwellDueAtMs: dwellDueAtMs)
  }
}

/// Everything one transition writes in a single transaction.
public struct GeofenceTransitionCommit: Sendable, Equatable {
  public let id: Int64
  public let entryState: Int
  /// Epoch seconds; nil keeps the stored value.
  public let stateUpdatedAtSec: Int64?
  public let pendingExitAtMs: Int64?
  public let pendingExitJson: String?
  public let dwellDueAtMs: Int64?
  public let hitsDelta: Int
  public let clearInitialCheck: Bool
  public let records: [LocationRecordInput]

  public init(
    id: Int64, entryState: Int, stateUpdatedAtSec: Int64?, pendingExitAtMs: Int64?, pendingExitJson: String?,
    dwellDueAtMs: Int64?, hitsDelta: Int, clearInitialCheck: Bool, records: [LocationRecordInput]
  ) {
    self.id = id
    self.entryState = entryState
    self.stateUpdatedAtSec = stateUpdatedAtSec
    self.pendingExitAtMs = pendingExitAtMs
    self.pendingExitJson = pendingExitJson
    self.dwellDueAtMs = dwellDueAtMs
    self.hitsDelta = hitsDelta
    self.clearInitialCheck = clearInitialCheck
    self.records = records
  }
}

/// `committed == false`: the row is gone (removed or replaced since it was loaded); everything was rolled back.
public struct GeofenceCommitResult: Sendable, Equatable {
  public let committed: Bool
  public let inserted: Int

  public init(committed: Bool, inserted: Int) {
    self.committed = committed
    self.inserted = inserted
  }
}

/// Port methods are `async throws` and called one at a time by the geofence worker.
public protocol GeofenceTransitionStore: AnyObject, Sendable {
  func transitionRows(_ ids: [Int64]) async throws -> [GeofenceTransitionRow]
  /// Rows with `entry_state = 2` or a dwell deadline.
  func activeTransitionRows() async throws -> [GeofenceTransitionRow]
  func commitTransition(_ c: GeofenceTransitionCommit, config: NormalizedConfig, enabled: Bool, nowMs: Int64) async throws
    -> GeofenceCommitResult
  /// Insert plus prune (30 minutes, 500 points) in one transaction.
  func appendPath(_ fix: TFix, monotonicMs: Int64, nowMs: Int64) async throws
  /// Oldest first.
  func pathPoints() async throws -> [TFix]
}

/// One shot: the callback gets a fix or nil. `HubFreshFixPort` is the real one (with the platform fallback).
public protocol FreshFixPort: AnyObject, Sendable {
  func request(_ done: @escaping @Sendable (TFix?) -> Void) throws
}

/// Answers at once with no fix.
public final class NoFreshFix: FreshFixPort, @unchecked Sendable {
  public init() {}
  public func request(_ done: @escaping @Sendable (TFix?) -> Void) { done(nil) }
}

public protocol GeofenceTransitionEvents: AnyObject, Sendable {
  func geofence(_ payload: RuntimePayload) async
  func locationFilter(_ payload: RuntimePayload) async
}

public struct GeofenceRecordContext: Sendable, Equatable {
  public let config: NormalizedConfig
  public let enabled: Bool
  public let isMoving: Bool
  public let odometer: Double

  public init(config: NormalizedConfig, enabled: Bool, isMoving: Bool, odometer: Double) {
    self.config = config
    self.enabled = enabled
    self.isMoving = isMoving
    self.odometer = odometer
  }
}

/// A native transition. `fix` nil: the platform had no trigger location. `initial`: an initial-entry check answer.
public struct GeofenceNativeTransition: Sendable, Equatable {
  public let requestIds: [String]
  public let action: TAction
  public let fix: TFix?
  public let receivedAtMs: Int64
  public let initial: Bool

  public init(requestIds: [String], action: TAction, fix: TFix?, receivedAtMs: Int64, initial: Bool = false) {
    self.requestIds = requestIds
    self.action = action
    self.fix = fix
    self.receivedAtMs = receivedAtMs
    self.initial = initial
  }
}
