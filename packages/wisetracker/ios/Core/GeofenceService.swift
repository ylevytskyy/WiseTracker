import Foundation

/// Write side of the geofence store (slice 10.1b design section 2). Methods are `async throws` like the read port.
public protocol GeofenceWriteStore: GeofenceStore {
  /// One transaction: per definition delete the same identifier, insert (new id, entry_state 0, hits 0,
  /// state_updated_at nil). All or nothing.
  func replace(_ defs: [GeofenceDefinition]) async throws
  /// One transaction; returns the rows deleted.
  func remove(_ identifiers: [String]) async throws -> Int
  func removeAll() async throws -> Int
  func get(_ identifier: String) async throws -> StoredGeofence?
  func exists(_ identifier: String) async throws -> Bool
  /// Exactly one statement: `UPDATE geofence SET entry_state = 0`.
  func resetStates() async throws
}

public enum GeofenceErrorCode: String, Sendable, Equatable {
  case invalidArgument = "INVALID_ARGUMENT"
  case notFound = "NOT_FOUND"
}

public struct GeofenceError: Error, Sendable, Equatable {
  public let code: GeofenceErrorCode
  public let message: String

  public init(_ code: GeofenceErrorCode, _ message: String) {
    self.code = code
    self.message = message
  }
}

/// What the coordinator must do after a committed write (10.1c): `changed` forces an evaluation, `removedAll`
/// clears every registration.
public enum GeofenceChange: Sendable, Equatable { case changed, removedAll }

/// Validates and stores geofences, then tells `changed` once the write committed. The callback runs on the caller's
/// task; a throwing callback is logged and never undoes the write.
public final class GeofenceService: @unchecked Sendable {
  private let store: GeofenceWriteStore
  private let log: GeofenceLog?
  private let changed: @Sendable (GeofenceChange) throws -> Void

  public init(store: GeofenceWriteStore, log: GeofenceLog? = nil, changed: @escaping @Sendable (GeofenceChange) throws -> Void) {
    self.store = store
    self.log = log
    self.changed = changed
  }

  public func add(_ input: [String: RuntimePayload]) async throws {
    switch GeofenceValidator.validate(input) {
    case .invalid(let field, let reason): throw GeofenceError(.invalidArgument, "\(field): \(reason)")
    case .valid(let def):
      try await store.replace([def])
      notify(.changed)
    }
  }

  /// Validates every entry first; the first invalid one rejects the whole batch. An empty list does nothing.
  public func addAll(_ inputs: [[String: RuntimePayload]]) async throws {
    if inputs.isEmpty { return }
    var defs: [GeofenceDefinition] = []
    for (index, input) in inputs.enumerated() {
      switch GeofenceValidator.validate(input) {
      case .invalid(let field, let reason):
        throw GeofenceError(.invalidArgument, "geofences[\(index)].\(field): \(reason)")
      case .valid(let def): defs.append(def)
      }
    }
    try await store.replace(defs)
    notify(.changed)
  }

  public func remove(_ identifier: String) async throws {
    if try await store.remove([identifier]) == 0 { throw GeofenceError(.notFound, "geofence not found") }
    notify(.changed)
  }

  /// nil removes every geofence; an empty list removes none; otherwise removes the ones that exist and throws
  /// NOT_FOUND when some were missing.
  public func removeMany(_ identifiers: [String]?) async throws {
    guard let identifiers else {
      _ = try await store.removeAll()
      notify(.removedAll)
      return
    }
    if identifiers.isEmpty { return }
    var seen = Set<String>()
    let distinct = identifiers.filter { seen.insert($0).inserted }
    let removed = try await store.remove(distinct)
    if removed > 0 { notify(.changed) }
    if removed < distinct.count {
      throw GeofenceError(.notFound, "deleted \(removed) of \(distinct.count) geofences")
    }
  }

  public func get(_ identifier: String) async throws -> StoredGeofence {
    guard let row = try await store.get(identifier) else { throw GeofenceError(.notFound, "geofence not found") }
    return row
  }

  public func list() async throws -> [StoredGeofence] { try await store.all() }

  public func exists(_ identifier: String) async throws -> Bool { try await store.exists(identifier) }

  /// Called by `stop()` in 10.1c.
  public func resetStates() async throws { try await store.resetStates() }

  private func notify(_ change: GeofenceChange) {
    do { try changed(change) } catch { log?.line("geofence change hook failed") }
  }
}

/// The object JS receives for a stored geofence.
public enum GeofencePayload {
  public static func of(_ row: StoredGeofence) -> [String: RuntimePayload] {
    let d = row.definition
    var out: [String: RuntimePayload] = [
      "identifier": .string(d.identifier), "latitude": .double(d.latitude), "longitude": .double(d.longitude),
      "radius": .double(d.radius), "notifyOnEntry": .bool(d.notifyOnEntry), "notifyOnExit": .bool(d.notifyOnExit),
      "notifyOnDwell": .bool(d.notifyOnDwell), "loiteringDelay": .int(Int(d.loiteringDelayMs)),
      "entryState": .int(row.entryState == 0 ? 0 : 1), "hits": .int(row.hits),
      "stateUpdatedAt": row.stateUpdatedAt.map { .int(Int($0)) } ?? .null,
    ]
    if let extras = d.extras { out["extras"] = .object(extras) }
    return out
  }
}
