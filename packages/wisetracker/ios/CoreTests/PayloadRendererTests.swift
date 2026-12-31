import XCTest

@testable import WiseTrackerCore

final class PayloadRendererTests: XCTestCase {
  private func record(uuid: String = "u-1", latitude: Double = 50.25) -> [String: RuntimePayload] {
    [
      "uuid": .string(uuid),
      "timestamp": .string("2026-01-02T03:04:05.678Z"),
      "is_moving": .bool(true),
      "odometer": .double(1234.5),
      "mock": .bool(false),
      "coords": .object(["latitude": .double(latitude), "longitude": .double(30.5), "accuracy": .double(5)]),
      "extras": .object([:]),
    ]
  }

  private func render(
    _ template: String,
    record: [String: RuntimePayload]? = nil,
    extras: [String: RuntimePayload] = [:],
    source: InsertSource = .tracking,
    format: String = "iso",
    diag: DiagSink? = nil
  ) -> RenderedPayload {
    PayloadRenderer.render(
      source: source, record: record ?? self.record(), extras: extras, locationTemplate: template,
      geofenceTemplate: "", timestampFormat: format, diag: diag)
  }

  func testEscapesControlCharactersAndQuotesToTheExactJsonText() {
    let out = render(
      #"{"id":"<%= uuid %>"}"#, record: record(uuid: "a\"b\\c\u{01}\u{1f}\n\t\u{7f}"))
    // DEL (0x7f) needs no escape in JSON, so it stays a raw character.
    XCTAssertEqual(out.payloadJson, #"{"id":"a\"b\\c\u0001\u001f\n\t"# + "\u{7f}\"}")
    XCTAssertNil(out.renderError)
  }

  func testOutputKeysAreSortedAndNumbersAreJsonNumbers() {
    let out = render(#"{"z":<%= latitude %>,"a":<%= accuracy %>,"m":1e2}"#)
    XCTAssertEqual(out.payloadJson, #"{"a":5,"m":100,"z":50.25}"#)
  }

  func testNonFiniteExtrasBecomeNullInTheOutput() {
    let out = render(
      #"{"a":1}"#, extras: ["n": .double(.nan), "i": .double(.infinity)])
    XCTAssertEqual(out.payloadJson, #"{"a":1,"i":null,"n":null}"#)
  }

  func testUnknownTagErrorNamesTheTagButNoRecordValues() {
    let out = render(#"{"a":"<%= uuid %>","b":<%= nope %>}"#, record: record(uuid: "SECRET-UUID"))
    XCTAssertNil(out.payloadJson)
    let reason = out.renderError ?? ""
    XCTAssertTrue(reason.contains("nope"), reason)
    XCTAssertFalse(reason.contains("SECRET-UUID"), reason)
  }

  func testParseErrorNamesAPositionButNoRecordValues() {
    let out = render(#"{"a":"<%= uuid %>" "b":1}"#, record: record(uuid: "SECRET-UUID"))
    XCTAssertNil(out.payloadJson)
    let reason = out.renderError ?? ""
    XCTAssertTrue(reason.contains(where: { $0.isNumber }), reason)
    XCTAssertFalse(reason.contains("SECRET-UUID"), reason)
  }

  func testArrayTemplateWritesOneWarningWithoutValues() {
    let sink = RecordingDiag()
    let out = render("[<%= latitude %>]", extras: ["token": .string("SECRET-EXTRA")], diag: sink)
    XCTAssertEqual(out.payloadJson, "[50.25]")
    XCTAssertEqual(sink.lines.count, 1)
    for line in sink.lines {
      XCTAssertFalse(line.contains("SECRET-EXTRA"))
      XCTAssertFalse(line.contains("50.25"))
    }
  }

  func testArrayTemplateWithoutExtrasWritesNoWarning() {
    let sink = RecordingDiag()
    _ = render("[<%= latitude %>]", diag: sink)
    XCTAssertTrue(sink.lines.isEmpty)
  }

  func testRenderErrorLogLineHasNoRecordValues() {
    let sink = RecordingDiag()
    _ = render(
      #"{"a":"<%= uuid %>" "b":1}"#, record: record(uuid: "SECRET-UUID", latitude: 51.123456), diag: sink)
    XCTAssertFalse(sink.lines.isEmpty)
    for line in sink.lines {
      XCTAssertFalse(line.contains("SECRET-UUID"), line)
      XCTAssertFalse(line.contains("51.123456"), line)
    }
  }

  func testConfigOverloadReadsTemplatesFromConfig() {
    let cfg = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: [
        "persistence": .object([
          "locationTemplate": .string(#"{"w":"loc"}"#),
          "geofenceTemplate": .string(#"{"w":"geo"}"#),
        ])
      ],
      reset: true, platform: .ios
    ).current
    XCTAssertEqual(
      PayloadRenderer.render(source: .motionchange, record: record(), extras: [:], config: cfg).payloadJson,
      #"{"w":"loc"}"#)
    XCTAssertEqual(
      PayloadRenderer.render(source: .geofence, record: record(), extras: [:], config: cfg).payloadJson,
      #"{"w":"geo"}"#)
  }

  func testConfigOverloadWithEpochGivesEpochTimestampInThePayload() throws {
    let cfg = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["persistence": .object(["timestampFormat": .string("epoch")])],
      reset: true, platform: .ios
    ).current
    let out = PayloadRenderer.render(source: .tracking, record: record(), extras: [:], config: cfg)
    let parsed = try JSONSerialization.jsonObject(with: Data((out.payloadJson ?? "").utf8)) as? [String: Any]
    XCTAssertEqual((parsed?["timestamp"] as? NSNumber)?.int64Value, 1_767_323_045_678)
  }

  func testHeaderMergeLogsDroppedKeyNamesNeverValues() {
    let sink = RecordingDiag()
    let merged = UploadHeaders.merge(
      ["X-Count": .int(5), "X-Secret": .object(["k": .string("SECRET-HEADER")]), "X-Ok": .string("TOKEN-VALUE")],
      diag: sink)
    XCTAssertEqual(merged, ["Content-Type": "application/json", "X-Ok": "TOKEN-VALUE"])
    let log = sink.lines.joined(separator: "\n")
    XCTAssertTrue(log.contains("X-Count") && log.contains("X-Secret"), log)
    XCTAssertFalse(log.contains("SECRET-HEADER") || log.contains("TOKEN-VALUE") || log.contains("5"), log)
  }

  func testBodyBuilderRejectsInvalidPayloadWithoutEchoingIt() {
    let out = UploadBody.build(
      payloads: [#"{"secret":"SECRET-PAYLOAD" "#], batch: false, rootProperty: "location", params: [:])
    XCTAssertNil(out.body)
    XCTAssertEqual(out.errorCode, "INVALID_PAYLOAD")
  }
}
