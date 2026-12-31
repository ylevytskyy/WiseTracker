import Foundation

@testable import WiseTrackerCore

func sg(_ id: Int64, state: Int = 0, lat: Double = 0, lon: Double = 0, radius: Double = 100, identifier: String? = nil) -> StoredGeofence {
  StoredGeofence(
    id: id,
    definition: GeofenceDefinition(
      identifier: identifier ?? "g\(id)", latitude: lat, longitude: lon, radius: radius, notifyOnEntry: true, notifyOnExit: true,
      notifyOnDwell: false, loiteringDelayMs: 0, extras: nil),
    entryState: state, hits: 0, stateUpdatedAt: nil)
}

struct FakeBoom: Error {}

final class FakeGeofenceRegistry: GeofenceRegistry, @unchecked Sendable {
  private let lock = NSLock()
  private var order: [Int64] = []
  private var map: [Int64: MonitoredGeofence] = [:]
  private var _calls: [String] = []

  var rowList: [MonitoredGeofence] { lock.withLock { order.compactMap { map[$0] } } }
  var ids: [Int64] { rowList.map { $0.geofenceId } }
  var calls: [String] { lock.withLock { _calls } }
  func clearCalls() { lock.withLock { _calls = [] } }
  func state(_ id: Int64) -> MonitoredState? { lock.withLock { map[id]?.state } }

  func load() async throws -> [MonitoredGeofence] { rowList }

  func saveAdding(_ rows: [MonitoredGeofence]) async throws {
    lock.withLock {
      _calls.append("saveAdding:\(rows.map { $0.geofenceId })")
      for r in rows {
        if map[r.geofenceId] == nil { order.append(r.geofenceId) }
        map[r.geofenceId] = MonitoredGeofence(geofenceId: r.geofenceId, requestId: r.requestId, identifier: r.identifier, epoch: r.epoch, state: .adding)
      }
    }
  }

  func markRemoving(_ geofenceIds: [Int64]) async throws {
    lock.withLock {
      _calls.append("markRemoving:\(geofenceIds)")
      for id in geofenceIds { map[id]?.state = .removing }
    }
  }

  func markActive(_ geofenceIds: [Int64]) async throws {
    lock.withLock {
      _calls.append("markActive:\(geofenceIds)")
      for id in geofenceIds { map[id]?.state = .active }
    }
  }

  func delete(_ geofenceIds: [Int64]) async throws {
    lock.withLock {
      _calls.append("delete:\(geofenceIds)")
      for id in geofenceIds { map[id] = nil }
      order.removeAll { geofenceIds.contains($0) }
    }
  }

  func seed(_ id: Int64, _ state: MonitoredState, epoch: String = "e1", identifier: String? = nil) {
    lock.withLock {
      if map[id] == nil { order.append(id) }
      map[id] = MonitoredGeofence(
        geofenceId: id, requestId: GeofenceRequestId.of(id), identifier: identifier ?? "g\(id)", epoch: epoch, state: state)
    }
  }
}

final class FakeNativeGeofences: NativeGeofencePort, @unchecked Sendable {
  private let lock = NSLock()
  private var _addCalls: [[Int64]] = []
  private var _removeCalls: [[String]] = []
  private var _failAdd: Set<Int64> = []
  private var _failRemove: Set<Int64> = []
  private var _throwOnAdd = false
  private var _throwOnRemove = false
  private var _beforeAdd: (@Sendable () async -> Void)?

  var addCalls: [[Int64]] { lock.withLock { _addCalls } }
  var removeCalls: [[String]] { lock.withLock { _removeCalls } }
  func clearCalls() { lock.withLock { _addCalls = []; _removeCalls = [] } }
  var failAdd: Set<Int64> { get { lock.withLock { _failAdd } } set { lock.withLock { _failAdd = newValue } } }
  var failRemove: Set<Int64> { get { lock.withLock { _failRemove } } set { lock.withLock { _failRemove = newValue } } }
  var throwOnAdd: Bool { get { lock.withLock { _throwOnAdd } } set { lock.withLock { _throwOnAdd = newValue } } }
  var throwOnRemove: Bool { get { lock.withLock { _throwOnRemove } } set { lock.withLock { _throwOnRemove = newValue } } }
  var beforeAdd: (@Sendable () async -> Void)? { get { lock.withLock { _beforeAdd } } set { lock.withLock { _beforeAdd = newValue } } }

  func add(_ list: [StoredGeofence]) async throws -> Set<Int64> {
    lock.withLock { _addCalls.append(list.map { $0.id }) }
    if let hook = beforeAdd { await hook() }
    if throwOnAdd { throw FakeBoom() }
    let fail = failAdd
    return Set(list.map { $0.id }.filter { !fail.contains($0) })
  }

  func remove(_ requestIds: [String]) async throws -> Set<String> {
    lock.withLock { _removeCalls.append(requestIds) }
    if throwOnRemove { throw FakeBoom() }
    let fail = failRemove
    return Set(requestIds.filter { r in GeofenceRequestId.parse(r).map { !fail.contains($0) } ?? true })
  }
}

final class FakeGeofenceEvents: GeofenceEvents, @unchecked Sendable {
  struct Event: Equatable {
    let on: [Int64]
    let off: [String]
  }
  private let lock = NSLock()
  private var _events: [Event] = []
  var events: [Event] { lock.withLock { _events } }
  func clear() { lock.withLock { _events = [] } }

  func geofencesChange(on: [StoredGeofence], off: [String]) async {
    lock.withLock { _events.append(Event(on: on.map { $0.id }, off: off)) }
  }
}

final class FakeGeofenceLog: GeofenceLog, @unchecked Sendable {
  private let lock = NSLock()
  private var _lines: [String] = []
  var lines: [String] { lock.withLock { _lines } }
  func clear() { lock.withLock { _lines = [] } }
  func line(_ text: String) { lock.withLock { _lines.append(text) } }
}


// MARK: slice 10.2b transition fakes

final class Cell<T>: @unchecked Sendable {
  private let lock = NSLock()
  private var v: T
  init(_ v: T) { self.v = v }
  var value: T { get { lock.withLock { v } } set { lock.withLock { v = newValue } } }
  func mutate(_ f: (inout T) -> Void) { lock.withLock { f(&v) } }
}

func transitionRow(
  _ id: Int64 = 1, identifier: String = "home", state: Int = 0, notifyEntry: Bool = true, notifyExit: Bool = true,
  notifyDwell: Bool = false, delayMs: Int64 = 0, extras: [String: RuntimePayload]? = nil, hits: Int = 0,
  pendingAt: Int64? = nil, pendingFix: TFix? = nil, dwellDue: Int64? = nil, initial: Bool = true
) -> GeofenceTransitionRow {
  GeofenceTransitionRow(
    stored: StoredGeofence(
      id: id,
      definition: GeofenceDefinition(
        identifier: identifier, latitude: 0, longitude: 0, radius: 100, notifyOnEntry: notifyEntry, notifyOnExit: notifyExit,
        notifyOnDwell: notifyDwell, loiteringDelayMs: delayMs, extras: extras),
      entryState: state, hits: hits, stateUpdatedAt: nil),
    pendingExitAtMs: pendingAt, pendingExitFix: pendingFix, dwellDueAtMs: dwellDue, initialCheckPending: initial)
}

final class FakeTransitionStore: GeofenceTransitionStore, @unchecked Sendable {
  struct Appended: Equatable {
    let fix: TFix
    let monotonicMs: Int64
  }
  private let lock = NSLock()
  private var _rows: [Int64: GeofenceTransitionRow] = [:]
  private var _path: [TFix] = []
  private var _commits: [GeofenceTransitionCommit] = []
  private var _inserted: [LocationRecordInput] = []
  private var _appended: [Appended] = []
  private var _failCommit = false
  private var _rowGone = false
  let trace: Cell<[String]>

  init(trace: Cell<[String]> = Cell([])) { self.trace = trace }

  var rows: [Int64: GeofenceTransitionRow] { lock.withLock { _rows } }
  var path: [TFix] { get { lock.withLock { _path } } set { lock.withLock { _path = newValue } } }
  var commits: [GeofenceTransitionCommit] { lock.withLock { _commits } }
  var inserted: [LocationRecordInput] { lock.withLock { _inserted } }
  var appended: [Appended] { lock.withLock { _appended } }
  var failCommit: Bool { get { lock.withLock { _failCommit } } set { lock.withLock { _failCommit = newValue } } }
  var rowGone: Bool { get { lock.withLock { _rowGone } } set { lock.withLock { _rowGone = newValue } } }
  func put(_ row: GeofenceTransitionRow) { lock.withLock { _rows[row.stored.id] = row } }
  func drop(_ id: Int64) { lock.withLock { _rows[id] = nil } }

  func transitionRows(_ ids: [Int64]) async throws -> [GeofenceTransitionRow] {
    trace.mutate { $0.append("transitionRows") }
    return lock.withLock { ids.compactMap { _rows[$0] } }
  }

  func activeTransitionRows() async throws -> [GeofenceTransitionRow] {
    trace.mutate { $0.append("activeTransitionRows") }
    return lock.withLock {
      _rows.values.filter { $0.stored.entryState == 2 || $0.dwellDueAtMs != nil }.sorted { $0.stored.id < $1.stored.id }
    }
  }

  func commitTransition(_ c: GeofenceTransitionCommit, config: NormalizedConfig, enabled: Bool, nowMs: Int64) async throws
    -> GeofenceCommitResult
  {
    trace.mutate { $0.append("commitTransition") }
    return try lock.withLock {
      if _failCommit { throw FakeBoom() }
      guard !_rowGone, let old = _rows[c.id] else { return GeofenceCommitResult(committed: false, inserted: 0) }
      _commits.append(c)
      _inserted += c.records
      _rows[c.id] = GeofenceTransitionRow(
        stored: StoredGeofence(
          id: c.id, definition: old.stored.definition, entryState: c.entryState, hits: old.stored.hits + c.hitsDelta,
          stateUpdatedAt: c.stateUpdatedAtSec ?? old.stored.stateUpdatedAt),
        pendingExitAtMs: c.pendingExitAtMs, pendingExitFix: GeofencePendingJson.read(c.pendingExitJson),
        dwellDueAtMs: c.dwellDueAtMs, initialCheckPending: c.clearInitialCheck ? false : old.initialCheckPending)
      return GeofenceCommitResult(committed: true, inserted: c.records.count)
    }
  }

  func appendPath(_ fix: TFix, monotonicMs: Int64, nowMs: Int64) async throws {
    trace.mutate { $0.append("appendPath") }
    lock.withLock { _appended.append(Appended(fix: fix, monotonicMs: monotonicMs)) }
  }

  func pathPoints() async throws -> [TFix] {
    trace.mutate { $0.append("pathPoints") }
    return lock.withLock { _path }
  }
}

final class FakeTransitionEvents: GeofenceTransitionEvents, @unchecked Sendable {
  private let lock = NSLock()
  private var _geofence: [[String: RuntimePayload]] = []
  private var _filter: [[String: RuntimePayload]] = []
  private var _order: [String] = []
  var geofence: [[String: RuntimePayload]] { lock.withLock { _geofence } }
  var filter: [[String: RuntimePayload]] { lock.withLock { _filter } }
  var order: [String] { lock.withLock { _order } }

  func geofence(_ payload: RuntimePayload) async {
    guard case .object(let m) = payload else { return }
    lock.withLock {
      _geofence.append(m)
      _order.append("geofence")
    }
  }

  func locationFilter(_ payload: RuntimePayload) async {
    guard case .object(let m) = payload else { return }
    lock.withLock {
      _filter.append(m)
      _order.append("locationfilter")
    }
  }
}

final class FakeFreshFix: FreshFixPort, @unchecked Sendable {
  private let lock = NSLock()
  private var callbacks: [@Sendable (TFix?) -> Void] = []
  private var _count = 0
  private var _throwOnRequest = false
  var requestCount: Int { lock.withLock { _count } }
  /// While true, `request` throws before it counts or keeps the callback.
  var throwOnRequest: Bool { get { lock.withLock { _throwOnRequest } } set { lock.withLock { _throwOnRequest = newValue } } }
  func request(_ done: @escaping @Sendable (TFix?) -> Void) throws {
    if throwOnRequest { throw FakeBoom() }
    lock.withLock {
      _count += 1
      callbacks.append(done)
    }
  }
  /// Answers the oldest request.
  func complete(_ fix: TFix?) {
    let cb = lock.withLock { callbacks.isEmpty ? nil : callbacks.removeFirst() }
    cb?(fix)
  }
}
