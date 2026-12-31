import XCTest

@testable import WiseTrackerCore

/// In-memory write store. `events` records the order of writes and callbacks.
final class FakeWriteStore: GeofenceWriteStore, @unchecked Sendable {
  private let lock = NSLock()
  private var rows: [StoredGeofence] = []
  private var nextId: Int64 = 1
  private var _events: [String] = []
  private var _failNext = false

  var events: [String] { lock.withLock { _events } }
  var identifiers: [String] { lock.withLock { rows.map { $0.definition.identifier } } }
  func record(_ e: String) { lock.withLock { _events.append(e) } }
  func failNextWrite() { lock.withLock { _failNext = true } }
  func seed(_ identifier: String, entryState: Int = 0) {
    lock.withLock {
      rows.append(StoredGeofence(id: nextId, definition: def(identifier), entryState: entryState, hits: 0, stateUpdatedAt: nil))
      nextId += 1
    }
  }
  func idOf(_ identifier: String) -> Int64? { lock.withLock { rows.first { $0.definition.identifier == identifier }?.id } }

  private func checkFail() throws {
    if _failNext {
      _failNext = false
      throw FakeBoom()
    }
  }

  func count() async throws -> Int { lock.withLock { rows.count } }
  func all() async throws -> [StoredGeofence] { lock.withLock { rows.sorted { $0.id < $1.id } } }
  func maxRadius() async throws -> Double { lock.withLock { rows.map { $0.definition.radius }.max() ?? 0 } }
  func candidates(_ boxes: [LatLonRange]) async throws -> [StoredGeofence] { lock.withLock { rows } }

  func replace(_ defs: [GeofenceDefinition]) async throws {
    try lock.withLock {
      try checkFail()
      _events.append("replace:\(defs.map { $0.identifier })")
      for d in defs {
        rows.removeAll { $0.definition.identifier == d.identifier }
        rows.append(StoredGeofence(id: nextId, definition: d, entryState: 0, hits: 0, stateUpdatedAt: nil))
        nextId += 1
      }
    }
  }

  func remove(_ identifiers: [String]) async throws -> Int {
    try lock.withLock {
      try checkFail()
      _events.append("remove:\(identifiers)")
      let before = rows.count
      rows.removeAll { identifiers.contains($0.definition.identifier) }
      return before - rows.count
    }
  }

  func removeAll() async throws -> Int {
    try lock.withLock {
      try checkFail()
      _events.append("removeAll")
      let n = rows.count
      rows = []
      return n
    }
  }

  func get(_ identifier: String) async throws -> StoredGeofence? {
    lock.withLock { rows.first { $0.definition.identifier == identifier } }
  }

  func exists(_ identifier: String) async throws -> Bool { lock.withLock { rows.contains { $0.definition.identifier == identifier } } }

  func resetStates() async throws {
    lock.withLock {
      _events.append("resetStates")
      rows = rows.map { StoredGeofence(id: $0.id, definition: $0.definition, entryState: 0, hits: $0.hits, stateUpdatedAt: $0.stateUpdatedAt) }
    }
  }
}

private func def(_ identifier: String) -> GeofenceDefinition {
  GeofenceDefinition(
    identifier: identifier, latitude: 10, longitude: 20, radius: 100, notifyOnEntry: true, notifyOnExit: false,
    notifyOnDwell: false, loiteringDelayMs: 0, extras: nil)
}

private func input(_ identifier: String, lat: Double = 10) -> [String: RuntimePayload] {
  ["identifier": .string(identifier), "latitude": .double(lat), "longitude": .double(20), "radius": .double(100)]
}

private final class Lines: GeofenceLog, @unchecked Sendable {
  private let lock = NSLock()
  private var _lines: [String] = []
  var lines: [String] { lock.withLock { _lines } }
  func line(_ text: String) { lock.withLock { _lines.append(text) } }
}

final class GeofenceServiceTests: XCTestCase {
  private var store: FakeWriteStore!
  private var lines: Lines!
  private var service: GeofenceService!
  private var hook: (@Sendable (GeofenceChange) throws -> Void)!

  override func setUp() {
    let store = FakeWriteStore()
    let lines = Lines()
    self.store = store
    self.lines = lines
    hook = { change in store.record("changed:\(change)") }
    service = GeofenceService(store: store, log: lines, changed: { [unowned self] c in try self.hook(c) })
  }

  private func expectError(_ code: GeofenceErrorCode, _ message: String, _ body: () async throws -> Void, file: StaticString = #filePath, line: UInt = #line) async {
    do {
      try await body()
      XCTFail("expected GeofenceError", file: file, line: line)
    } catch let e as GeofenceError {
      XCTAssertEqual(e.code, code, file: file, line: line)
      XCTAssertEqual(e.message, message, file: file, line: line)
    } catch {
      XCTFail("wrong error \(error)", file: file, line: line)
    }
  }

  // MARK: add

  func testAddStoresTheGeofenceThenReportsChangedOnce() async throws {
    try await service.add(input("a"))
    XCTAssertEqual(store.events, ["replace:[\"a\"]", "changed:changed"])
  }

  func testAddOfAnInvalidInputThrowsInvalidArgumentWithFieldAndReasonAndStoresNothing() async {
    await expectError(.invalidArgument, "latitude: must be a number from -90 to 90") {
      try await service.add(input("a", lat: 91))
    }
    XCTAssertEqual(store.events, [])
  }

  func testAddOfAnExistingIdentifierReplacesItWithANewId() async throws {
    try await service.add(input("a"))
    let first = store.idOf("a")
    try await service.add(input("a"))
    XCTAssertNotEqual(store.idOf("a"), first)
    XCTAssertEqual(store.identifiers, ["a"])
  }

  func testAddAllWritesTheWholeBatchInOneReplaceAndReportsChangedOnce() async throws {
    try await service.addAll([input("a"), input("b")])
    XCTAssertEqual(store.events, ["replace:[\"a\", \"b\"]", "changed:changed"])
  }

  func testAddAllRejectsTheWholeBatchNamingTheIndexOfTheFirstInvalidEntry() async {
    var bad = input("c")
    bad["radius"] = .double(0)
    var worse = input("d")
    worse["longitude"] = .double(500)
    await expectError(.invalidArgument, "geofences[1].radius: must be a number above 0") {
      try await service.addAll([input("a"), bad, worse])
    }
    XCTAssertEqual(store.events, [])
    XCTAssertEqual(store.identifiers, [])
  }

  func testAddAllOfAnEmptyListDoesNotWriteOrNotify() async throws {
    try await service.addAll([])
    XCTAssertEqual(store.events, [])
  }

  // MARK: remove

  func testRemoveOfAnUnknownIdentifierThrowsNotFoundWithoutNotifying() async {
    await expectError(.notFound, "geofence not found") { try await service.remove("zzz") }
    XCTAssertFalse(store.events.contains { $0.hasPrefix("changed") })
  }

  func testRemoveOfAnExistingIdentifierDeletesItAndReportsChanged() async throws {
    store.seed("a")
    try await service.remove("a")
    XCTAssertEqual(store.identifiers, [])
    XCTAssertEqual(store.events, ["remove:[\"a\"]", "changed:changed"])
  }

  func testRemoveManyWithNilRemovesEverythingAndReportsRemovedAll() async throws {
    store.seed("a")
    store.seed("b")
    try await service.removeMany(nil)
    XCTAssertEqual(store.identifiers, [])
    XCTAssertEqual(store.events, ["removeAll", "changed:removedAll"])
  }

  func testRemoveManyWithNilReportsRemovedAllEvenWhenNothingWasStored() async throws {
    try await service.removeMany(nil)
    XCTAssertEqual(store.events, ["removeAll", "changed:removedAll"])
  }

  func testRemoveManyWithAnEmptyListDoesNothingAndDoesNotNotify() async throws {
    store.seed("a")
    try await service.removeMany([])
    XCTAssertEqual(store.identifiers, ["a"])
    XCTAssertEqual(store.events, [])
  }

  func testRemoveManyOfExistingIdentifiersDeletesThemAndReportsChanged() async throws {
    store.seed("a")
    store.seed("b")
    store.seed("c")
    try await service.removeMany(["a", "b"])
    XCTAssertEqual(store.identifiers, ["c"])
    XCTAssertEqual(store.events, ["remove:[\"a\", \"b\"]", "changed:changed"])
  }

  func testRemoveManyWithMissingOnesDeletesTheExistingThenThrowsNotFoundWithCounts() async {
    store.seed("a")
    await expectError(.notFound, "deleted 1 of 3 geofences") { try await service.removeMany(["a", "x", "y"]) }
    XCTAssertEqual(store.identifiers, [])
    XCTAssertEqual(store.events, ["remove:[\"a\", \"x\", \"y\"]", "changed:changed"])
  }

  func testRemoveManyWithOnlyMissingOnesThrowsWithoutNotifying() async {
    await expectError(.notFound, "deleted 0 of 2 geofences") { try await service.removeMany(["x", "y"]) }
    XCTAssertFalse(store.events.contains { $0.hasPrefix("changed") })
  }

  func testRemoveManyDedupesIdentifiersKeepingTheFirstOrder() async throws {
    store.seed("a")
    store.seed("b")
    try await service.removeMany(["b", "a", "b", "a"])
    XCTAssertEqual(store.events, ["remove:[\"b\", \"a\"]", "changed:changed"])
  }

  func testRemoveManyCountsDistinctIdentifiersInTheNotFoundMessage() async {
    store.seed("a")
    await expectError(.notFound, "deleted 1 of 2 geofences") { try await service.removeMany(["a", "a", "x"]) }
  }

  // MARK: reads

  func testGetOfAnUnknownIdentifierThrowsNotFound() async {
    await expectError(.notFound, "geofence not found") { _ = try await service.get("nope") }
  }

  func testGetReturnsTheStoredRowAndExistsReportsIt() async throws {
    store.seed("a")
    let row = try await service.get("a")
    XCTAssertEqual(row.definition.identifier, "a")
    let present = try await service.exists("a")
    let absent = try await service.exists("b")
    XCTAssertTrue(present)
    XCTAssertFalse(absent)
  }

  func testListReturnsRowsInIdOrder() async throws {
    store.seed("b")
    store.seed("a")
    let ids = try await service.list().map { $0.definition.identifier }
    XCTAssertEqual(ids, ["b", "a"])
  }

  func testResetStatesDelegatesToTheStoreAndDoesNotNotify() async throws {
    store.seed("a", entryState: 1)
    try await service.resetStates()
    XCTAssertEqual(store.events, ["resetStates"])
    let state = try await service.list().first?.entryState
    XCTAssertEqual(state, 0)
  }

  // MARK: callback rules

  func testAFailingWriteDoesNotNotify() async throws {
    store.failNextWrite()
    do {
      try await service.add(input("a"))
      XCTFail("expected a throw")
    } catch is FakeBoom {}
    XCTAssertEqual(store.events, [])
  }

  func testAThrowingCallbackKeepsTheWriteAndIsLogged() async throws {
    hook = { _ in throw FakeBoom() }
    try await service.add(input("a"))
    XCTAssertEqual(store.identifiers, ["a"])
    XCTAssertEqual(lines.lines, ["geofence change hook failed"])
  }

  // MARK: payload

  func testPayloadReportsPendingExitAsInsideAndOmitsAbsentExtras() {
    let row = StoredGeofence(
      id: 7,
      definition: GeofenceDefinition(
        identifier: "home", latitude: 1.5, longitude: -2.5, radius: 50, notifyOnEntry: true, notifyOnExit: false,
        notifyOnDwell: true, loiteringDelayMs: 30_000, extras: nil),
      entryState: 2, hits: 3, stateUpdatedAt: 1_700_000_000)
    let payload = GeofencePayload.of(row)
    XCTAssertEqual(
      payload,
      [
        "identifier": .string("home"), "latitude": .double(1.5), "longitude": .double(-2.5), "radius": .double(50),
        "notifyOnEntry": .bool(true), "notifyOnExit": .bool(false), "notifyOnDwell": .bool(true),
        "loiteringDelay": .int(30_000), "entryState": .int(1), "hits": .int(3), "stateUpdatedAt": .int(1_700_000_000),
      ])
    XCTAssertNil(payload["extras"])
  }

  func testPayloadIncludesExtrasAndNullStateUpdatedAt() {
    let extras: [String: RuntimePayload] = ["n": .int(1), "flag": .bool(true)]
    let row = StoredGeofence(
      id: 1,
      definition: GeofenceDefinition(
        identifier: "x", latitude: 0, longitude: 0, radius: 1, notifyOnEntry: false, notifyOnExit: false,
        notifyOnDwell: false, loiteringDelayMs: 0, extras: extras),
      entryState: 0, hits: 0, stateUpdatedAt: nil)
    let payload = GeofencePayload.of(row)
    XCTAssertEqual(payload["extras"], .object(extras))
    XCTAssertEqual(payload["entryState"], .int(0))
    XCTAssertEqual(payload["stateUpdatedAt"], RuntimePayload.null)
  }
}
