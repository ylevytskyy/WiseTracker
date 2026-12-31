import Foundation

struct OpenedStores {
  let locations: LocationStore
  let state: JourneyStateStore
}

/// Opens both stores in the library folder. If the folder can't be found or created, nothing is
/// opened and the caller refuses to start: there is no fallback folder, so locations and journey
/// state never end up somewhere unprotected or unexcluded from backup.
enum StoreBootstrap {
  static func open(directory: () throws -> URL, keys: JourneyKeys) -> OpenedStores? {
    guard let dir = try? directory(), let locations = try? LocationStore(directory: dir, keys: keys)
    else { return nil }
    return OpenedStores(locations: locations, state: JourneyStateStore(directory: dir))
  }
}
