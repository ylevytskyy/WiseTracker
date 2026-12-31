import Foundation

/// Why a sync check is asked for. `manual` is the JS sync() call; every other value is automatic.
public enum SyncTrigger: String, Sendable, Equatable, CaseIterable {
  case newRecord = "NEW_RECORD"
  case motionChange = "MOTION_CHANGE"
  case appResume = "APP_RESUME"
  case appPause = "APP_PAUSE"
  case boot = "BOOT"
  case heartbeat = "HEARTBEAT"
  case connectivityRestored = "CONNECTIVITY_RESTORED"
  case backgroundFetch = "BACKGROUND_FETCH"
  case firstReady = "FIRST_READY"
  case manual = "MANUAL"

  public var bypassThreshold: Bool { self == .motionChange }

  /// The trigger that stands for this one and a later one: the threshold bypass sticks.
  public func merge(_ other: SyncTrigger) -> SyncTrigger { bypassThreshold ? self : other }
}

public struct NetworkState: Sendable, Equatable {
  public var connected: Bool
  public var onWifi: Bool

  public init(connected: Bool, onWifi: Bool) {
    self.connected = connected
    self.onWifi = onWifi
  }
}

/// The http settings one sync check reads. A drain takes a fresh snapshot before each request.
public struct HttpSyncConfig: Sendable, Equatable {
  public var url: String
  public var method: String
  public var autoSync: Bool
  public var autoSyncThreshold: Int
  public var batchSync: Bool
  public var maxBatchSize: Int
  public var timeoutMs: Int
  public var headers: [String: RuntimePayload]
  public var params: [String: RuntimePayload]
  public var rootProperty: String
  public var disableAutoSyncOnCellular: Bool
  public var order: SortOrder

  public init(
    url: String = "", method: String = "POST", autoSync: Bool = true, autoSyncThreshold: Int = 0,
    batchSync: Bool = false, maxBatchSize: Int = -1, timeoutMs: Int = 60000,
    headers: [String: RuntimePayload] = [:], params: [String: RuntimePayload] = [:],
    rootProperty: String = "location", disableAutoSyncOnCellular: Bool = false, order: SortOrder = .asc
  ) {
    self.url = url
    self.method = method
    self.autoSync = autoSync
    self.autoSyncThreshold = autoSyncThreshold
    self.batchSync = batchSync
    self.maxBatchSize = maxBatchSize
    self.timeoutMs = timeoutMs
    self.headers = headers
    self.params = params
    self.rootProperty = rootProperty
    self.disableAutoSyncOnCellular = disableAutoSyncOnCellular
    self.order = order
  }
}

public enum RedirectDecision: Sendable, Equatable {
  case follow(String)
  case fail
}

/// Decides whether a 307 or 308 response is followed. Only the same host (case-insensitive, any port) is
/// followed, never from HTTPS to HTTP, at most `maxRedirects` times per request. Everything else fails.
public enum RedirectPolicy {
  public static let maxRedirects = 20

  /// `hops` is the number of redirects already followed for this request.
  public static func next(currentUrl: String, status: Int, location: String?, hops: Int) -> RedirectDecision {
    guard status == 307 || status == 308, hops < maxRedirects else { return .fail }
    guard let text = location?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty,
      isWellFormed(text),
      let current = URL(string: currentUrl),
      let target = URL(string: text, relativeTo: current)?.absoluteURL,
      authorityIsUnambiguous(currentUrl), authorityIsUnambiguous(target.absoluteString),
      !hasDotSegmentInAbsoluteReference(text),
      let currentScheme = current.scheme?.lowercased(), let targetScheme = target.scheme?.lowercased(),
      currentScheme == "http" || currentScheme == "https",
      targetScheme == "http" || targetScheme == "https",
      let currentHost = current.host?.lowercased(), let targetHost = target.host?.lowercased(),
      currentHost == targetHost
    else { return .fail }
    if currentScheme == "https" && targetScheme == "http" { return .fail }
    return .follow(target.absoluteString)
  }

  /// RFC 3986 appendix B split: scheme, authority and path of a reference.
  private static let split = try! NSRegularExpression(
    pattern: "^(?:([^:/?#]+):)?(?://([^/?#]*))?([^?#]*)(?:\\?([^#]*))?(?:#(.*))?$", options: [.dotMatchesLineSeparators])

  private static func parts(_ text: String) -> (scheme: String?, authority: String?, path: String)? {
    let ns = text as NSString
    guard let m = split.firstMatch(in: text, range: NSRange(location: 0, length: ns.length)) else { return nil }
    func group(_ i: Int) -> String? {
      let r = m.range(at: i)
      return r.location == NSNotFound ? nil : ns.substring(with: r)
    }
    return (group(1), group(2), group(3) ?? "")
  }

  /// Absolute and network-path references with dot segments fail, as in the Kotlin core, so both agree.
  private static func hasDotSegmentInAbsoluteReference(_ text: String) -> Bool {
    guard let p = parts(text) else { return true }
    guard p.scheme != nil || p.authority != nil else { return false }
    return p.path.split(separator: "/", omittingEmptySubsequences: false).contains { $0 == "." || $0 == ".." }
  }

  /// An authority other readers could take differently fails: any userinfo ('@'), a '%' in the host, a port that is
  /// not all digits (or a second colon), or anything after an IP literal that is not a numeric port.
  private static func authorityIsUnambiguous(_ url: String) -> Bool {
    guard let p = parts(url) else { return false }
    guard let authority = p.authority else { return true }
    if authority.contains("@") { return false }
    var host = authority
    var port: Substring?
    if authority.hasPrefix("[") {
      guard let close = authority.firstIndex(of: "]") else { return false }
      host = String(authority[...close])
      let rest = authority[authority.index(after: close)...]
      if !rest.isEmpty {
        guard rest.first == ":" else { return false }
        port = rest.dropFirst()
      }
    } else if let colon = authority.firstIndex(of: ":") {
      host = String(authority[..<colon])
      port = authority[authority.index(after: colon)...]
    }
    if host.contains("%") { return false }
    guard let port else { return true }
    return !port.isEmpty && port.allSatisfy { $0 >= "0" && $0 <= "9" }
  }

  /// Plain ASCII, no controls, no characters a URL may not contain, every percent followed by two hex digits.
  private static func isWellFormed(_ text: String) -> Bool {
    let units = Array(text.utf16)
    let banned = Set("\"<>\\^`{|}".utf16)
    var i = 0
    while i < units.count {
      let c = units[i]
      if c <= 0x20 || c >= 0x7F || banned.contains(c) { return false }
      if c == 0x25 && (i + 2 >= units.count || !isHex(units[i + 1]) || !isHex(units[i + 2])) { return false }
      i += 1
    }
    return true
  }

  private static func isHex(_ c: UInt16) -> Bool {
    (c >= 0x30 && c <= 0x39) || (c >= 0x61 && c <= 0x66) || (c >= 0x41 && c <= 0x46)
  }
}

public enum SyncTriggerGate {
  /// Whether a check for `trigger` may start a drain. Manual always may. An automatic trigger needs autoSync, a
  /// non-blank URL and the network rule; and the threshold, except for motionchange. A threshold of 0 or less
  /// means none. `uploadableCount` is the number of unlocked rows with a payload.
  public static func allowed(
    trigger: SyncTrigger, config: HttpSyncConfig, network: NetworkState, uploadableCount: Int
  ) -> Bool {
    if trigger == .manual { return true }
    if !config.autoSync || config.url.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return false }
    if !networkAllows(config: config, network: network) { return false }
    return trigger.bypassThreshold || config.autoSyncThreshold <= 0 || uploadableCount >= config.autoSyncThreshold
  }

  /// No connection blocks automatic sync; with disableAutoSyncOnCellular it also needs Wi-Fi.
  public static func networkAllows(config: HttpSyncConfig, network: NetworkState) -> Bool {
    network.connected && (!config.disableAutoSyncOnCellular || network.onWifi)
  }
}
