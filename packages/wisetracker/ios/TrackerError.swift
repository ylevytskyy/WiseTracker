import ExpoModulesCore

/// A stable error code for JavaScript (the codes in src/errors.ts). The text is fixed, so no
/// native message can carry anything sensitive.
final class TrackerError: Exception, @unchecked Sendable {
  init(_ code: String, file: String = #fileID, line: UInt = #line, function: String = #function) {
    super.init(
      name: "WiseTrackerError", description: "WiseTracker error \(code).", code: code, file: file,
      line: line, function: function)
  }
}
