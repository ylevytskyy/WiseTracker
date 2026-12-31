import CoreLocation
import Foundation

/// One tracker per process: wires the platform adapters to the journey runner and forwards events.
/// Main thread only. The Expo module attaches to it, so a JavaScript reload keeps the same journey.
final class TrackerHost: TrackerEvents {
  static let shared = TrackerHost()

  /// Longest time limit the host allows until the host can configure it (spec default: 12 hours).
  static let maxLimitMs: Int64 = 12 * 60 * 60 * 1000
  /// Until milestone 2 adds the trusted time check, every journey starts with this source.
  static let timeSource = "development"

  #if DEBUG
    static let isRelease = false
  #else
    static let isRelease = true
  #endif

  /// Diagnostics lines (Logger journey); nil in a release build.
  static let diag: DiagSink? = Diag.sink

  private let clock = MonotonicClock()
  private let tracker = LocationTracker()
  private let keys = JourneyKeys()
  private let opened: OpenedStores?
  private(set) var runner: JourneyRunner!
  private var emit: ((String, [String: Any]) -> Void)?
  private var timer: Timer?
  private var launched = false
  private var servicesOn = true

  private init() {
    // No fallback folder: if the library folder can't be created, start is refused.
    opened = StoreBootstrap.open(directory: LocationStore.defaultDirectory, keys: keys)
    let stateStore: JourneyStore & SpaceCheck = opened?.state ?? UnavailableStateStore()
    let saver: FixSaver = opened.map { LocationFixSaver(store: $0.locations) } ?? UnavailableSaver()
    let core = JourneyCore(
      clock: clock, store: stateStore, keys: keys, tracking: tracker, space: stateStore,
      isRelease: Self.isRelease)
    runner = JourneyRunner(core: core, clock: clock, saver: saver, events: self, diag: Self.diag)
    tracker.diag = Self.diag
    Self.diag?.log(DiagLine.processStart(pid: ProcessInfo.processInfo.processIdentifier))
    tracker.onFixes = { [weak self] in self?.handle($0) }
    tracker.onAuthorizationChange = { [weak self] in self?.authorizationChanged() }
  }

  /// Called by the module when it is created. The first call in a process is the process's launch.
  func attach(emit: @escaping (String, [String: Any]) -> Void) {
    self.emit = emit
    _ = runner.onLaunch(isNewProcess: !launched)
    launched = true
    updateTimer()
    authorizationChanged()
  }

  func detach() { emit = nil }

  // MARK: Commands

  func start(id: String, owner: String, timeLimitMs: Int64) throws -> [String: Any] {
    guard opened != nil else { throw TrackerError("STORE_UNAVAILABLE") }
    let result = runner.start(
      id: id, owner: owner, timeLimitMs: timeLimitMs, maxLimitMs: Self.maxLimitMs,
      accessLevel: tracker.accessLevel, timeSource: Self.timeSource)
    updateTimer()
    return try json(result)
  }

  func end(id: String) throws -> [String: Any] {
    let result = runner.end(id: id)
    updateTimer()
    return try json(result)
  }

  func resume(id: String) throws -> [String: Any] {
    let result = runner.resume(id: id)
    updateTimer()
    return try json(result)
  }

  func status() -> [String: Any]? {
    _ = runner.tick(where: "status")
    updateTimer()
    return runner.current.map { Self.statusJson($0, savedCount: runner.savedLocationCount) }
  }

  func requestAccess(always: Bool, completion: @escaping ([String: Any]) -> Void) {
    tracker.requestAccess(always: always) { level, precise in
      completion(["level": level.rawValue, "precise": precise])
    }
  }

  func locations(owner: String, journeyId: String) throws -> [[String: Any]] {
    guard let store = opened?.locations else { throw TrackerError("STORE_UNAVAILABLE") }
    do {
      return try store.read(owner: owner, journeyId: journeyId).map {
        [
          "id": $0.id, "journeyId": $0.journeyId, "recordedAtMs": $0.details.wallTimeMs,
          "latitude": $0.details.latitude, "longitude": $0.details.longitude,
          "horizontalAccuracyM": $0.details.accuracyM,
        ]
      }
    } catch {
      throw TrackerError(JourneyError.storeUnreadable.rawValue)
    }
  }

  // MARK: Platform input

  /// One delivery from Core Location: the fixes in order, then one tick per fix.
  private func handle(_ locations: [CLLocation]) {
    Self.diag?.log(DiagLine.delivery(source: "callback", batch: locations.count))
    for location in locations { handle(location) }
  }

  private func handle(_ location: CLLocation) {
    let receivedProtected = clock.nowMs()
    let receivedWall = Int64(Date().timeIntervalSince1970 * 1000)
    let recordedWall = Int64(location.timestamp.timeIntervalSince1970 * 1000)
    let fix = RawFix(
      lat: location.coordinate.latitude, lon: location.coordinate.longitude,
      accuracyM: location.horizontalAccuracy, recordedWallMs: recordedWall,
      recordedProtectedMs: FixTiming.recordedProtectedMs(
        receivedProtectedMs: receivedProtected, receivedWallMs: receivedWall, recordedWallMs: recordedWall),
      receivedProtectedMs: receivedProtected,
      simulated: location.sourceInformation?.isSimulatedBySoftware ?? false)
    runner.onFix(fix)
    _ = runner.tick(where: "fix")
    updateTimer()
  }

  private func authorizationChanged() {
    LocationTracker.readLocationServices { [weak self] on in
      guard let self = self else { return }
      // Location Services off makes iOS report access as denied; the runner ignores that.
      _ = self.runner.onSystemState(locationServicesOn: on, level: self.tracker.accessLevel)
      self.servicesOn = on
      self.updateTimer()
    }
  }

  /// Ticks every second while a journey is live, so the time limit and delays are seen even when
  /// no fix arrives. Stops when there is nothing to watch.
  private func updateTimer() {
    let live: Bool
    switch runner.current?.status {
    case .active?, .paused?, .needsResume?, .ending?: live = true
    default: live = false
    }
    if live && timer == nil {
      let t = Timer(timeInterval: 1, repeats: true) { [weak self] _ in
        _ = self?.runner.tick()
        self?.updateTimer()
      }
      RunLoop.main.add(t, forMode: .common)
      timer = t
    } else if !live, let t = timer {
      t.invalidate()
      timer = nil
    }
  }

  // MARK: TrackerEvents

  func status(_ record: JourneyRecord) { emit?("status", Self.statusJson(record, savedCount: runner.savedLocationCount)) }

  func location(journeyId: String, count: Int, recordedAtMs: Int64, ageMs: Int64) {
    emit?(
      "location",
      ["journeyId": journeyId, "count": count, "recordedAtMs": recordedAtMs, "ageMs": ageMs])
  }

  func gap(journeyId: String, gap: Gap) {
    emit?("gap", ["journeyId": journeyId].merging(Self.gapJson(gap)) { a, _ in a })
  }

  func error(journeyId: String, code: String) {
    emit?("error", ["journeyId": journeyId, "code": code])
  }

  func delayed(journeyId: String, sinceMs: Int64) {
    emit?("delayed", ["journeyId": journeyId, "sinceMs": sinceMs])
  }

  // MARK: JSON shapes (types.ts)

  static func gapJson(_ g: Gap) -> [String: Any] {
    return ["fromMs": g.fromMs, "toMs": g.toMs ?? NSNull(), "reason": g.reason.rawValue]
  }

  static func statusJson(_ r: JourneyRecord, savedCount: Int) -> [String: Any] {
    return [
      "id": r.id, "owner": r.owner, "status": r.status.rawValue,
      "mode": r.mode?.rawValue ?? NSNull(), "pauseReason": r.pauseReason?.rawValue ?? NSNull(),
      "needsResume": r.needsResume, "offers": r.offers.map { $0.rawValue },
      "startedAtMs": r.startedAtMs, "deadlineMs": r.deadlineMs,
      "lastLocationAtMs": r.lastLocationAtMs ?? NSNull(), "gaps": r.gaps.map(gapJson),
      "endReason": r.endReason?.rawValue ?? NSNull(), "savedCount": savedCount,
    ]
  }

  /// A failed command throws its stable error code; a successful one returns the journey status.
  private func json(_ result: JourneyResult) throws -> [String: Any] {
    if let e = result.error { throw TrackerError(e.rawValue) }
    guard let state = result.state else { throw TrackerError(JourneyError.notFound.rawValue) }
    return Self.statusJson(state, savedCount: runner.savedLocationCount)
  }
}

/// Stands in when the library folder could not be created: nothing is ever saved or loaded, and
/// start is refused before it gets here.
private struct UnavailableStateStore: JourneyStore, SpaceCheck {
  func save(_ record: JourneyRecord) throws { throw PortFailure() }
  func load() throws -> JourneyRecord? { throw PortFailure() }
  func clear() throws { throw PortFailure() }
  func endSpaceReserved() -> Bool { return false }
}

/// Stands in when the location database could not be opened: every save fails, so the journey
/// records a gap instead of saving anything unencrypted.
private struct UnavailableSaver: FixSaver {
  func save(_ fix: RawFix, owner: String, journeyId: String, savedAtMs: Int64) throws { throw PortFailure() }
  func count(owner: String, journeyId: String) -> Int { return 0 }
}
