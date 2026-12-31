import Foundation

/// iOS dwell keep-alive (slice 10.2c design section 6, decision 9 choice A): while a dwell is pending the app holds one
/// hub lease "geofence-dwell" (so Core Location keeps delivering and the app stays awake in the background) and a
/// one-shot timer at the earliest due time that asks the coordinator to check transitions. The lease's fixes go to the
/// geofence coordinator directly, so a dwell is decided also when no tracking stream runs (stationary or geofences-only
/// mode); the coordinator drops a fix the tracking stream feeds as well. The same value twice does nothing; nil releases the lease and the timer. Logs never carry fixes.
final class IOSDwellKeepAlive: DwellKeepAlive, @unchecked Sendable {
  private let hub: LocationHub
  private let timer: LocationTimerScheduler
  private let provider: IOSLocationProvider
  private let configProvider: @MainActor () -> NormalizedConfig
  private let log: GeofenceLog

  // Main actor only.
  private var current: Int64?
  private var leaseId: String?
  private var timerHandle: CancellableTimer?
  /// Set once by the host after the coordinator exists.
  @MainActor var onDue: (() -> Void)?
  @MainActor var onFix: ((GeofenceFix) -> Void)?

  @MainActor
  init(
    hub: LocationHub, timer: LocationTimerScheduler, provider: IOSLocationProvider,
    config: @escaping @MainActor () -> NormalizedConfig, log: GeofenceLog
  ) {
    self.hub = hub
    self.timer = timer
    self.provider = provider
    self.configProvider = config
    self.log = log
  }

  func update(earliestDueAtMs: Int64?) {
    // Main queue, in call order (a Task hop would not promise the order of consecutive updates).
    DispatchQueue.main.async { MainActor.assumeIsolated { self.apply(earliestDueAtMs) } }
  }

  @MainActor
  private func apply(_ due: Int64?) {
    if due == current { return }
    current = due
    timerHandle?.cancel()
    timerHandle = nil
    guard let due else {
      if let id = leaseId {
        leaseId = nil
        hub.release(id)
        log.line("geofence dwell keepalive: off")
      }
      return
    }
    if leaseId == nil {
      let accuracy = DesiredAccuracy.fromPluginValue(configProvider().value(at: "geolocation.desiredAccuracy"))
      let settings = LocationStreamSettings(
        accuracy: accuracy, distanceFilterMeters: 0, allowsBackgroundUpdates: provider.hasBackgroundLocationMode)
      leaseId =
        hub.acquire(
          owner: "geofence-dwell", settings: settings,
          onLocation: { [weak self] fix in
            self?.onFix?(
              GeofenceFix(
                lat: fix.latitude, lon: fix.longitude, accuracy: fix.accuracy, monotonicMs: fix.elapsedRealtimeMs,
                timeMs: fix.timestampMs))
          },
          onError: { _ in }
        ).leaseId
      log.line("geofence dwell keepalive: on")
    }
    let delay = max(0, due - Int64(Date().timeIntervalSince1970 * 1000.0))
    timerHandle = timer.schedule(delayMs: delay) { [weak self] in self?.onDue?() }
  }
}
