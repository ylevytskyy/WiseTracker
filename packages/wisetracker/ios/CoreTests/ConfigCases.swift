import Foundation
import XCTest

@testable import WiseTrackerCore

private let secretConfigKeys: Set<String> = [
  "authorization.accessToken", "authorization.refreshToken", "authorization.refreshPayload",
  "authorization.refreshHeaders",
]

func runConfigCase(_ json: [String: Any]) -> [String] {
  guard let cases = json["configCases"] as? [[String: Any]] else {
    return ["missing configCases"]
  }
  var failures: [String] = []

  for (idx, item) in cases.enumerated() {
    let id = item["id"] as? String ?? "case-\(idx)"
    let platformRaw = item["platform"] as? String ?? "ios"
    guard let platform = ConfigPlatform(rawValue: platformRaw) else {
      failures.append("\(id): unknown platform \(platformRaw)")
      continue
    }
    let resetFlag = item["reset"] as? Bool ?? true
    let initialRaw = item["initial"] as? [String: Any]
    let incomingRaw = item["incoming"] as? [String: Any] ?? [:]
    let expect = item["expect"] as? [String: Any] ?? [:]

    let baseConfig: NormalizedConfig
    if let initialRaw {
      baseConfig = ConfigNormalizer.commit(
        current: ConfigNormalizer.defaults(platform: platform),
        incoming: RuntimePayload.fromDictionary(initialRaw),
        reset: true,
        platform: platform
      ).current
    } else {
      baseConfig = ConfigNormalizer.defaults(platform: platform)
    }

    let result = ConfigNormalizer.commit(
      current: baseConfig,
      incoming: RuntimePayload.fromDictionary(incomingRaw),
      reset: resetFlag,
      platform: platform
    )

    if let expectedValues = expect["values"] as? [String: Any] {
      for (keyPath, expectedRaw) in expectedValues.sorted(by: { $0.key < $1.key }) {
        let expected = RuntimePayload.fromAny(expectedRaw)
        let actual = result.current.value(at: keyPath) ?? .null  // an absent key reads as null
        if actual != expected {
          // Token-bearing keys are never printed, not even test values.
          if secretConfigKeys.contains(keyPath) {
            failures.append("\(id): key '\(keyPath)' differs (value not shown)")
          } else {
            failures.append("\(id): key '\(keyPath)' expected \(expected), got \(actual)")
          }
        }
      }
    }

    if let expectedWarningsCount = (expect["warningsCount"] as? NSNumber)?.intValue {
      if result.warnings.count != expectedWarningsCount {
        failures.append(
          "\(id): expected \(expectedWarningsCount) warnings, got \(result.warnings.count) (\(result.warnings))")
      }
    }

    if let substrings = expect["warningSubstrings"] as? [String] {
      for sub in substrings {
        if !result.warnings.contains(where: { $0.contains(sub) }) {
          failures.append("\(id): expected a warning containing '\(sub)', got \(result.warnings)")
        }
      }
    }

    if let expectedChanged = expect["changedKeys"] as? [String] {
      let actualChanged = result.changedKeys.sorted()
      let sortedExpected = expectedChanged.sorted()
      if actualChanged != sortedExpected {
        failures.append("\(id): expected changedKeys \(sortedExpected), got \(actualChanged)")
      }
    }
  }

  return failures
}
