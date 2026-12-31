import Foundation
import XCTest

@testable import WiseTrackerCore

/// Maps a case's `input.function` to a core function. Add new core functions here.
func runCore(function: String, args: [Any]) throws -> Any {
  switch function {
  case "libraryVersion":
    return WiseTrackerCore.libraryVersion()
  case _ where PayloadCases.functions.contains(function):
    return try PayloadCases.run(function: function, args: args)
  case _ where SyncCases.functions.contains(function):
    return try SyncCases.run(function: function, args: args)
  case _ where AuthorizationCases.functions.contains(function):
    return try AuthorizationCases.run(function: function, args: args)
  case _ where RpcCases.functions.contains(function):
    return try RpcCases.run(function: function, args: args)
  case _ where GeofenceCases.functions.contains(function):
    return try GeofenceCases.run(function: function, args: args)
  default:
    throw CaseError.unknownFunction(function)
  }
}

enum CaseError: Error {
  case unknownFunction(String)
  case malformed(String)
}

final class SharedCasesTests: XCTestCase {
  /// packages/wisetracker/shared-tests, found from this file's path (ios/CoreTests/<file>).
  static let casesDir = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent().deletingLastPathComponent()
    .deletingLastPathComponent().appendingPathComponent("shared-tests")

  func testEverySharedCasePasses() throws {
    let files = try caseFiles(in: Self.casesDir)
    XCTAssertFalse(files.isEmpty, "no shared cases found in \(Self.casesDir.path)")
    for file in files {
      let data = try Data(contentsOf: file)
      guard let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
        let name = json["name"] as? String
      else {
        XCTFail("malformed case \(file.lastPathComponent)")
        continue
      }
      if json["configCases"] != nil {
        for failure in runConfigCase(json) { XCTFail("\(name) [\(file.lastPathComponent)]: \(failure)") }
        continue
      }
      if json["accuracyCases"] != nil {
        for failure in runAccuracyCase(json) { XCTFail("\(name) [\(file.lastPathComponent)]: \(failure)") }
        continue
      }
      if json["elasticityCases"] != nil {
        for failure in runElasticityCase(json) { XCTFail("\(name) [\(file.lastPathComponent)]: \(failure)") }
        continue
      }
      if json["locationFilterCases"] != nil {
        for failure in runLocationFilterCase(json) { XCTFail("\(name) [\(file.lastPathComponent)]: \(failure)") }
        continue
      }
      if json["odometerCases"] != nil {
        for failure in runOdometerCase(json) { XCTFail("\(name) [\(file.lastPathComponent)]: \(failure)") }
        continue
      }
      if json["motionTransitionCases"] != nil {
        for failure in runMotionTransitionCase(json) { XCTFail("\(name) [\(file.lastPathComponent)]: \(failure)") }
        continue
      }
      if json["eventGateSteps"] != nil {
        for failure in runEventGateCase(json) { XCTFail("\(name) [\(file.lastPathComponent)]: \(failure)") }
        continue
      }
      if json["locationSteps"] != nil {
        for failure in runLocationCase(json) { XCTFail("\(name) [\(file.lastPathComponent)]: \(failure)") }
        continue
      }
      if json["steps"] != nil {
        for failure in runJourneyCase(json) { XCTFail("\(name) [\(file.lastPathComponent)]: \(failure)") }
        continue
      }
      guard let input = json["input"] as? [String: Any],
        let function = input["function"] as? String,
        let expected = json["expected"]
      else {
        XCTFail("malformed case \(file.lastPathComponent)")
        continue
      }
      let args = input["args"] as? [Any] ?? []
      do {
        let actual = try runCore(function: function, args: args)
        if GeofenceCases.functions.contains(function) {
          XCTAssertTrue(
            GeofenceCases.matches(function: function, expected: expected, actual: actual),
            "\(name) [\(file.lastPathComponent)]: expected \(expected), got \(actual)")
        } else if AuthorizationCases.functions.contains(function) {
          XCTAssertTrue(
            StrictJsonEqual.equal(actual, expected),
            "\(name) [\(file.lastPathComponent)]: \(AuthorizationCases.describeMismatch(expected: expected, actual: actual))"
          )
        } else {
          XCTAssertTrue(
            StrictJsonEqual.equal(actual, expected),
            "\(name) [\(file.lastPathComponent)]: expected \(expected), got \(actual)")
        }
      } catch {
        XCTFail("\(name) [\(file.lastPathComponent)]: \(error)")
      }
    }
  }

  private func caseFiles(in dir: URL) throws -> [URL] {
    guard
      let walker = FileManager.default.enumerator(at: dir, includingPropertiesForKeys: nil)
    else { return [] }
    // logger-redaction/ has its own runner (LogRedactionFixtureTests): its cases are not input/expected function calls.
    return (walker.allObjects as! [URL]).filter { $0.pathExtension == "json" && !$0.path.contains("/logger-redaction/") }
      .sorted { $0.path < $1.path }
  }
}
