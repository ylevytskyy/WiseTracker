import Foundation

public struct ReconcileResult: Sendable, Equatable {
  public let failed: Bool
  /// Newly registered by this call, in desired order (the `geofenceschange` `on` list).
  public let onIds: [Int64]
  /// Every id this call successfully added to the OS: fresh, retried ADDING and re-added under a new epoch. A superset
  /// of `onIds`; the transition service checks the initial state of these.
  public let addedIds: [Int64]
  /// Ids whose removal this call attempted (confirmed or not).
  public let removedIds: [Int64]
}

/// Brings the OS registrations to the desired set (slice 10.1a design section 7). Call one operation at a time
/// (the coordinator's worker does). A throwing native add leaves its rows ADDING (unknown outcome); a throwing
/// native remove leaves its rows REMOVING; a throwing registry propagates.
public final class GeofenceReconciler: @unchecked Sendable {
  private let registry: GeofenceRegistry
  private let native: NativeGeofencePort
  private let events: GeofenceEvents
  private let log: GeofenceLog

  public init(registry: GeofenceRegistry, native: NativeGeofencePort, events: GeofenceEvents, log: GeofenceLog) {
    self.registry = registry
    self.native = native
    self.events = events
    self.log = log
  }

  private func registered(_ rows: [MonitoredGeofence]) -> Set<Int64> {
    Set(rows.filter { $0.state != .adding }.map { $0.geofenceId })
  }

  /// Returns true when an add or a removal failed.
  @discardableResult
  public func reconcile(desired: [StoredGeofence], epoch: String, capacity: Int, emitEvents: Bool) async throws -> Bool {
    try await reconcileResult(desired: desired, epoch: epoch, capacity: capacity, emitEvents: emitEvents).failed
  }

  /// Like `reconcile`, and names the ids this call registered (`onIds`, the `geofenceschange` `on` list), added
  /// (`addedIds`, also rows re-added under a new epoch) and tried to remove (`removedIds`).
  public func reconcileResult(desired: [StoredGeofence], epoch: String, capacity: Int, emitEvents: Bool) async throws
    -> ReconcileResult
  {
    var failed = false
    var addedSet = Set<Int64>()
    let before = try await registry.load()
    let beforeReg = registered(before)
    let desiredIds = Set(desired.map { $0.id })

    let remove = before.filter { !desiredIds.contains($0.geofenceId) || $0.epoch != epoch || $0.state == .removing }
    if !remove.isEmpty, !(try await removeRows(remove)) { failed = true }

    let remaining = try await registry.load()
    let free = max(0, capacity - remaining.count)
    var existing: [Int64: MonitoredGeofence] = [:]
    for row in remaining { existing[row.geofenceId] = row }
    let retry = desired.filter { existing[$0.id]?.state == .adding }
    let fresh = Array(desired.filter { existing[$0.id] == nil }.prefix(free))
    if !fresh.isEmpty {
      try await registry.saveAdding(
        fresh.map {
          MonitoredGeofence(geofenceId: $0.id, requestId: GeofenceRequestId.of($0.id), identifier: $0.definition.identifier, epoch: epoch, state: .adding)
        })
    }
    let toAdd = retry + fresh
    if !toAdd.isEmpty {
      let added: Set<Int64>?
      do { added = try await native.add(toAdd) } catch { added = nil }
      if let added {
        let ok = toAdd.map { $0.id }.filter { added.contains($0) }
        let bad = toAdd.map { $0.id }.filter { !added.contains($0) }
        if !ok.isEmpty {
          try await registry.markActive(ok)
          addedSet.formUnion(ok)
        }
        if !bad.isEmpty {
          try await registry.delete(bad)
          failed = true
          log.line("geofence add failed: ids=\(bad)")
        }
      } else {
        // Unknown outcome (timeout, cancellation): the rows stay ADDING, hold their slots and are retried first next time.
        failed = true
        log.line("geofence add outcome unknown: ids=\(toAdd.map { $0.id })")
      }
    }

    let afterRows = try await registry.load()
    let afterReg = registered(afterRows)
    let on = desired.filter { afterReg.contains($0.id) && !beforeReg.contains($0.id) }
    let off = before.filter { beforeReg.contains($0.geofenceId) && !afterReg.contains($0.geofenceId) }.map { $0.identifier }
    log.line("geofence reconcile: desired=\(desired.count) registered=\(afterReg.count) on=\(on.count) off=\(off.count) failed=\(failed)")
    if emitEvents && (!on.isEmpty || !off.isEmpty) { await events.geofencesChange(on: on, off: off) }
    return ReconcileResult(
      failed: failed, onIds: on.map { $0.id }, addedIds: desired.map { $0.id }.filter { addedSet.contains($0) },
      removedIds: remove.map { $0.geofenceId })
  }

  /// Removes every registration. With `emitEmpty` exactly one empty change event follows, whatever failed.
  /// Returns true when a removal failed.
  @discardableResult
  public func clearAll(emitEmpty: Bool) async throws -> Bool {
    let rows = try await registry.load()
    let ok = rows.isEmpty ? true : try await removeRows(rows)
    log.line("geofence clearAll: rows=\(rows.count) failed=\(!ok)")
    if emitEmpty { await events.geofencesChange(on: [], off: []) }
    return !ok
  }

  /// Returns true when every removal was confirmed.
  private func removeRows(_ rows: [MonitoredGeofence]) async throws -> Bool {
    try await registry.markRemoving(rows.map { $0.geofenceId })
    let confirmed: Set<String>
    do { confirmed = try await native.remove(rows.map { $0.requestId }) } catch { confirmed = [] }
    let done = rows.filter { confirmed.contains($0.requestId) }
    if !done.isEmpty { try await registry.delete(done.map { $0.geofenceId }) }
    if done.count < rows.count {
      log.line("geofence removal unconfirmed: ids=\(rows.filter { !confirmed.contains($0.requestId) }.map { $0.geofenceId })")
    }
    return done.count == rows.count
  }
}
