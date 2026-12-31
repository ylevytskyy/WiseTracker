import Foundation

/// One shot high-accuracy fix on a hub lease, shared by the motion transition fixes and the geofence fresh fix (slice
/// 10.2c design section 1). One lease; keeps the best valid fix; `done` runs once: at the first fix with accuracy at or
/// below the target, or with the best fix at the timeout, or with the best fix on a hub error. Never logs a fix.
@MainActor
public final class SingleFixRequest {
  private let hub: LocationHub
  private var leaseId: String?
  private var timer: CancellableTimer?
  private var settled = false
  private var best: LocationFix?
  private var done: (@MainActor (LocationFix?) -> Void)?
  /// Wall-clock start; nil (no clock given) accepts fixes of any age.
  private let startedAtMs: Int64?

  /// True once `done` ran or the request was cancelled.
  public var isFinished: Bool { settled }

  /// The lease settings motion has always used: high accuracy, no distance filter, one update a second.
  public static func settings(allowsBackground: Bool) -> LocationStreamSettings {
    LocationStreamSettings(
      accuracy: .high,
      distanceFilterMeters: 0,
      intervalMs: 1000,
      fastestIntervalMs: -1,
      deferTimeMs: 0,
      allowsBackgroundUpdates: allowsBackground,
      allowIdenticalLocations: true,
      enforceClientIntervalThrottle: false
    )
  }

  @discardableResult
  public static func start(
    hub: LocationHub, owner: String, settings: LocationStreamSettings, timer: LocationTimerScheduler, timeoutMs: Int64,
    targetAccuracyM: Double,
    nowMs: (() -> Int64)? = nil,
    done: @escaping @MainActor (LocationFix?) -> Void
  ) -> SingleFixRequest {
    let request = SingleFixRequest(hub: hub, startedAtMs: nowMs?(), done: done)
    let lease = hub.acquire(
      owner: owner, settings: settings,
      onLocation: { fix in request.onLocation(fix, target: targetAccuracyM) },
      onError: { _ in request.finish(request.best) })
    let t = timer.schedule(delayMs: timeoutMs) { request.finish(request.best) }
    if request.settled {
      // Settled while the lease was being acquired: nothing was recorded yet, so release it here.
      hub.release(lease.leaseId)
      t.cancel()
    } else {
      request.leaseId = lease.leaseId
      request.timer = t
    }
    return request
  }

  private init(hub: LocationHub, startedAtMs: Int64?, done: @escaping @MainActor (LocationFix?) -> Void) {
    self.hub = hub
    self.startedAtMs = startedAtMs
    self.done = done
  }

  /// Releases the lease and the timer; `done` never runs. No effect after the request finished.
  public func cancel() {
    guard !settled else { return }
    settled = true
    done = nil
    release()
  }

  /// iOS hands a new request the last known location first, however old. A fix recorded before the request started
  /// (allowing for clock jitter) says nothing about where the phone is now: judging a walk against one kept the phone
  /// "inside" its stationary region for minutes while it walked away.
  public static let staleSlackMs: Int64 = 2_000

  private func onLocation(_ fix: LocationFix, target: Double) {
    guard !settled, fix.isValid else { return }
    if let startedAtMs, fix.timestampMs < startedAtMs - Self.staleSlackMs { return }
    if let prev = best {
      if fix.accuracy < prev.accuracy { best = fix }
    } else {
      best = fix
    }
    if fix.accuracy <= target { finish(fix) }
  }

  private func finish(_ fix: LocationFix?) {
    guard !settled else { return }
    settled = true
    release()
    let callback = done
    done = nil
    callback?(fix)
  }

  private func release() {
    timer?.cancel()
    timer = nil
    if let id = leaseId {
      leaseId = nil
      hub.release(id)
    }
  }
}

/// `FreshFixPort` over the location hub (slice 10.2c design section 1): one `SingleFixRequest` per call, the best fix
/// mapped to a `TFix`; no fix falls back to `fallback` (iOS: `manager.location`) when it is usable and at most two
/// minutes old, else nil. Never logs coordinates.
public final class HubFreshFixPort: FreshFixPort, @unchecked Sendable {
  public static let fallbackMaxAgeMs: Int64 = 120_000

  private let hub: LocationHub
  private let timer: LocationTimerScheduler
  private let owner: String
  private let timeoutMs: Int64
  private let targetAccuracyM: Double
  private let allowsBackground: @MainActor () -> Bool
  private let nowMs: @Sendable () -> Int64
  private let fallback: (@MainActor () -> TFix?)?
  private let log: GeofenceLog?

  public init(
    hub: LocationHub, timer: LocationTimerScheduler, owner: String = "geofence-fresh-fix", timeoutMs: Int64 = 10_000,
    targetAccuracyM: Double = 20.0, allowsBackground: @escaping @MainActor () -> Bool,
    nowMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000.0) },
    fallback: (@MainActor () -> TFix?)? = nil, log: GeofenceLog? = nil
  ) {
    self.hub = hub
    self.timer = timer
    self.owner = owner
    self.timeoutMs = timeoutMs
    self.targetAccuracyM = targetAccuracyM
    self.allowsBackground = allowsBackground
    self.nowMs = nowMs
    self.fallback = fallback
    self.log = log
  }

  public func request(_ done: @escaping @Sendable (TFix?) -> Void) {
    Task { @MainActor in
      SingleFixRequest.start(
        hub: self.hub, owner: self.owner, settings: SingleFixRequest.settings(allowsBackground: self.allowsBackground()),
        timer: self.timer, timeoutMs: self.timeoutMs, targetAccuracyM: self.targetAccuracyM
      ) { fix in
        if let fix {
          self.log?.line("geofence fresh fix: result=fix")
          done(TFix(lat: fix.latitude, lon: fix.longitude, accuracy: fix.accuracy, timeMs: fix.timestampMs))
          return
        }
        if let cached = self.fallback?(), cached.isUsable, self.nowMs() - cached.timeMs <= Self.fallbackMaxAgeMs {
          self.log?.line("geofence fresh fix: result=fallback")
          done(cached)
          return
        }
        self.log?.line("geofence fresh fix: result=none")
        done(nil)
      }
    }
  }
}

/// Native callbacks that arrive before the host wired its closures (a cold launch by a region event). Bounded: the
/// newest 32 are kept. Holds ids and actions only.
public struct PendingGeofenceCallbacks {
  public struct Entry: Equatable {
    public let requestId: String
    public let action: TAction
    public let receivedAtMs: Int64

    public init(requestId: String, action: TAction, receivedAtMs: Int64) {
      self.requestId = requestId
      self.action = action
      self.receivedAtMs = receivedAtMs
    }
  }

  public static let limit = 32
  private var entries: [Entry] = []

  public init() {}

  public mutating func append(_ entry: Entry) {
    entries.append(entry)
    if entries.count > Self.limit { entries.removeFirst(entries.count - Self.limit) }
  }

  public mutating func drain() -> [Entry] {
    defer { entries = [] }
    return entries
  }
}
