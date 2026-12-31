import XCTest

@testable import WiseTrackerCore

@MainActor
final class PayloadRuntimeTests: XCTestCase {
  private func fix() -> LocationFix {
    LocationFix(
      uuid: "fix-1", latitude: 50.0, longitude: 30.0, accuracy: 5.0, timestampMs: 10_000,
      elapsedRealtimeMs: 9_500)
  }

  private func makeRuntime(
    persistence: [String: RuntimePayload], diag: DiagSink? = nil
  ) async throws -> (TrackingRuntimeCore, FakeLocationStore) {
    let hub = LocationHub(provider: FakeLocationProvider())
    let store = FakeLocationStore()
    let runtime = TrackingRuntimeCore(
      platform: .ios, locationHub: hub, locationStore: store, clock: FakeClock(nowMs: 10_000), diag: diag)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1", config: ["persistence": .object(persistence)])
    _ = try await runtime.start()
    hub.deliverLocations([fix()])
    return (runtime, store)
  }

  private func insertOne(_ runtime: TrackingRuntimeCore, extras: [String: RuntimePayload] = [:]) async throws
    -> RuntimePayload
  {
    try await runtime.getCurrentPosition(options: [
      "maximumAge": .int(5000), "persist": .bool(true), "extras": .object(extras),
    ])
  }

  private func row(_ store: FakeLocationStore, _ index: Int = 0) throws -> LocationRecordInput {
    try XCTUnwrap(index < store.inserted.count ? store.inserted[index] : nil)
  }

  private func parse(_ json: String?) throws -> [String: Any] {
    let text = try XCTUnwrap(json)
    return try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any])
  }

  func testStoresTheRenderedTemplateAndKeepsTheRecordJsonAsTheRecord() async throws {
    let (runtime, store) = try await makeRuntime(persistence: [
      "locationTemplate": .string(#"{"id":"<%= uuid %>","lat":<%= latitude %>}"#),
      "extras": .object(["env": .string("cfg")]),
    ])
    _ = try await insertOne(runtime, extras: ["req": .int(1)])
    XCTAssertEqual(store.inserted.count, 1)
    let stored = try row(store)
    let payload = try parse(stored.payloadJson)
    XCTAssertEqual(payload["id"] as? String, "fix-1")
    XCTAssertEqual((payload["lat"] as? NSNumber)?.doubleValue, 50.0)
    XCTAssertEqual(payload["env"] as? String, "cfg")
    XCTAssertEqual((payload["req"] as? NSNumber)?.intValue, 1)
    XCTAssertEqual(payload.count, 4)
    XCTAssertNil(stored.renderError)
    XCTAssertNotNil(try parse(stored.recordJson)["coords"])
  }

  func testChangingTheTemplateAfterInsertLeavesTheQueuedPayloadUnchanged() async throws {
    let (runtime, store) = try await makeRuntime(persistence: ["locationTemplate": .string(#"{"v":1}"#)])
    _ = try await insertOne(runtime)
    let firstPayload = try row(store).payloadJson
    _ = try await runtime.setConfig(["persistence": .object(["locationTemplate": .string(#"{"v":2}"#)])])
    _ = try await insertOne(runtime)
    XCTAssertEqual(store.inserted.count, 2)
    XCTAssertEqual(firstPayload, #"{"v":1}"#)
    XCTAssertEqual(try row(store, 0).payloadJson, firstPayload)
    XCTAssertEqual(try row(store, 1).payloadJson, #"{"v":2}"#)
  }

  func testARenderErrorStoresTheRecordWithoutAPayload() async throws {
    let (runtime, store) = try await makeRuntime(persistence: [
      "locationTemplate": .string(#"{"v":<%= nope %>}"#)
    ])
    let live = try await insertOne(runtime)
    XCTAssertEqual(store.inserted.count, 1)
    let stored = try row(store)
    XCTAssertNil(stored.payloadJson)
    XCTAssertTrue((stored.renderError ?? "").contains("nope"))
    XCTAssertEqual(try parse(stored.recordJson)["uuid"] as? String, "fix-1")
    if case .object(let o) = live { XCTAssertEqual(o["uuid"], .string("fix-1")) } else { XCTFail("live record") }
  }

  func testNoTemplateStoresThePublicRecordAndEpochOnlyInThePayload() async throws {
    let (runtime, store) = try await makeRuntime(persistence: ["timestampFormat": .string("epoch")])
    _ = try await insertOne(runtime)
    let stored = try row(store)
    let payload = try parse(stored.payloadJson)
    XCTAssertEqual((payload["timestamp"] as? NSNumber)?.int64Value, 10_000)
    XCTAssertTrue((try parse(stored.recordJson)["timestamp"] as? String ?? "").hasPrefix("1970-01-01T00:00:10"))
    XCTAssertNotNil(payload["extras"])
  }

  func testNoTemplateWithIsoStoresTheSameContentForRecordAndPayload() async throws {
    let (runtime, store) = try await makeRuntime(persistence: [:])
    _ = try await insertOne(runtime)
    let stored = try row(store)
    XCTAssertEqual(
      try parse(stored.recordJson) as NSDictionary, try parse(stored.payloadJson) as NSDictionary)
  }

  private func insertDirect(_ runtime: TrackingRuntimeCore, source: InsertSource, event: String?) {
    var f = fix()
    f.uuid = "direct-1"
    _ = runtime.buildAndMaybePersistFixLocked(
      f, source: source, event: event, requestedPersist: nil, callExtras: [:], enabledOverride: true)
  }

  private func directRow(_ store: FakeLocationStore) throws -> LocationRecordInput {
    try XCTUnwrap(store.inserted.last { $0.uuid == "direct-1" })
  }

  func testABlankTemplateMotionchangePayloadEqualsTheRecordWithNoExtraKey() async throws {
    let (runtime, store) = try await makeRuntime(persistence: [:])
    insertDirect(runtime, source: .motionchange, event: "motionchange")
    let stored = try directRow(store)
    XCTAssertEqual(
      try parse(stored.recordJson) as NSDictionary, try parse(stored.payloadJson) as NSDictionary)
    XCTAssertNil(try parse(stored.payloadJson)["event"])
  }

  func testAnEventTagRendersTheMotionchangeEventName() async throws {
    let (runtime, store) = try await makeRuntime(persistence: [
      "locationTemplate": .string(#"{"e":"<%= event %>"}"#)
    ])
    insertDirect(runtime, source: .motionchange, event: "motionchange")
    XCTAssertEqual(try parse(try directRow(store).payloadJson) as NSDictionary, ["e": "motionchange"] as NSDictionary)
  }

  func testAGeofenceSourceRecordRendersWithTheGeofenceTemplate() async throws {
    let (runtime, store) = try await makeRuntime(persistence: [
      "locationTemplate": .string(#"{"w":"loc"}"#), "geofenceTemplate": .string(#"{"w":"geo"}"#),
    ])
    insertDirect(runtime, source: .geofence, event: nil)
    let stored = try directRow(store)
    XCTAssertEqual(stored.source, .geofence)
    XCTAssertEqual(try parse(stored.payloadJson) as NSDictionary, ["w": "geo"] as NSDictionary)
  }

  func testArrayTemplateWarningGoesToTheRuntimeDiagSinkWithoutValues() async throws {
    let sink = RecordingDiag()
    let (runtime, store) = try await makeRuntime(
      persistence: [
        "locationTemplate": .string("[<%= latitude %>]"),
        "extras": .object(["k": .string("SECRET-EXTRA")]),
      ], diag: sink)
    _ = try await insertOne(runtime)
    XCTAssertEqual(try row(store).payloadJson, "[50]")
    XCTAssertEqual(sink.lines.count, 1)
    for line in sink.lines { XCTAssertFalse(line.contains("SECRET-EXTRA")) }
  }
}
