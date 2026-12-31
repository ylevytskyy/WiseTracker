import ExpoModulesCore

/// SYNC_FAILED with the HTTP status (0 for network, timeout or TLS). The JS error has no extra fields on iOS, so the status
/// is in the fixed message text as "status=N" and in `status`.
final class SyncFailedError: Exception, @unchecked Sendable {
  let status: Int

  init(status: Int, file: String = #fileID, line: UInt = #line, function: String = #function) {
    self.status = status
    super.init(
      name: "WiseTrackerError", description: "WiseTracker error SYNC_FAILED status=\(status).", code: "SYNC_FAILED",
      file: file, line: line, function: function)
  }
}

enum SyncBridgeResult {
  /// Settles the `sync()` promise from the coordinator's result.
  static func settle(_ result: SyncResult, _ promise: Promise) {
    guard let error = result.error else {
      promise.resolve(SyncBridge.parse(records: result.uploadedRecordJson))
      return
    }
    if error.code == "NO_URL" {
      promise.reject(TrackerError("NO_URL"))
    } else {
      promise.reject(SyncFailedError(status: error.status))
    }
  }
}
