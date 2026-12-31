import Foundation

/// Saves accepted fixes into the encrypted store. Never logs a fix.
public final class LocationFixSaver: FixSaver {
  private let store: LocationStore

  public init(store: LocationStore) { self.store = store }

  public func save(_ fix: RawFix, owner: String, journeyId: String, savedAtMs: Int64) throws {
    let details = LocationDetails(
      latitude: fix.lat, longitude: fix.lon, accuracyM: fix.accuracyM,
      recordedAtMs: fix.recordedProtectedMs, wallTimeMs: fix.recordedWallMs)
    _ = try store.save(owner: owner, journeyId: journeyId, details: details, savedAtMs: savedAtMs)
  }

  public func count(owner: String, journeyId: String) -> Int {
    return store.count(owner: owner, journeyId: journeyId)
  }
}
