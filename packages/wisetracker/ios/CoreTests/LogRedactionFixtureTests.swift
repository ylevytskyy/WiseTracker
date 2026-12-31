import Foundation
import XCTest

@testable import WiseTrackerCore

/// Runs shared-tests/logger-redaction/*.json (the Android runner reuses the same file). A failure names the case and
/// never prints the input or the output, so a made-up token in a case cannot reach a test log.
final class LogRedactionFixtureTests: XCTestCase {
  static let dir = SharedCasesTests.casesDir.appendingPathComponent("logger-redaction")

  func testEveryRedactionCaseInTheSharedFixturePasses() throws {
    let files = try FileManager.default.contentsOfDirectory(at: Self.dir, includingPropertiesForKeys: nil)
      .filter { $0.pathExtension == "json" }
    XCTAssertFalse(files.isEmpty, "no redaction fixture found in \(Self.dir.path)")
    var total = 0
    for file in files {
      let json = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? [String: Any])
      let cases = try XCTUnwrap(json["redactionCases"] as? [[String: Any]], "malformed \(file.lastPathComponent)")
      for entry in cases {
        let name = entry["name"] as? String ?? "?"
        guard let input = entry["input"] as? String, let expected = entry["expected"] as? String else {
          XCTFail("malformed case: \(name)")
          continue
        }
        total += 1
        let actual = LogRedactor.redact(input)
        XCTAssertTrue(actual == expected, "redaction case failed: \(name)")
        XCTAssertTrue(LogRedactor.redact(actual) == actual, "redaction is not idempotent: \(name)")
      }
    }
    XCTAssertGreaterThanOrEqual(total, 20)
  }
}
