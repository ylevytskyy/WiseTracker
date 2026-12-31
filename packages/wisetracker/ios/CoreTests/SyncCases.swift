import Foundation

@testable import WiseTrackerCore

/// Runs the shared cases for redirectPolicy and syncTriggerGate (shared-tests/sync/).
enum SyncCases {
  static let functions: Set<String> = ["redirectPolicy", "syncTriggerGate"]

  static func run(function: String, args: [Any]) throws -> Any {
    guard let a = args.first as? [String: Any] else { throw CaseError.malformed("\(function) args") }
    switch function {
    case "redirectPolicy":
      guard let current = a["currentUrl"] as? String, let status = (a["status"] as? NSNumber)?.intValue,
        let hops = (a["hops"] as? NSNumber)?.intValue
      else { throw CaseError.malformed("redirectPolicy args") }
      let location = a["location"] as? String  // JSON null arrives as NSNull, which is nil here
      switch RedirectPolicy.next(currentUrl: current, status: status, location: location, hops: hops) {
      case .follow(let url): return ["follow": url] as [String: Any]
      case .fail: return ["fail": true] as [String: Any]
      }
    case "syncTriggerGate":
      guard let name = a["trigger"] as? String, let trigger = SyncTrigger(rawValue: name),
        let c = a["config"] as? [String: Any], let n = a["network"] as? [String: Any],
        let url = c["url"] as? String, let autoSync = c["autoSync"] as? Bool,
        let threshold = (c["autoSyncThreshold"] as? NSNumber)?.intValue,
        let cellular = c["disableAutoSyncOnCellular"] as? Bool,
        let connected = n["connected"] as? Bool, let onWifi = n["onWifi"] as? Bool,
        let count = (a["uploadableCount"] as? NSNumber)?.intValue
      else { throw CaseError.malformed("syncTriggerGate args") }
      let config = HttpSyncConfig(
        url: url, autoSync: autoSync, autoSyncThreshold: threshold, disableAutoSyncOnCellular: cellular)
      return SyncTriggerGate.allowed(
        trigger: trigger, config: config, network: NetworkState(connected: connected, onWifi: onWifi),
        uploadableCount: count)
    default:
      throw CaseError.unknownFunction(function)
    }
  }
}
