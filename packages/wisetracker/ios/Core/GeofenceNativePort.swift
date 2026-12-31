import Foundation

public enum RegionStartResult: Sendable, Equatable { case started, failed, timedOut }

/// The Core Location side of `ClientBackedGeofencePort` (slice 10.1c design section 3). The platform client owns the
/// 5 s start timeout: it answers `timedOut` when neither `didStartMonitoringFor` nor `monitoringDidFailFor` came.
public protocol RegionMonitorClient: AnyObject, Sendable {
  func start(requestId: String, latitude: Double, longitude: Double, radius: Double) async -> RegionStartResult
  func isMonitored(_ requestId: String) async -> Bool
  /// Stops every id; ids that are not monitored are ignored.
  func stop(_ requestIds: [String]) async
}

/// `NativeGeofencePort` over a `RegionMonitorClient`. Starts run concurrently; a start that timed out counts as added
/// only when the region is in `monitoredRegions`. `stop` never fails, so every requested id is confirmed.
public final class ClientBackedGeofencePort: NativeGeofencePort, @unchecked Sendable {
  private let client: RegionMonitorClient
  private let log: GeofenceLog

  public init(client: RegionMonitorClient, log: GeofenceLog) {
    self.client = client
    self.log = log
  }

  public func add(_ list: [StoredGeofence]) async throws -> Set<Int64> {
    if list.isEmpty { return [] }
    let client = self.client
    let log = self.log
    return await withTaskGroup(of: (Int64, Bool).self) { group in
      for g in list {
        group.addTask {
          let requestId = GeofenceRequestId.of(g.id)
          let result = await client.start(
            requestId: requestId, latitude: g.definition.latitude, longitude: g.definition.longitude,
            radius: g.definition.radius)
          switch result {
          case .started: return (g.id, true)
          case .failed:
            log.line("geofence region start failed: id=\(g.id)")
            return (g.id, false)
          case .timedOut:
            let present = await client.isMonitored(requestId)
            log.line("geofence region start timed out: id=\(g.id) monitored=\(present)")
            return (g.id, present)
          }
        }
      }
      var added = Set<Int64>()
      for await (id, ok) in group where ok { added.insert(id) }
      return added
    }
  }

  public func remove(_ requestIds: [String]) async throws -> Set<String> {
    if requestIds.isEmpty { return [] }
    await client.stop(requestIds)
    return Set(requestIds)
  }
}
