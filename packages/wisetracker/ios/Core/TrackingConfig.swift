import Foundation

public enum ConfigPlatform: String, Sendable, Equatable {
  case ios
  case android
}

public enum PersistMode: String, Sendable, Equatable {
  case all = "All"
  case location = "Location"
  case geofence = "Geofence"
  case none = "None"
}

public enum SortOrder: String, Sendable, Equatable {
  case asc = "ASC"
  case desc = "DESC"
}

/// Plaintext runtime flags stored separately from encrypted config so minimal runtime state
/// remains readable even when encrypted config cannot be decrypted yet (e.g. before first unlock).
public struct RuntimeFlags: Sendable, Equatable {
  public var enabled: Bool
  public var isMoving: Bool
  public var trackingMode: String

  public init(enabled: Bool = false, isMoving: Bool = false, trackingMode: String = "location") {
    self.enabled = enabled
    self.isMoving = isMoving
    self.trackingMode = trackingMode
  }

  public func toDictionary() -> [String: Any] {
    [
      "enabled": enabled,
      "isMoving": isMoving,
      "trackingMode": trackingMode,
    ]
  }

  public static func fromDictionary(_ dict: [String: Any]) -> RuntimeFlags? {
    guard let enabled = dict["enabled"] as? Bool,
      let isMoving = dict["isMoving"] as? Bool,
      let trackingMode = dict["trackingMode"] as? String
    else { return nil }
    return RuntimeFlags(enabled: enabled, isMoving: isMoving, trackingMode: trackingMode)
  }
}

public enum ConfigLoadResult: Sendable, Equatable {
  case loaded(NormalizedConfig)
  case notFound
  case unreadable(String)
}

/// Port for encrypted config persistence and separate plaintext runtime flags.
public protocol ConfigStorePort: Sendable {
  func loadConfig() -> ConfigLoadResult
  func saveConfig(_ config: NormalizedConfig) throws
  func loadRuntimeFlags() -> RuntimeFlags?
  func saveRuntimeFlags(_ flags: RuntimeFlags) throws
}

/// Canonical normalized configuration represented as dotted v5 paths + structured dictionary.
public struct NormalizedConfig: Sendable, Equatable {
  public let platform: ConfigPlatform
  public let values: [String: RuntimePayload]
  /// Tracks whether `geolocation.filter.policy` was explicitly supplied by the user so
  /// subsequent merges know whether auto-relaxation still applies.
  public let explicitFilterPolicy: Bool
  /// Tracks whether `app.heartbeatInterval` was explicitly supplied by the user.
  public let explicitHeartbeatInterval: Bool

  public init(
    platform: ConfigPlatform,
    values: [String: RuntimePayload],
    explicitFilterPolicy: Bool = false,
    explicitHeartbeatInterval: Bool = false
  ) {
    self.platform = platform
    self.values = values
    self.explicitFilterPolicy = explicitFilterPolicy
    self.explicitHeartbeatInterval = explicitHeartbeatInterval
  }

  public func value(at keyPath: String) -> RuntimePayload? {
    values[keyPath]
  }

  public var persistMode: PersistMode {
    if case .string(let s) = values["persistence.persistMode"], let mode = PersistMode(rawValue: s) {
      return mode
    }
    return .all
  }

  public var maxDaysToPersist: Int {
    if case .int(let v) = values["persistence.maxDaysToPersist"] { return v }
    return 1
  }

  public var maxRecordsToPersist: Int {
    if case .int(let v) = values["persistence.maxRecordsToPersist"] { return v }
    return -1
  }

  public var locationsOrderDirection: SortOrder {
    if case .string(let s) = values["persistence.locationsOrderDirection"], let o = SortOrder(rawValue: s) {
      return o
    }
    return .asc
  }

  public var disableProviderChangeRecord: Bool {
    if case .bool(let b) = values["geolocation.disableProviderChangeRecord"] { return b }
    return false
  }

  /// Nested v5 compound dictionary representation suitable for `getState()` and JSON serialization.
  public func toNestedPayload() -> [String: RuntimePayload] {
    var root: [String: Any] = [:]
    for (path, payload) in values {
      insert(value: payload.toAny(), at: path.split(separator: ".").map(String.init), into: &root)
    }
    return RuntimePayload.fromDictionary(root)
  }

  public func toPersistenceDictionary() -> [String: Any] {
    [
      "version": 1,
      "platform": platform.rawValue,
      "explicitFilterPolicy": explicitFilterPolicy,
      "explicitHeartbeatInterval": explicitHeartbeatInterval,
      "values": values.mapValues { $0.toAny() },
    ]
  }

  public static func fromPersistenceDictionary(_ dict: [String: Any]) -> NormalizedConfig? {
    guard let platformRaw = dict["platform"] as? String,
      let platform = ConfigPlatform(rawValue: platformRaw),
      let rawValues = dict["values"] as? [String: Any]
    else { return nil }
    let explicitFilter = dict["explicitFilterPolicy"] as? Bool ?? false
    let explicitHeartbeat = dict["explicitHeartbeatInterval"] as? Bool ?? false
    return NormalizedConfig(
      platform: platform,
      values: RuntimePayload.fromDictionary(rawValues),
      explicitFilterPolicy: explicitFilter,
      explicitHeartbeatInterval: explicitHeartbeat
    )
  }

  private func insert(value: Any, at parts: [String], into dict: inout [String: Any]) {
    guard let head = parts.first else { return }
    if parts.count == 1 {
      dict[head] = value
      return
    }
    var child = dict[head] as? [String: Any] ?? [:]
    insert(value: value, at: Array(parts.dropFirst()), into: &child)
    dict[head] = child
  }
}

public struct ConfigCommitResult: Sendable, Equatable {
  public let previous: NormalizedConfig
  public let current: NormalizedConfig
  public let changedKeys: Set<String>
  public let warnings: [String]
}

public enum ConfigNormalizer {
  private static let v5Groups: Set<String> = [
    "geolocation", "activity", "http", "persistence", "app", "logger", "authorization",
  ]

  /// Maps legacy v4 flat keys to canonical v5 dotted paths.
  private static let v4ToV5: [String: String] = [
    // geolocation
    "desiredAccuracy": "geolocation.desiredAccuracy",
    "distanceFilter": "geolocation.distanceFilter",
    "stationaryRadius": "geolocation.stationaryRadius",
    "locationUpdateInterval": "geolocation.locationUpdateInterval",
    "fastestLocationUpdateInterval": "geolocation.fastestLocationUpdateInterval",
    "deferTime": "geolocation.deferTime",
    "elasticityMultiplier": "geolocation.elasticityMultiplier",
    "disableElasticity": "geolocation.disableElasticity",
    "useSignificantChangesOnly": "geolocation.useSignificantChangesOnly",
    "pausesLocationUpdatesAutomatically": "geolocation.pausesLocationUpdatesAutomatically",
    "locationTimeout": "geolocation.locationTimeout",
    "geofenceProximityRadius": "geolocation.geofenceProximityRadius",
    "geofenceInitialTriggerEntry": "geolocation.geofenceInitialTriggerEntry",
    "geofenceModeHighAccuracy": "geolocation.geofenceModeHighAccuracy",
    "stopAfterElapsedMinutes": "geolocation.stopAfterElapsedMinutes",
    "disableProviderChangeRecord": "geolocation.disableProviderChangeRecord",
    // geolocation.filter
    "trackingAccuracyThreshold": "geolocation.filter.trackingAccuracyThreshold",
    "maxImpliedSpeed": "geolocation.filter.maxImpliedSpeed",
    "burstWindow": "geolocation.filter.burstWindow",
    "maxBurstDistance": "geolocation.filter.maxBurstDistance",
    "rollingWindow": "geolocation.filter.rollingWindow",
    "odometerAccuracyThreshold": "geolocation.filter.odometerAccuracyThreshold",
    "odometerUseKalmanFilter": "geolocation.filter.odometerUseKalmanFilter",
    "odometerPolicy": "geolocation.filter.odometerPolicy",
    "kalmanProfile": "geolocation.filter.kalmanProfile",
    "filterDebug": "geolocation.filter.filterDebug",
    // activity
    "stopTimeout": "activity.stopTimeout",
    "stopDetectionDelay": "activity.stopDetectionDelay",
    "motionTriggerDelay": "activity.motionTriggerDelay",
    "disableStopDetection": "activity.disableStopDetection",
    "stopOnStationary": "activity.stopOnStationary",
    "triggerActivities": "activity.triggerActivities",
    "minimumActivityRecognitionConfidence": "activity.minimumActivityRecognitionConfidence",
    // http
    "url": "http.url",
    "method": "http.method",
    "autoSync": "http.autoSync",
    "autoSyncThreshold": "http.autoSyncThreshold",
    "batchSync": "http.batchSync",
    "maxBatchSize": "http.maxBatchSize",
    "httpRootProperty": "http.httpRootProperty",
    "httpTimeout": "http.timeout",
    "timeout": "http.timeout",
    "headers": "http.headers",
    "params": "http.params",
    "disableAutoSyncOnCellular": "http.disableAutoSyncOnCellular",
    // persistence
    "persistMode": "persistence.persistMode",
    "maxDaysToPersist": "persistence.maxDaysToPersist",
    "maxRecordsToPersist": "persistence.maxRecordsToPersist",
    "locationsOrderDirection": "persistence.locationsOrderDirection",
    "locationTemplate": "persistence.locationTemplate",
    "geofenceTemplate": "persistence.geofenceTemplate",
    "extras": "persistence.extras",
    "timestampFormat": "persistence.timestampFormat",
    // app
    "stopOnTerminate": "app.stopOnTerminate",
    "startOnBoot": "app.startOnBoot",
    "enableHeadless": "app.enableHeadless",
    "heartbeatInterval": "app.heartbeatInterval",
    "preventSuspend": "app.preventSuspend",
    "schedule": "app.schedule",
    "scheduleUseAlarmManager": "app.scheduleUseAlarmManager",
    "notification": "app.notification",
    // logger
    "logLevel": "logger.logLevel",
    "logMaxDays": "logger.logMaxDays",
    "debug": "logger.debug",
    // authorization
    "strategy": "authorization.strategy",
    "accessToken": "authorization.accessToken",
    "refreshToken": "authorization.refreshToken",
    "refreshUrl": "authorization.refreshUrl",
    "refreshPayload": "authorization.refreshPayload",
    "refreshHeaders": "authorization.refreshHeaders",
    "expires": "authorization.expires",
  ]

  public static func defaults(platform: ConfigPlatform) -> NormalizedConfig {
    let values: [String: RuntimePayload] = [
      // geolocation
      "geolocation.desiredAccuracy": .int(10),
      "geolocation.distanceFilter": .int(10),
      "geolocation.stationaryRadius": .int(25),
      "geolocation.locationUpdateInterval": .int(1000),
      "geolocation.fastestLocationUpdateInterval": .int(-1),
      "geolocation.deferTime": .int(0),
      "geolocation.elasticityMultiplier": .int(1),
      "geolocation.disableElasticity": .bool(false),
      "geolocation.useSignificantChangesOnly": .bool(false),
      "geolocation.pausesLocationUpdatesAutomatically": .bool(true),
      "geolocation.locationTimeout": .int(60),
      "geolocation.geofenceProximityRadius": .int(platform == .ios ? 2000 : 1000),
      "geolocation.geofenceInitialTriggerEntry": .bool(true),
      "geolocation.geofenceModeHighAccuracy": .bool(false),
      "geolocation.stopAfterElapsedMinutes": .int(0),
      "geolocation.disableProviderChangeRecord": .bool(false),
      // geolocation.filter
      "geolocation.filter.policy": .string("Conservative"),
      "geolocation.filter.trackingAccuracyThreshold": .int(100),
      "geolocation.filter.maxImpliedSpeed": .int(60),
      "geolocation.filter.burstWindow": .int(10),
      "geolocation.filter.maxBurstDistance": .int(300),
      "geolocation.filter.rollingWindow": .int(5),
      "geolocation.filter.odometerAccuracyThreshold": .int(20),
      "geolocation.filter.odometerUseKalmanFilter": .bool(true),
      "geolocation.filter.odometerPolicy": .string("Adjust"),
      "geolocation.filter.kalmanProfile": .string("Default"),
      "geolocation.filter.filterDebug": .bool(false),
      // activity
      "activity.stopTimeout": .int(5),
      "activity.stopDetectionDelay": .int(0),
      "activity.motionTriggerDelay": .int(0),
      "activity.disableStopDetection": .bool(false),
      "activity.stopOnStationary": .bool(false),
      "activity.triggerActivities": .string("in_vehicle,on_bicycle,on_foot,running,walking"),
      "activity.minimumActivityRecognitionConfidence": .int(75),
      // http
      "http.url": .string(""),
      "http.method": .string("POST"),
      "http.autoSync": .bool(true),
      "http.autoSyncThreshold": .int(0),
      "http.batchSync": .bool(false),
      "http.maxBatchSize": .int(-1),
      "http.httpRootProperty": .string("location"),
      "http.timeout": .int(60000),
      "http.headers": .object([:]),
      "http.params": .object([:]),
      "http.disableAutoSyncOnCellular": .bool(false),
      // persistence
      "persistence.persistMode": .string("All"),
      "persistence.maxDaysToPersist": .int(1),
      "persistence.maxRecordsToPersist": .int(-1),
      "persistence.locationsOrderDirection": .string("ASC"),
      "persistence.locationTemplate": .string(""),
      "persistence.geofenceTemplate": .string(""),
      "persistence.extras": .object([:]),
      "persistence.timestampFormat": .string("iso"),
      // app
      "app.stopOnTerminate": .bool(true),
      "app.startOnBoot": .bool(false),
      "app.enableHeadless": .bool(false),
      "app.heartbeatInterval": .int(-1),
      "app.preventSuspend": .bool(false),
      "app.schedule": .array([]),
      "app.scheduleUseAlarmManager": .bool(false),
      // logger
      "logger.logLevel": .string("Off"),
      "logger.logMaxDays": .int(3),
      "logger.debug": .bool(false),
      // authorization (refreshHeaders is absent by default: no key)
      "authorization.strategy": .string("JWT"),
      "authorization.accessToken": .string(""),
      "authorization.refreshToken": .string(""),
      "authorization.refreshUrl": .string(""),
      "authorization.refreshPayload": .object([:]),
      "authorization.expires": .int(-1),
    ]
    return NormalizedConfig(platform: platform, values: values)
  }

  public static func commit(
    current: NormalizedConfig,
    incoming: [String: RuntimePayload],
    reset: Bool,
    platform: ConfigPlatform
  ) -> ConfigCommitResult {
    let base = reset ? defaults(platform: platform) : current
    var merged = base.values
    var explicitFilterPolicy = reset ? false : current.explicitFilterPolicy
    var explicitHeartbeat = reset ? false : current.explicitHeartbeatInterval
    var warnings: [String] = []

    // 1. Collect v5 compound entries first
    var v5Entries: [String: RuntimePayload] = [:]
    for (key, value) in incoming {
      if key == "reset" { continue }
      if v5Groups.contains(key), case .object(let groupDict) = value {
        flattenGroup(prefix: key, dict: groupDict, into: &v5Entries)
      }
    }

    // 2. Collect legacy v4 flat entries in deterministic order; detect conflicts with v5
    var v4Entries: [String: RuntimePayload] = [:]
    for key in incoming.keys.sorted() {
      let value = incoming[key]!
      if key == "reset" || v5Groups.contains(key) { continue }
      if let canonical = v4ToV5[key] {
        if v5Entries[canonical] != nil {
          warnings.append(
            "Conflict for '\(canonical)': both v5 and legacy v4 key '\(key)' provided; using v5 value")
        } else {
          v4Entries[canonical] = value
        }
      }
    }

    // 3. Apply v4 then v5 (so v5 always wins)
    let combined = v4Entries.merging(v5Entries) { _, v5 in v5 }
    for (path, rawValue) in combined {
      if path == "geolocation.filter.policy" {
        explicitFilterPolicy = true
      }
      if path == "app.heartbeatInterval" {
        explicitHeartbeat = true
      }
      if path == "authorization.refreshHeaders", stringMapOrNil(rawValue) == nil {
        merged.removeValue(forKey: path)
      } else if let sanitized = sanitize(
        path: path, value: rawValue, defaults: defaults(platform: platform).values)
      {
        merged[path] = sanitized
      }
    }

    // 4. Apply coupled defaults and platform invariants
    if case .bool(false) = merged["geolocation.pausesLocationUpdatesAutomatically"] {
      merged["activity.disableStopDetection"] = .bool(true)
      merged["app.preventSuspend"] = .bool(false)
    }

    if !explicitHeartbeat {
      if platform == .ios, case .bool(true) = merged["app.preventSuspend"] {
        merged["app.heartbeatInterval"] = .int(60)
      } else {
        merged["app.heartbeatInterval"] = .int(-1)
      }
    }

    if !explicitFilterPolicy {
      let isBelowHigh: Bool
      switch merged["geolocation.desiredAccuracy"] {
      case .int(let v): isBelowHigh = v > 10
      case .double(let d): isBelowHigh = d > 10.0
      case .string(let s):
        let lower = s.lowercased()
        isBelowHigh = lower == "medium" || lower == "low" || lower == "lowest"
      default:
        isBelowHigh = false
      }
      merged["geolocation.filter.policy"] = .string(isBelowHigh ? "PassThrough" : "Conservative")
    }

    let next = NormalizedConfig(
      platform: platform,
      values: merged,
      explicitFilterPolicy: explicitFilterPolicy,
      explicitHeartbeatInterval: explicitHeartbeat
    )

    // 5. Compute diff against previous config
    var changedKeys: Set<String> = []
    let allKeys = Set(current.values.keys).union(next.values.keys)
    for key in allKeys {
      if !payloadsEqual(current.values[key], next.values[key]) {
        changedKeys.insert(key)
      }
    }

    return ConfigCommitResult(
      previous: current,
      current: next,
      changedKeys: changedKeys,
      warnings: warnings
    )
  }

  private static func flattenGroup(
    prefix: String,
    dict: [String: RuntimePayload],
    into out: inout [String: RuntimePayload]
  ) {
    for (key, value) in dict {
      let path = "\(prefix).\(key)"
      if path == "geolocation.filter", case .object(let nested) = value {
        flattenGroup(prefix: path, dict: nested, into: &out)
      } else if path == "http.httpTimeout" {
        out["http.timeout"] = value
      } else {
        out[path] = value
      }
    }
  }

  private static func sanitize(
    path: String,
    value: RuntimePayload,
    defaults: [String: RuntimePayload]
  ) -> RuntimePayload? {
    switch path {
    case "http.timeout":
      if let n = intValue(value), n > 0 { return .int(n) }
      return defaults["http.timeout"]
    case "persistence.maxDaysToPersist":
      if let n = intValue(value) { return .int(n) }
      return defaults["persistence.maxDaysToPersist"]
    case "persistence.maxRecordsToPersist":
      if let n = intValue(value) { return .int(n) }
      return defaults["persistence.maxRecordsToPersist"]
    case "persistence.persistMode":
      if case .string(let s) = value, PersistMode(rawValue: s) != nil { return .string(s) }
      return defaults["persistence.persistMode"]
    case "http.method":
      if case .string(let s) = value, ["POST", "PUT"].contains(s.uppercased()) { return .string(s.uppercased()) }
      return defaults["http.method"]
    case "persistence.locationsOrderDirection":
      if case .string(let s) = value, let order = SortOrder(rawValue: s.uppercased()) {
        return .string(order.rawValue)
      }
      return defaults["persistence.locationsOrderDirection"]
    case "persistence.timestampFormat":
      if case .string(let s) = value {
        let lower = s.lowercased()
        if lower == "iso" || lower == "epoch" { return .string(lower) }
      }
      return defaults["persistence.timestampFormat"]
    case "logger.logLevel":
      return .string(LoggerSettings.levelName(from: value) ?? "Off")
    case "logger.logMaxDays":
      return .int(LoggerSettings.maxDays(from: value) ?? LoggerSettings.defaultMaxDays)
    case "authorization.strategy":
      if case .string(let s) = value, ["JWT", "SAS"].contains(s.uppercased()) { return .string(s.uppercased()) }
      return defaults["authorization.strategy"]
    case "authorization.accessToken", "authorization.refreshToken", "authorization.refreshUrl":
      if case .string = value { return value }
      return .string("")
    case "authorization.refreshPayload":
      return stringMapOrNil(value) ?? .object([:])
    case "authorization.refreshHeaders":
      return stringMapOrNil(value)
    case "authorization.expires":
      if let n = unixSecondsValue(value) { return .int(n) }
      return defaults["authorization.expires"]
    default:
      return value
    }
  }

  /// An object reduced to its string-valued entries, or nil when `value` is not an object.
  private static func stringMapOrNil(_ value: RuntimePayload) -> RuntimePayload? {
    guard case .object(let dict) = value else { return nil }
    return .object(dict.filter { if case .string = $0.value { return true } else { return false } })
  }

  /// Whole Unix seconds from a finite number (a fraction is cut off); nil for anything else.
  private static func unixSecondsValue(_ value: RuntimePayload) -> Int? {
    switch value {
    case .int(let i): return i
    case .double(let d): return d.isFinite && abs(d) < 9.0e15 ? Int(d) : nil
    default: return nil
    }
  }

  private static func intValue(_ payload: RuntimePayload) -> Int? {
    switch payload {
    case .int(let i): return i
    case .double(let d):
      guard d.isFinite, floor(d) == d, d >= Double(Int.min), d < Double(Int.max) else { return nil }
      return Int(d)
    default: return nil
    }
  }

  private static func payloadsEqual(_ a: RuntimePayload?, _ b: RuntimePayload?) -> Bool {
    switch (a, b) {
    case (.int(let ai), .double(let bd)): return Double(ai) == bd
    case (.double(let ad), .int(let bi)): return ad == Double(bi)
    default: return a == b
    }
  }
}
