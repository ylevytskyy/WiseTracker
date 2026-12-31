import Foundation

/// The debug-build queue hook of the HTTP matrix (scripts/http-matrix.sh): made-up rows (no location), counts, clear.
/// Release builds compile it out and the module function rejects.
enum DebugQueue {
  static var available: Bool {
    #if DEBUG
      return true
    #else
      return false
    #endif
  }

  static func run(op: String, count: Int, fire: Bool) throws -> [String: Any] {
    guard available, let db = NativeStores.trackingDb else { throw TrackerError("UNKNOWN") }
    _ = SyncRuntime.host  // opens the sync worker: stale claims of a dead session are freed before any count
    switch op {
    case "insert":
      let cfg = ConfigNormalizer.defaults(platform: .ios)
      let now = Int64(Date().timeIntervalSince1970 * 1000)
      for _ in 0..<max(0, count) {
        let id = "mx-" + UUID().uuidString
        _ = try db.insertLocation(
          LocationRecordInput(
            uuid: id, source: .tracking, occurredAtMs: now, insertedAtMs: now,
            recordJson: "{\"uuid\":\"\(id)\"}", payloadJson: "{\"uuid\":\"\(id)\"}"),
          enabled: true, config: cfg, nowMs: now)
      }
      if fire { SyncRuntime.request(.newRecord) }
    case "clear": try db.destroyLocations()
    case "count": break
    default: throw TrackerError("UNKNOWN")
    }
    let total = try db.getCount()
    let uploadable = try db.getUploadableCount()
    return ["total": total, "uploadable": uploadable, "claimed": total - uploadable]
  }
}
