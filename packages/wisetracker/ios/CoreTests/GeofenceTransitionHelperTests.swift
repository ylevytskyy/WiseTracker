import XCTest

@testable import WiseTrackerCore

private let t0: Int64 = 1_700_000_000_000  // 2023-11-14T22:13:20.000Z
private let fix = TFix(lat: 12.5, lon: -45.25, accuracy: 8, timeMs: t0)

private func cfg(_ incoming: [String: RuntimePayload] = [:]) -> NormalizedConfig {
  ConfigNormalizer.commit(
    current: ConfigNormalizer.defaults(platform: .ios), incoming: incoming, reset: false, platform: .ios
  ).current
}

private func ctx(_ c: NormalizedConfig? = nil, moving: Bool = true, odometer: Double = 123.5) -> GeofenceRecordContext {
  GeofenceRecordContext(config: c ?? cfg(), enabled: true, isMoving: moving, odometer: odometer)
}

final class GeofencePendingJsonTests: XCTestCase {
  func testWriteIsCompactSortedJson() {
    XCTAssertEqual(GeofencePendingJson.write(fix), #"{"accuracy":8,"lat":12.5,"lon":-45.25,"timeMs":1700000000000}"#)
  }

  func testReadGivesBackTheFixWrittenIncludingNegativeAndFractionalValues() {
    let odd = TFix(lat: -33.123456789, lon: 151.987654321, accuracy: 3.25, timeMs: 1)
    XCTAssertEqual(GeofencePendingJson.read(GeofencePendingJson.write(odd)), odd)
  }

  func testABadValueReadsAsNil() {
    XCTAssertNil(GeofencePendingJson.read(nil))
    XCTAssertNil(GeofencePendingJson.read("garbage"))
    XCTAssertNil(GeofencePendingJson.read(#"{"lat":1}"#))
    XCTAssertNil(GeofencePendingJson.read(#"{"lat":"x","lon":1,"accuracy":1,"timeMs":1}"#))
    XCTAssertNil(GeofencePendingJson.read(#"{"lat":95,"lon":1,"accuracy":1,"timeMs":1}"#))
    XCTAssertNil(GeofencePendingJson.read(#"{"lat":1,"lon":1,"accuracy":0,"timeMs":1}"#))
  }
}

final class GeofenceTransitionRowTests: XCTestCase {
  func testStateTwoWithBothPendingValuesMapsThroughUnchanged() {
    let g = transitionRow(state: 2, pendingAt: 99, pendingFix: fix, dwellDue: 7).toTGeofence()
    XCTAssertEqual(g.entryState, 2)
    XCTAssertEqual(g.pendingExitAtMs, 99)
    XCTAssertEqual(g.pendingExitFix, fix)
    XCTAssertEqual(g.dwellDueAtMs, 7)
    XCTAssertEqual(g.radius, 100)
  }

  func testStateTwoWithoutBothPendingValuesIsRepairedToOneAndLogged() {
    let log = FakeGeofenceLog()
    for row in [
      transitionRow(7, state: 2), transitionRow(7, state: 2, pendingAt: 5), transitionRow(7, state: 2, pendingFix: fix),
    ] {
      let g = row.toTGeofence(log: log)
      XCTAssertEqual(g.entryState, 1)
      XCTAssertNil(g.pendingExitAtMs)
      XCTAssertNil(g.pendingExitFix)
    }
    XCTAssertEqual(log.lines, Array(repeating: "geofence pending repaired: id=7", count: 3))
  }

  func testLoiteringDelayAndFlagsMapFromTheDefinition() {
    let g = transitionRow(notifyEntry: false, notifyExit: true, notifyDwell: true, delayMs: 4000).toTGeofence()
    XCTAssertEqual([g.notifyOnEntry, g.notifyOnExit, g.notifyOnDwell], [false, true, true])
    XCTAssertEqual(g.loiteringDelayMs, 4000)
  }
}

final class GeofenceCommitPlanTests: XCTestCase {
  private func plan(
    _ row: GeofenceTransitionRow, _ d: TDecision, records: [LocationRecordInput] = [], clear: Bool = false, f: TFix? = nil
  ) -> GeofenceTransitionCommit? {
    GeofenceCommitPlan.of(row, decision: d, nowMs: 5000, records: records, clearInitial: clear, fix: f)
  }

  func testNothingChangingAndNoEmitsGivesNoCommit() {
    XCTAssertNil(plan(transitionRow(state: 1, initial: false), TDecision(1)))
    XCTAssertNil(
      plan(transitionRow(state: 2, pendingAt: 10, pendingFix: fix, initial: false), TDecision(2)))
  }

  func testPendingSetStoresNowAndTheTriggerFixJson() throws {
    let c = try XCTUnwrap(plan(transitionRow(state: 1), TDecision(2, pending: .SET, freshFix: true), f: fix))
    XCTAssertEqual(c.entryState, 2)
    XCTAssertEqual(c.pendingExitAtMs, 5000)
    XCTAssertEqual(c.pendingExitJson, GeofencePendingJson.write(fix))
    XCTAssertEqual(c.hitsDelta, 0)
    XCTAssertNil(c.stateUpdatedAtSec)
    XCTAssertTrue(c.records.isEmpty)
  }

  func testPendingClearNullsBothColumns() throws {
    let row = transitionRow(state: 2, pendingAt: 10, pendingFix: fix)
    let c = try XCTUnwrap(plan(row, TDecision(1, reject: "r", pending: .CLEAR)))
    XCTAssertNil(c.pendingExitAtMs)
    XCTAssertNil(c.pendingExitJson)
    XCTAssertNil(c.stateUpdatedAtSec, "2 to 1 is invisible to JS")
  }

  func testPendingKeepWritesTheRowsValuesBackWhileAnotherColumnChanges() throws {
    let row = transitionRow(state: 2, pendingAt: 10, pendingFix: fix, dwellDue: 99)
    let c = try XCTUnwrap(plan(row, TDecision(2, dwell: .CANCEL)))
    XCTAssertEqual(c.pendingExitAtMs, 10)
    XCTAssertEqual(c.pendingExitJson, GeofencePendingJson.write(fix))
    XCTAssertNil(c.dwellDueAtMs)
  }

  func testPendingKeepOnARepairedRowWritesNullPendingColumns() throws {
    let row = transitionRow(state: 2, pendingAt: 10, pendingFix: nil, initial: false)  // JSON missing: repaired to state 1
    let c = try XCTUnwrap(plan(row, TDecision(1)))
    XCTAssertEqual(c.entryState, 1)
    XCTAssertNil(c.pendingExitAtMs)
    XCTAssertNil(c.pendingExitJson)
  }

  func testDwellStartStoresTheDecisionDeadlineAndKeepKeepsTheRowsOne() throws {
    let start = try XCTUnwrap(
      plan(transitionRow(state: 0), TDecision(1, emits: [Emit(.ENTER, fix)], dwell: .START, dwellDueAtMs: 777)))
    XCTAssertEqual(start.dwellDueAtMs, 777)
    XCTAssertEqual(start.hitsDelta, 1)
    XCTAssertEqual(start.stateUpdatedAtSec, 5)

    let keep = try XCTUnwrap(plan(transitionRow(state: 1, dwellDue: 55), TDecision(1, emits: [Emit(.DWELL, fix)])))
    XCTAssertEqual(keep.dwellDueAtMs, 55)
  }

  func testStateUpdatedAtMovesOnlyWhenTheJsVisibleStateChanges() throws {
    XCTAssertEqual(try XCTUnwrap(plan(transitionRow(state: 1), TDecision(0, emits: [Emit(.EXIT, fix)]))).stateUpdatedAtSec, 5)
    XCTAssertEqual(try XCTUnwrap(plan(transitionRow(state: 2, pendingAt: 1, pendingFix: fix), TDecision(0, pending: .CLEAR))).stateUpdatedAtSec, 5)
    // A missed visit: ENTER and EXIT while outside, still outside.
    let visit = try XCTUnwrap(plan(transitionRow(state: 0), TDecision(0, emits: [Emit(.ENTER, fix), Emit(.EXIT, fix)])))
    XCTAssertNil(visit.stateUpdatedAtSec)
    XCTAssertEqual(visit.hitsDelta, 2)
  }

  func testClearInitialOnlyCountsWhileTheFlagIsStillSet() throws {
    XCTAssertEqual(try XCTUnwrap(plan(transitionRow(state: 1, initial: true), TDecision(1), clear: true)).clearInitialCheck, true)
    XCTAssertNil(plan(transitionRow(state: 1, initial: false), TDecision(1), clear: true))
  }

  func testRecordsArePassedThrough() throws {
    let input = LocationRecordInput(source: .geofence, occurredAtMs: 1, insertedAtMs: 2, recordJson: "{}", payloadJson: "{}")
    let c = try XCTUnwrap(plan(transitionRow(state: 0), TDecision(1, emits: [Emit(.ENTER, fix)]), records: [input]))
    XCTAssertEqual(c.records, [input])
    XCTAssertEqual(c.id, 1)
  }
}

final class GeofenceRecordTests: XCTestCase {
  func testTheRecordMapHasTheLocationShapeWithoutMonotonicTimeAndWithTheGeofenceBlock() throws {
    let delivered = t0 + 2000
    let c = cfg(["persistence": .object(["extras": .object(["e": .int(1)])])])
    let built = GeofenceRecord.build(
      fix: fix, action: .EXIT, identifier: "home", geofenceExtras: ["k": .string("v")], deliveredAtMs: delivered,
      ctx: ctx(c, moving: true, odometer: 123.5))
    let map = built.recordMap
    XCTAssertEqual(
      Set(map.keys),
      ["uuid", "timestamp", "age", "is_moving", "odometer", "odometer_error", "sample", "mock", "coords", "extras", "geofence"])
    XCTAssertNil(map["elapsed_realtime_ms"])
    XCTAssertEqual(map["timestamp"], .string("2023-11-14T22:13:20.000Z"))
    XCTAssertEqual(map["age"], .double(2.0))
    XCTAssertEqual(map["is_moving"], .bool(true))
    XCTAssertEqual(map["odometer"], .double(123.5))
    XCTAssertEqual(map["extras"], .object(["e": .int(1)]))
    guard case .object(let coords)? = map["coords"] else { return XCTFail("coords") }
    XCTAssertEqual(coords["latitude"], .double(12.5))
    XCTAssertEqual(coords["longitude"], .double(-45.25))
    XCTAssertEqual(coords["accuracy"], .double(8))
    XCTAssertEqual(
      map["geofence"],
      .object([
        "identifier": .string("home"), "action": .string("EXIT"), "extras": .object(["k": .string("v")]),
        "timestamp": .string("2023-11-14T22:13:22.000Z"),
      ]))
  }

  func testAgeNeverGoesNegativeAndMissingExtrasLeaveTheKeyOut() throws {
    let built = GeofenceRecord.build(
      fix: fix, action: .ENTER, identifier: "h", geofenceExtras: nil, deliveredAtMs: t0 - 5000, ctx: ctx())
    XCTAssertEqual(built.recordMap["age"], .double(0))
    guard case .object(let g)? = built.recordMap["geofence"] else { return XCTFail("geofence") }
    XCTAssertNil(g["extras"])
  }

  func testThePersistedInputMatchesTheMapAndTheDeliveryTime() throws {
    let delivered = t0 + 2000
    let built = GeofenceRecord.build(
      fix: fix, action: .DWELL, identifier: "home", geofenceExtras: nil, deliveredAtMs: delivered, ctx: ctx())
    let input = try XCTUnwrap(built.input)
    XCTAssertEqual(input.source, .geofence)
    XCTAssertEqual(input.event, "geofence")
    XCTAssertEqual(input.occurredAtMs, t0)
    XCTAssertEqual(input.insertedAtMs, delivered)
    XCTAssertEqual(built.recordMap["uuid"], .string(input.uuid))
    XCTAssertNotNil(input.payloadJson)
    XCTAssertNil(input.renderError)
    let parsed = try JSONSerialization.jsonObject(with: Data(input.recordJson.utf8)) as? [String: Any]
    XCTAssertEqual(parsed?["uuid"] as? String, input.uuid)
  }

  func testNoInputWhenPersistenceExcludesGeofenceRecords() {
    for incoming in [["persistMode": RuntimePayload.string("Location")], ["persistMode": .string("None")]] {
      let built = GeofenceRecord.build(
        fix: fix, action: .ENTER, identifier: "h", geofenceExtras: nil, deliveredAtMs: t0, ctx: ctx(cfg(incoming)))
      XCTAssertNil(built.input, "\(incoming)")
    }
    let zero = cfg(["persistence": .object(["maxRecordsToPersist": .int(0)])])
    XCTAssertNil(
      GeofenceRecord.build(fix: fix, action: .ENTER, identifier: "h", geofenceExtras: nil, deliveredAtMs: t0, ctx: ctx(zero)).input)
  }

  func testTheGeofenceTemplateRendersTheIdentifierAndAction() throws {
    let c = cfg(["persistence": .object(["geofenceTemplate": .string(#"{"id":"<%= geofence.identifier %>","a":"<%= geofence.action %>"}"#)])])
    let built = GeofenceRecord.build(
      fix: fix, action: .DWELL, identifier: "home", geofenceExtras: nil, deliveredAtMs: t0, ctx: ctx(c))
    XCTAssertEqual(try XCTUnwrap(built.input).payloadJson, #"{"a":"DWELL","id":"home"}"#)
  }
}

final class GeofenceEventPayloadTests: XCTestCase {
  func testGeofenceEventCarriesIdentifierActionLocationExtrasAndDeliveryTime() {
    let map: [String: RuntimePayload] = ["uuid": .string("u")]
    let p = GeofenceEventPayload.geofence(
      identifier: "home", action: .ENTER, recordMap: map, extras: ["k": .int(1)], deliveredAtMs: t0 + 2000)
    XCTAssertEqual(
      p,
      .object([
        "identifier": .string("home"), "action": .string("ENTER"), "location": .object(map),
        "extras": .object(["k": .int(1)]), "timestamp": .string("2023-11-14T22:13:22.000Z"),
      ]))
    guard case .object(let o) = GeofenceEventPayload.geofence(
      identifier: "h", action: .EXIT, recordMap: map, extras: nil, deliveredAtMs: t0)
    else { return XCTFail("object") }
    XCTAssertNil(o["extras"])
  }

  func testRejectPayloadIsTheFilterMapPlusIdentifierAndAction() {
    let map: [String: RuntimePayload] = ["uuid": .string("u")]
    let p = GeofenceEventPayload.reject(
      recordMap: map, reason: "geofence-duplicate-enter", accuracy: 5, identifier: "home", action: "ENTER")
    XCTAssertEqual(
      p,
      .object([
        "location": .object(map), "reason": .string("geofence-duplicate-enter"), "accuracy": .double(5),
        "trackingAccuracyThreshold": .double(-1), "identifier": .string("home"), "action": .string("ENTER"),
      ]))
  }
}
