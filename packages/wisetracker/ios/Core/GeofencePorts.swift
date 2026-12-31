import Foundation

public enum MonitoredState: Sendable, Equatable { case adding, active, removing }

public struct MonitoredGeofence: Sendable, Equatable {
  public let geofenceId: Int64
  public let requestId: String
  public let identifier: String
  public let epoch: String
  public var state: MonitoredState

  public init(geofenceId: Int64, requestId: String, identifier: String, epoch: String, state: MonitoredState) {
    self.geofenceId = geofenceId
    self.requestId = requestId
    self.identifier = identifier
    self.epoch = epoch
    self.state = state
  }
}

/// Port methods are `async throws` and called one at a time by the geofence worker. A throw means nothing succeeded.
public protocol GeofenceStore: AnyObject, Sendable {
  func count() async throws -> Int
  func all() async throws -> [StoredGeofence]
  /// 0 when empty.
  func maxRadius() async throws -> Double
  /// Rows inside any box, plus every row with entry_state != 0.
  func candidates(_ boxes: [LatLonRange]) async throws -> [StoredGeofence]
}

public protocol GeofenceRegistry: AnyObject, Sendable {
  func load() async throws -> [MonitoredGeofence]
  func saveAdding(_ rows: [MonitoredGeofence]) async throws
  func markRemoving(_ geofenceIds: [Int64]) async throws
  func markActive(_ geofenceIds: [Int64]) async throws
  func delete(_ geofenceIds: [Int64]) async throws
}

public protocol NativeGeofencePort: AnyObject, Sendable {
  /// Returns the ids that were added.
  func add(_ list: [StoredGeofence]) async throws -> Set<Int64>
  /// Returns the request ids confirmed removed.
  func remove(_ requestIds: [String]) async throws -> Set<String>
}

public protocol GeofenceEvents: AnyObject, Sendable {
  func geofencesChange(on: [StoredGeofence], off: [String]) async
}

/// Lines carry ids, request ids and counts only.
public protocol GeofenceLog: AnyObject, Sendable {
  func line(_ text: String)
}

public enum GeofenceTrackingMode: Sendable, Equatable { case location, geofences }

public protocol GeofenceStateProvider: AnyObject, Sendable {
  var enabled: Bool { get async }
  var trackingMode: GeofenceTrackingMode { get async }
  var proximityRadius: Double { get async }
  func capacity() async -> Int
  func epoch() async -> String
  func maxRegisterableRadius() async -> Double?
}
