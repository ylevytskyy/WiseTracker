import Foundation

/// Typed accuracy enum converted immediately at the native boundary so plugin values
/// (e.g. `100` = Low in Core Location terms) can never collide with Android `Priority` integers
/// (where `PRIORITY_HIGH_ACCURACY == 100`).
public enum DesiredAccuracy: String, Sendable, Equatable, CaseIterable {
  case navigation
  case high
  case medium
  case low
  case veryLow
  case lowest

  /// Lower rank = finer accuracy.
  public var rank: Int {
    switch self {
    case .navigation: return 0
    case .high: return 1
    case .medium: return 2
    case .low: return 3
    case .veryLow: return 4
    case .lowest: return 5
    }
  }

  public static func finest(_ a: DesiredAccuracy, _ b: DesiredAccuracy) -> DesiredAccuracy {
    a.rank <= b.rank ? a : b
  }

  public static func fromPluginValue(_ value: RuntimePayload?) -> DesiredAccuracy {
    guard let value else { return .high }
    switch value {
    case .int(let n):
      return fromNumeric(Double(n))
    case .double(let d):
      guard d.isFinite else { return .high }
      return fromNumeric(d)
    case .string(let s):
      return fromString(s)
    default:
      return .high
    }
  }

  public static func fromNumeric(_ value: Double) -> DesiredAccuracy {
    if value <= -2.0 { return .navigation }
    if value <= 0.0 { return .high }
    if value <= 10.0 { return .medium }
    if value <= 100.0 { return .low }
    if value <= 1000.0 { return .veryLow }
    return .lowest
  }

  public static func fromString(_ raw: String) -> DesiredAccuracy {
    switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
    case "navigation": return .navigation
    case "high": return .high
    case "medium": return .medium
    case "low": return .low
    case "verylow", "very_low": return .veryLow
    case "lowest": return .lowest
    default: return .high
    }
  }
}

public enum LocationErrorCode: Int, Error, Sendable, Equatable {
  case locationUnknown = 0
  case permissionDenied = 1
  case networkError = 2
  case timeout = 408
  case locationServicesDisabled = 499
}

public struct LocationStreamSettings: Sendable, Equatable {
  public var accuracy: DesiredAccuracy
  public var distanceFilterMeters: Double
  public var intervalMs: Int64?
  public var fastestIntervalMs: Int64
  public var deferTimeMs: Int64
  public var allowsBackgroundUpdates: Bool
  public var allowIdenticalLocations: Bool
  public var enforceClientIntervalThrottle: Bool

  public init(
    accuracy: DesiredAccuracy = .high,
    distanceFilterMeters: Double = 0,
    intervalMs: Int64? = nil,
    fastestIntervalMs: Int64 = -1,
    deferTimeMs: Int64 = 0,
    allowsBackgroundUpdates: Bool = false,
    allowIdenticalLocations: Bool = false,
    enforceClientIntervalThrottle: Bool = true
  ) {
    self.accuracy = accuracy
    self.distanceFilterMeters = max(0, distanceFilterMeters.isFinite ? distanceFilterMeters : 0)
    self.intervalMs = intervalMs.map { max(0, $0) }
    self.fastestIntervalMs = fastestIntervalMs
    self.deferTimeMs = max(0, deferTimeMs)
    self.allowsBackgroundUpdates = allowsBackgroundUpdates
    self.allowIdenticalLocations = allowIdenticalLocations
    self.enforceClientIntervalThrottle = enforceClientIntervalThrottle
  }
}

public struct MergedStreamSettings: Sendable, Equatable {
  public var accuracy: DesiredAccuracy
  public var distanceFilterMeters: Double
  public var intervalMs: Int64
  public var fastestIntervalMs: Int64
  public var deferTimeMs: Int64
  public var allowsBackgroundUpdates: Bool

  public init(
    accuracy: DesiredAccuracy,
    distanceFilterMeters: Double,
    intervalMs: Int64,
    fastestIntervalMs: Int64,
    deferTimeMs: Int64,
    allowsBackgroundUpdates: Bool
  ) {
    self.accuracy = accuracy
    self.distanceFilterMeters = distanceFilterMeters
    self.intervalMs = intervalMs
    self.fastestIntervalMs = fastestIntervalMs
    self.deferTimeMs = deferTimeMs
    self.allowsBackgroundUpdates = allowsBackgroundUpdates
  }

  public static func merge(_ list: [LocationStreamSettings]) -> MergedStreamSettings? {
    guard let first = list.first else { return nil }
    var accuracy = first.accuracy
    var minDistance = first.distanceFilterMeters
    var minInterval: Int64? = first.intervalMs
    var minFastest: Int64? = first.fastestIntervalMs > 0 ? first.fastestIntervalMs : nil
    var minDefer = first.deferTimeMs
    var background = first.allowsBackgroundUpdates

    for item in list.dropFirst() {
      accuracy = DesiredAccuracy.finest(accuracy, item.accuracy)
      minDistance = min(minDistance, item.distanceFilterMeters)
      if let iv = item.intervalMs {
        minInterval = minInterval.map { min($0, iv) } ?? iv
      }
      if item.fastestIntervalMs > 0 {
        minFastest = minFastest.map { min($0, item.fastestIntervalMs) } ?? item.fastestIntervalMs
      }
      minDefer = min(minDefer, item.deferTimeMs)
      background = background || item.allowsBackgroundUpdates
    }

    let effectiveInterval = max(Int64(1), minInterval ?? 1000)
    let effectiveFastest: Int64
    if let f = minFastest {
      effectiveFastest = min(f, effectiveInterval)
    } else {
      effectiveFastest = -1
    }

    return MergedStreamSettings(
      accuracy: accuracy,
      distanceFilterMeters: max(0, minDistance),
      intervalMs: effectiveInterval,
      fastestIntervalMs: effectiveFastest,
      deferTimeMs: max(0, minDefer),
      allowsBackgroundUpdates: background
    )
  }
}

public struct LocationFix: Sendable, Equatable {
  public var uuid: String
  public var latitude: Double
  public var longitude: Double
  public var accuracy: Double
  public var altitude: Double?
  public var altitudeAccuracy: Double?
  public var speed: Double?
  public var speedAccuracy: Double?
  public var heading: Double?
  public var headingAccuracy: Double?
  public var timestampMs: Int64
  public var elapsedRealtimeMs: Int64
  public var isMock: Bool
  public var isMoving: Bool
  public var odometer: Double
  public var odometerError: Double
  public var sample: Bool
  public var extras: [String: RuntimePayload]

  public init(
    uuid: String = UUID().uuidString,
    latitude: Double,
    longitude: Double,
    accuracy: Double,
    altitude: Double? = nil,
    altitudeAccuracy: Double? = nil,
    speed: Double? = nil,
    speedAccuracy: Double? = nil,
    heading: Double? = nil,
    headingAccuracy: Double? = nil,
    timestampMs: Int64,
    elapsedRealtimeMs: Int64,
    isMock: Bool = false,
    isMoving: Bool = false,
    odometer: Double = 0,
    odometerError: Double = 0,
    sample: Bool = false,
    extras: [String: RuntimePayload] = [:]
  ) {
    self.uuid = uuid
    self.latitude = latitude
    self.longitude = longitude
    self.accuracy = accuracy
    self.altitude = altitude
    self.altitudeAccuracy = altitudeAccuracy
    self.speed = speed
    self.speedAccuracy = speedAccuracy
    self.heading = heading
    self.headingAccuracy = headingAccuracy
    self.timestampMs = timestampMs
    self.elapsedRealtimeMs = elapsedRealtimeMs
    self.isMock = isMock
    self.isMoving = isMoving
    self.odometer = odometer
    self.odometerError = odometerError
    self.sample = sample
    self.extras = extras
  }

  public var isValid: Bool {
    latitude.isFinite && longitude.isFinite
      && latitude >= -90.0 && latitude <= 90.0
      && longitude >= -180.0 && longitude <= 180.0
      && accuracy.isFinite && accuracy >= 0.0
  }

  /// Duplicate comparison per spec §4.1 / Phase 3 §3.2: compares timestamp, coordinates,
  /// accuracy, speed, and heading so a new fix at the same coordinates is kept.
  public func isIdentical(to other: LocationFix) -> Bool {
    timestampMs == other.timestampMs
      && latitude == other.latitude
      && longitude == other.longitude
      && accuracy == other.accuracy
      && speed == other.speed
      && heading == other.heading
  }

  public func toRecordPayload(nowElapsedMs: Int64? = nil) -> RuntimePayload {
    var coords: [String: RuntimePayload] = [
      "latitude": .double(latitude),
      "longitude": .double(longitude),
      "accuracy": .double(accuracy),
    ]
    if let altitude { coords["altitude"] = .double(altitude) }
    if let altitudeAccuracy { coords["altitude_accuracy"] = .double(altitudeAccuracy) }
    if let speed { coords["speed"] = .double(speed) }
    if let speedAccuracy { coords["speed_accuracy"] = .double(speedAccuracy) }
    if let heading { coords["heading"] = .double(heading) }
    if let headingAccuracy { coords["heading_accuracy"] = .double(headingAccuracy) }

    let ageSec: Double
    if let now = nowElapsedMs {
      ageSec = max(0.0, Double(now - elapsedRealtimeMs) / 1000.0)
    } else {
      ageSec = 0.0
    }

    var dict: [String: RuntimePayload] = [
      "uuid": .string(uuid),
      "timestamp": .string(Self.formatIso8601(timestampMs)),
      "age": .double(ageSec),
      "is_moving": .bool(isMoving),
      "odometer": .double(odometer),
      "odometer_error": .double(odometerError),
      "sample": .bool(sample),
      "mock": .bool(isMock),
      "coords": .object(coords),
      "extras": .object(extras),
    ]
    dict["elapsed_realtime_ms"] = .int(Int(elapsedRealtimeMs))
    return .object(dict)
  }

  private static func formatIso8601(_ epochMs: Int64) -> String {
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    return formatter.string(from: Date(timeIntervalSince1970: Double(epochMs) / 1000.0))
  }
}

@MainActor
public protocol LocationProviderPort: AnyObject {
  var hasForegroundPermission: Bool { get }
  var isApproximateOnly: Bool { get }
  func startOrUpdateStream(_ settings: MergedStreamSettings)
  func stopStream()
}

public struct LocationLease: Sendable, Equatable {
  public let leaseId: String
  public let owner: String

  public init(leaseId: String, owner: String) {
    self.leaseId = leaseId
    self.owner = owner
  }
}

/// Lease-based location multiplexer. Shares one native provider across continuous tracking,
/// transition fixes, `getCurrentPosition`, and `watchPosition`:
/// - Always requests the finest active accuracy, smallest distance filter, and smallest deferTime.
/// - Re-issues native requests only when merged settings actually change.
/// - Stopping one client never stops another.
/// - Processes every delivered fix in order and applies per-client duplicate & interval rules.
@MainActor
public final class LocationHub {
  private final class ClientEntry {
    let lease: LocationLease
    var settings: LocationStreamSettings
    let onLocation: (LocationFix) -> Void
    let onError: (LocationErrorCode) -> Void
    var lastDeliveredFix: LocationFix?

    init(
      lease: LocationLease,
      settings: LocationStreamSettings,
      onLocation: @escaping (LocationFix) -> Void,
      onError: @escaping (LocationErrorCode) -> Void
    ) {
      self.lease = lease
      self.settings = settings
      self.onLocation = onLocation
      self.onError = onError
    }
  }

  private let provider: LocationProviderPort
  private var clients: [String: ClientEntry] = [:]
  private var clientOrder: [String] = []
  private var currentMerged: MergedStreamSettings?
  public private(set) var freshestFix: LocationFix?

  public init(provider: LocationProviderPort) {
    self.provider = provider
  }

  public var hasForegroundPermission: Bool { provider.hasForegroundPermission }
  public var isApproximateOnly: Bool { provider.isApproximateOnly }
  public var activeLeaseCount: Int { clients.count }
  public var activeMergedSettings: MergedStreamSettings? { currentMerged }

  @discardableResult
  public func acquire(
    owner: String,
    settings: LocationStreamSettings,
    onLocation: @escaping (LocationFix) -> Void,
    onError: @escaping (LocationErrorCode) -> Void
  ) -> LocationLease {
    let lease = LocationLease(leaseId: UUID().uuidString, owner: owner)
    let entry = ClientEntry(lease: lease, settings: settings, onLocation: onLocation, onError: onError)
    clients[lease.leaseId] = entry
    clientOrder.append(lease.leaseId)
    reconcileProvider()
    return lease
  }

  public func update(_ leaseId: String, settings: LocationStreamSettings) {
    guard let entry = clients[leaseId] else { return }
    entry.settings = settings
    reconcileProvider()
  }

  public func release(_ leaseId: String) {
    guard clients.removeValue(forKey: leaseId) != nil else { return }
    clientOrder.removeAll { $0 == leaseId }
    reconcileProvider()
  }

  /// Processes every fix in `fixes` in order, updating cache and dispatching per-client rules.
  public func deliverLocations(_ fixes: [LocationFix]) {
    for fix in fixes {
      guard fix.isValid else { continue }
      if let current = freshestFix {
        if fix.elapsedRealtimeMs >= current.elapsedRealtimeMs {
          freshestFix = fix
        }
      } else {
        freshestFix = fix
      }

      let snapshotIds = clientOrder
      for leaseId in snapshotIds {
        guard let entry = clients[leaseId] else { continue }
        if let last = entry.lastDeliveredFix {
          if !entry.settings.allowIdenticalLocations && fix.isIdentical(to: last) {
            continue
          }
          if entry.settings.distanceFilterMeters > 0 {
            let moved = LocationDistance.meters(
              lat1: last.latitude, lon1: last.longitude,
              lat2: fix.latitude, lon2: fix.longitude
            )
            if moved < entry.settings.distanceFilterMeters {
              continue
            }
          }
          if entry.settings.enforceClientIntervalThrottle,
            entry.settings.distanceFilterMeters == 0,
            let intervalMs = entry.settings.intervalMs,
            intervalMs > 0,
            fix.elapsedRealtimeMs - last.elapsedRealtimeMs < intervalMs
          {
            continue
          }
        }
        entry.lastDeliveredFix = fix
        entry.onLocation(fix)
      }
    }
  }

  public func deliverError(_ code: LocationErrorCode) {
    let snapshotIds = clientOrder
    for leaseId in snapshotIds {
      guard let entry = clients[leaseId] else { continue }
      entry.onError(code)
    }
  }

  private func reconcileProvider() {
    let allSettings = clientOrder.compactMap { clients[$0]?.settings }
    guard let next = MergedStreamSettings.merge(allSettings) else {
      if currentMerged != nil {
        currentMerged = nil
        provider.stopStream()
      }
      return
    }
    if next != currentMerged {
      currentMerged = next
      provider.startOrUpdateStream(next)
    }
  }
}

// MARK: - Distance helper (Haversine)

public enum LocationDistance {
  private static let earthRadiusMeters = 6_371_000.0

  public static func meters(lat1: Double, lon1: Double, lat2: Double, lon2: Double) -> Double {
    let dLat = (lat2 - lat1) * .pi / 180.0
    let dLon = (lon2 - lon1) * .pi / 180.0
    let rLat1 = lat1 * .pi / 180.0
    let rLat2 = lat2 * .pi / 180.0
    let sinLat = sin(dLat / 2.0)
    let sinLon = sin(dLon / 2.0)
    let a = sinLat * sinLat + cos(rLat1) * cos(rLat2) * sinLon * sinLon
    let c = 2.0 * atan2(sqrt(min(1.0, a)), sqrt(max(0.0, 1.0 - a)))
    return earthRadiusMeters * c
  }
}

// MARK: - Slice 3.2: Timer, Store Port, and Request Options

public struct WallFallbackClock: ProtectedClock, Sendable {
  public init() {}
  public func nowMs() -> Int64 {
    Int64(ProcessInfo.processInfo.systemUptime * 1000.0)
  }
}

public final class CancellableTimer: @unchecked Sendable {
  private let cancelBlock: () -> Void
  private var cancelled = false

  public init(_ cancelBlock: @escaping () -> Void) {
    self.cancelBlock = cancelBlock
  }

  public func cancel() {
    guard !cancelled else { return }
    cancelled = true
    cancelBlock()
  }
}

@MainActor
public protocol LocationTimerScheduler: AnyObject {
  func schedule(delayMs: Int64, block: @escaping @MainActor () -> Void) -> CancellableTimer
}

@MainActor
public final class DefaultLocationTimerScheduler: LocationTimerScheduler {
  public init() {}

  public func schedule(delayMs: Int64, block: @escaping @MainActor () -> Void) -> CancellableTimer {
    let clamped = max(Int64(0), delayMs)
    let workItem = DispatchWorkItem {
      MainActor.assumeIsolated {
        block()
      }
    }
    DispatchQueue.main.asyncAfter(
      deadline: .now() + .milliseconds(Int(min(clamped, Int64(Int.max)))),
      execute: workItem
    )
    return CancellableTimer { workItem.cancel() }
  }
}

public protocol TrackingLocationStorePort: AnyObject {
  func insertLocation(
    _ input: LocationRecordInput,
    enabled: Bool,
    config: NormalizedConfig,
    nowMs: Int64
  ) throws -> InsertLocationResult

  func insertLocationWithOdometerState(
    _ input: LocationRecordInput,
    odometerStateJson: String?,
    enabled: Bool,
    config: NormalizedConfig,
    nowMs: Int64
  ) throws -> InsertLocationResult

  func saveOdometerState(stateJson: String, updatedAtMs: Int64) throws
  func loadOdometerState() throws -> OdometerSnapshot?
}

public extension TrackingLocationStorePort {
  func insertLocationWithOdometerState(
    _ input: LocationRecordInput,
    odometerStateJson: String?,
    enabled: Bool,
    config: NormalizedConfig,
    nowMs: Int64
  ) throws -> InsertLocationResult {
    if let odoJson = odometerStateJson {
      try saveOdometerState(stateJson: odoJson, updatedAtMs: nowMs)
    }
    return try insertLocation(input, enabled: enabled, config: config, nowMs: nowMs)
  }

  func saveOdometerState(stateJson: String, updatedAtMs: Int64) throws {}
  func loadOdometerState() throws -> OdometerSnapshot? { nil }
}

public struct CurrentPositionOptions: Sendable, Equatable {
  public let samples: Int
  public let explicitDesiredAccuracy: Double?
  public let timeoutSeconds: Double
  public let maximumAgeMs: Int64
  public let persist: Bool?
  public let extras: [String: RuntimePayload]

  public static func parse(
    _ raw: [String: RuntimePayload],
    config: NormalizedConfig
  ) -> CurrentPositionOptions {
    let rawSamples = Self.intValue(raw["samples"]) ?? 3
    let samples = max(1, rawSamples)

    let explicitAcc = Self.doubleValue(raw["desiredAccuracy"])

    let defaultTimeout = Self.doubleValue(config.value(at: "geolocation.locationTimeout")) ?? 60.0
    let rawTimeout = Self.doubleValue(raw["timeout"]) ?? defaultTimeout
    let timeoutSeconds = max(1.0, rawTimeout.isFinite ? rawTimeout : 60.0)

    let rawMaxAge = Self.int64Value(raw["maximumAge"]) ?? 0
    let maximumAgeMs = max(Int64(0), rawMaxAge)

    let persist: Bool?
    if case .bool(let b) = raw["persist"] {
      persist = b
    } else {
      persist = nil
    }

    let extras: [String: RuntimePayload]
    if case .object(let dict) = raw["extras"] {
      extras = dict
    } else {
      extras = [:]
    }

    return CurrentPositionOptions(
      samples: samples,
      explicitDesiredAccuracy: explicitAcc,
      timeoutSeconds: timeoutSeconds,
      maximumAgeMs: maximumAgeMs,
      persist: persist,
      extras: extras
    )
  }

  public func effectiveTargetAccuracy(config: NormalizedConfig) -> Double {
    if let explicitDesiredAccuracy {
      return explicitDesiredAccuracy
    }
    return Self.doubleValue(config.value(at: "geolocation.stationaryRadius")) ?? 25.0
  }

  static func doubleValue(_ payload: RuntimePayload?) -> Double? {
    guard let payload else { return nil }
    switch payload {
    case .double(let d): return d.isFinite ? d : nil
    case .int(let i): return Double(i)
    default: return nil
    }
  }

  static func intValue(_ payload: RuntimePayload?) -> Int? {
    guard let payload else { return nil }
    switch payload {
    case .int(let i): return i
    case .double(let d): return d.isFinite ? Int(d) : nil
    default: return nil
    }
  }

  static func int64Value(_ payload: RuntimePayload?) -> Int64? {
    guard let payload else { return nil }
    switch payload {
    case .int(let i): return Int64(i)
    case .double(let d): return d.isFinite ? Int64(d) : nil
    default: return nil
    }
  }
}

public struct WatchPositionOptionsParsed: Sendable, Equatable {
  public let intervalMs: Int64
  public let desiredAccuracy: DesiredAccuracy
  public let persist: Bool?
  public let timeoutMs: Int64
  public let extras: [String: RuntimePayload]

  public static func parse(_ raw: [String: RuntimePayload]) -> WatchPositionOptionsParsed {
    let rawInterval = CurrentPositionOptions.int64Value(raw["interval"]) ?? 1000
    let intervalMs = max(Int64(0), rawInterval)
    let accuracy = DesiredAccuracy.fromPluginValue(raw["desiredAccuracy"])
    let persist: Bool?
    if case .bool(let b) = raw["persist"] {
      persist = b
    } else {
      persist = nil
    }
    let rawTimeout = CurrentPositionOptions.int64Value(raw["timeout"]) ?? 60_000
    let timeoutMs = max(Int64(1000), rawTimeout)
    let extras: [String: RuntimePayload]
    if case .object(let dict) = raw["extras"] {
      extras = dict
    } else {
      extras = [:]
    }
    return WatchPositionOptionsParsed(
      intervalMs: intervalMs,
      desiredAccuracy: accuracy,
      persist: persist,
      timeoutMs: timeoutMs,
      extras: extras
    )
  }
}

public enum LocationJsonSerializer {
  public static func serialize(_ payload: RuntimePayload) -> String {
    guard
      let data = try? JSONSerialization.data(
        withJSONObject: payload.toAny(),
        options: [.sortedKeys]
      ),
      let text = String(data: data, encoding: .utf8)
    else {
      return "{}"
    }
    return text
  }
}
