import Foundation

/// What to do with the regions Core Location holds when the process starts (slice 10.1c design section 3). Pure:
/// the host reads `monitoredRegions` off the main thread and the registry, then stops the orphans.
public enum GeofenceLaunchCleanup {
  private static let geofencePrefix = "wisetracker.geofence."
  private static let stationaryPrefix = "wisetracker.stationary."
  private static let ownPrefix = "wisetracker."

  public struct Plan: Sendable, Equatable {
    /// Geofence regions that have a registry row.
    public let owned: Int
    public let stationary: Int
    /// Regions another part of the app owns; they take slots from the 20.
    public let foreign: Int
    /// Geofence regions with no registry row, in region order: stop them.
    public let orphans: [String]

    public init(owned: Int, stationary: Int, foreign: Int, orphans: [String]) {
      self.owned = owned
      self.stationary = stationary
      self.foreign = foreign
      self.orphans = orphans
    }
  }

  public static func plan(regionIdentifiers: [String], registeredRequestIds: Set<String>) -> Plan {
    var owned = 0
    var stationary = 0
    var foreign = 0
    var orphans: [String] = []
    for id in regionIdentifiers {
      if id.hasPrefix(geofencePrefix) {
        if registeredRequestIds.contains(id) { owned += 1 } else { orphans.append(id) }
      } else if id.hasPrefix(stationaryPrefix) {
        stationary += 1
      } else if !id.hasPrefix(ownPrefix) {
        foreign += 1
      }
    }
    return Plan(owned: owned, stationary: stationary, foreign: foreign, orphans: orphans)
  }
}
