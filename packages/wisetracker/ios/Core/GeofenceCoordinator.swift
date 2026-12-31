import Foundation

/// Decides when to evaluate and which geofences to register (slice 10.1a design section 8). Public calls return at
/// once; the work runs one job at a time, in order, on the coordinator's own worker (a lock-guarded queue drained
/// by one task, like `RpcService`).
public final class GeofenceCoordinator: @unchecked Sendable {
  private enum Job {
    case fix(GeofenceFix)
    case drain
    case stopAndReset((@Sendable () async throws -> Void)?)
    case removeAll
    case transition(GeofenceNativeTransition, done: @Sendable () -> Void)
    case initialState(requestId: String, GeofenceInitialState)
    case freshFix(generation: Int, TFix?)
    case proximityExit(trigger: TFix?, done: @Sendable () -> Void)
    case prepareWakeSource(CheckedContinuation<Void, Never>)
    case checkTransitions
    case barrier(CheckedContinuation<Void, Never>)
  }

  private struct Pending {
    var fix: GeofenceFix?
    var force: Bool
  }

  private let state: GeofenceStateProvider
  private let store: GeofenceStore
  private let registry: GeofenceRegistry
  private let reconciler: GeofenceReconciler
  private let log: GeofenceLog
  private let transitions: GeofenceTransitionService?
  private let proximity: ProximityTriggerPort
  private let evaluationFix: FreshFixPort?

  private let lock = NSLock()
  private var queue: [Job] = []
  private var workerRunning = false
  private var pending: Pending?
  private var scheduled = false
  /// The newest fixes taken in by `onFix`, to drop a fix that two sources feed (the tracking stream and the dwell
  /// keep-alive lease both get every hub fix). Guarded by `lock`.
  private var recentFixes: [GeofenceFix] = []
  private static let recentFixLimit = 16

  // Touched only by the worker, one job at a time.
  private var lastEvaluation: GeofenceLast?
  private var lastFix: GeofenceFix?
  /// A forced evaluation that had no fix to run with (e.g. ready() at launch); the next evaluation is forced instead.
  private var deferredForce = false
  private var loggedTooLarge = Set<Int64>()
  /// The proximity trigger this process armed (centre and radius), and whether it already disarmed. The first call of a
  /// process always disarms, which removes a leftover of a dead process.
  /// A nil centre means armed without a fix (iOS needs none); the next evaluation with a fix arms again at its centre.
  private var armed: (lat: Double?, lon: Double?, radius: Double)?
  private var disarmedInProcess = false
  /// A proximity exit spent the platform trigger: the next evaluation arms again even at the same centre and radius.
  private var forceRearm = false
  /// Review fix rule 8: the evaluation that re-arms ran at lastFix (its own fix was unusable), and how many exits in a row had no fix.
  private var centreIsStale = false
  private var exitsWithoutFix = 0
  private static let maxExitsWithoutFix = 3
  private let nowWallMs: @Sendable () -> Int64
  private let nowMonotonicMs: @Sendable () -> Int64

  public init(
    state: GeofenceStateProvider, store: GeofenceStore, registry: GeofenceRegistry, reconciler: GeofenceReconciler,
    log: GeofenceLog, transitions: GeofenceTransitionService? = nil, proximity: ProximityTriggerPort = NoProximityTrigger(),
    evaluationFix: FreshFixPort? = nil, nowWallMs: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000.0) },
    nowMonotonicMs: @escaping @Sendable () -> Int64 = { Int64(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) / 1_000_000) }
  ) {
    self.state = state
    self.store = store
    self.registry = registry
    self.reconciler = reconciler
    self.log = log
    self.transitions = transitions
    self.proximity = proximity
    self.evaluationFix = evaluationFix
    self.nowWallMs = nowWallMs
    self.nowMonotonicMs = nowMonotonicMs
    transitions?.sink = { [weak self] generation, fix in self?.enqueue(.freshFix(generation: generation, fix)) }
  }

  /// A fix the same source or another one already delivered (same position, accuracy and times) is dropped, so it is
  /// journaled and checked once. A fix with no timestamp at all is never taken for a duplicate.
  public func onFix(_ fix: GeofenceFix) {
    if isDuplicate(fix) { return }
    enqueue(.fix(fix))
  }

  private func isDuplicate(_ fix: GeofenceFix) -> Bool {
    guard fix.timeMs != 0 || fix.monotonicMs != 0 else { return false }
    return lock.withLock {
      if recentFixes.contains(fix) { return true }
      recentFixes.append(fix)
      if recentFixes.count > Self.recentFixLimit { recentFixes.removeFirst() }
      return false
    }
  }

  /// Queues an evaluation. While one is queued or running, requests merge: newest non-null fix, OR-ed force, at
  /// most one pending.
  public func request(_ fix: GeofenceFix?, force: Bool) { requestInternal(fix, force: force) }

  /// Queues the stop path: the worker runs `beforeClear` (a throw is logged, the clear still runs), then clears
  /// every registration with one empty event, then forgets the last evaluation.
  public func stopAndReset(beforeClear: (@Sendable () async throws -> Void)? = nil) {
    lock.withLock { recentFixes = [] }
    enqueue(.stopAndReset(beforeClear))
  }

  public func removeAll() { enqueue(.removeAll) }

  /// The proximity trigger fired (Android): take one fresh fix, else the exit's own `trigger` fix, else the last fix,
  /// and run a forced evaluation that moves the centre and arms again. `done` runs after that evaluation and re-arm,
  /// also when it threw.
  public func onProximityExit(trigger: TFix? = nil, done: @escaping @Sendable () -> Void = {}) {
    enqueue(.proximityExit(trigger: trigger, done: done))
  }

  /// `startGeofences()`: turns the geofence wake source on while the stored count is over capacity, before the motion
  /// input stops the old one (slice 10.2d review fix 6). Returns once the worker has done so.
  public func prepareGeofenceWakeSource() async {
    await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in enqueue(.prepareWakeSource(k)) }
  }

  /// A native transition for the transition service (slice 10.2b). Runs on the worker, in order with the fixes.
  /// `done` runs once the transition settled: after the service call, or after the fresh fix of a parked one.
  public func onTransition(_ t: GeofenceNativeTransition, done: @escaping @Sendable () -> Void = {}) {
    enqueue(.transition(t, done: done))
  }

  /// The platform's answer to a `requestState` initial check.
  public func onInitialState(requestId: String, state: GeofenceInitialState) {
    enqueue(.initialState(requestId: requestId, state))
  }

  /// The launch / tick check: pending exits time out, due dwells ask for a fresh fix.
  public func checkTransitions() { enqueue(.checkTransitions) }

  /// Returns once everything queued before the call has run. For tests.
  func drain() async {
    await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in enqueue(.barrier(k)) }
  }

  /// Merges into the single pending request. Returns true when the caller must now run (or queue) the drain.
  private func mergePending(_ fix: GeofenceFix?, force: Bool) -> Bool {
    lock.withLock {
      let old = pending
      pending = Pending(fix: fix ?? old?.fix, force: force || old?.force == true)
      if scheduled { return false }
      scheduled = true
      return true
    }
  }

  private func requestInternal(_ fix: GeofenceFix?, force: Bool) {
    if mergePending(fix, force: force) { enqueue(.drain) }
  }

  private func enqueue(_ job: Job) {
    let start: Bool = lock.withLock {
      queue.append(job)
      if workerRunning { return false }
      workerRunning = true
      return true
    }
    if start { Task { await self.work() } }
  }

  private func nextJob() -> Job? {
    lock.withLock {
      if queue.isEmpty {
        workerRunning = false
        return nil
      }
      return queue.removeFirst()
    }
  }

  private func work() async {
    while let job = nextJob() {
      switch job {
      case .barrier(let k): k.resume()
      case .fix(let fix):
        // State changes land before selection reads `entry_state != 0` candidates.
        await transitions?.onFix(fix)
        await guarded { try await self.handleFix(fix) }
      case .transition(let t, let done):
        if let transitions { await transitions.onTransition(t, settled: done) } else { done() }
      case .initialState(let requestId, let state): await transitions?.onInitialState(requestId, state)
      case .freshFix(let generation, let fix): await transitions?.onFreshFix(generation, fix)
      case .checkTransitions: await transitions?.check()
      case .proximityExit(let trigger, let done): await handleProximityExit(trigger: trigger, done: done)
      case .prepareWakeSource(let k):
        await guarded {
          let storedCount = try await self.store.count()
          let capacity = await self.state.capacity()
          // Only turns the source on; the evaluation that follows disarms when it is not wanted.
          if storedCount > capacity { await self.syncProximity(mode: .geofences, storedCount: storedCount, capacity: capacity) }
        }
        k.resume()
      case .drain: await drainPending()
      case .stopAndReset(let beforeClear):
        if let beforeClear { await guarded(beforeClear) }
        await transitions?.onStopped()
        await guarded { _ = try await self.reconciler.clearAll(emitEmpty: true) }
        lastEvaluation = nil
        centreIsStale = false
        exitsWithoutFix = 0
        disarmProximity(always: true)
      case .removeAll:
        await guarded { _ = try await self.reconciler.clearAll(emitEmpty: true) }
        await transitions?.refreshKeepAlive()
      }
    }
  }

  private func drainPending() async {
    while true {
      let next: Pending? = lock.withLock {
        let p = pending
        pending = nil
        if p == nil { scheduled = false }
        return p
      }
      guard let next else { return }
      await guarded { try await self.evaluate(next.fix, force: next.force) }
    }
  }

  private func guarded(_ block: () async throws -> Void) async {
    do { try await block() } catch { log.line("geofence task failed: \(type(of: error))") }
  }

  private func handleFix(_ fix: GeofenceFix) async throws {
    if fix.isUsable {
      lastFix = fix
      exitsWithoutFix = 0
    }
    if GeofenceTrigger.shouldEvaluate(last: lastEvaluation, fix: fix, proximityRadius: await state.proximityRadius) {
      // Already on the worker: merge into the pending request and run it here unless a drain is already queued.
      if mergePending(fix, force: false) { await drainPending() }
    }
  }

  private func evaluate(_ fix: GeofenceFix?, force requestedForce: Bool) async throws {
    let force = requestedForce || deferredForce
    let capacity = await state.capacity()
    let epoch = await state.epoch()
    if !(await state.enabled) {
      try await reconciler.reconcile(desired: [], epoch: epoch, capacity: capacity, emitEvents: false)
      disarmProximity(always: false)
      return
    }
    centreIsStale = fix?.isUsable != true
    if let fix, fix.isUsable {
      lastFix = fix
      exitsWithoutFix = 0
    }
    var useAll = false
    let mode = await state.trackingMode
    var storedCount = 0
    if mode == .geofences {
      storedCount = try await store.count()
      useAll = storedCount <= capacity
    }
    let usable: GeofenceFix? = (fix?.isUsable == true) ? fix : lastFix
    if !useAll && usable == nil {
      log.line("geofence evaluation skipped: no fix")
      if force { deferredForce = true }
      await syncProximity(mode: mode, storedCount: storedCount, capacity: capacity)
      return
    }
    deferredForce = false
    let maxRadius = await state.maxRegisterableRadius()
    let proximity = await state.proximityRadius
    let desired: [StoredGeofence]
    if useAll {
      let all = try await store.all()
      logTooLarge(all, maxRadius)
      desired = GeofenceSelector.selectAll(all, capacity: capacity, maxRegisterableRadius: maxRadius)
    } else {
      let fixed = usable!
      let search = GeofenceSelector.searchRadius(proximityRadius: proximity, accuracy: fixed.accuracy)
      let boxes = GeoBox.around(
        lat: fixed.lat, lon: fixed.lon,
        distanceM: GeofenceSelector.boxDistance(searchRadius: search, maxStoredRadius: try await store.maxRadius()))
      let candidates = try await store.candidates(boxes)
      logTooLarge(candidates, maxRadius)
      desired = GeofenceSelector.select(
        location: fixed, candidates: candidates, capacity: capacity, proximityRadius: proximity,
        maxRegisterableRadius: maxRadius)
    }
    let rows = try await registry.load()
    let differs =
      rows.contains { $0.state != .active || $0.epoch != epoch } || Set(rows.map { $0.geofenceId }) != Set(desired.map { $0.id })
    if force || differs {
      let result = try await reconciler.reconcileResult(desired: desired, epoch: epoch, capacity: capacity, emitEvents: true)
      // Every id added to the OS, a row re-added under a new epoch too (its initial check may still be pending).
      if !result.addedIds.isEmpty { await transitions?.onRegistered(result.addedIds) }
      // A removed geofence may have held a pending dwell: the keep-alive follows the rows that are left.
      if !result.removedIds.isEmpty { await transitions?.refreshKeepAlive() }
    }
    if let usable { lastEvaluation = GeofenceLast(lat: usable.lat, lon: usable.lon, monotonicMs: usable.monotonicMs) }
    await syncProximity(mode: mode, storedCount: storedCount, capacity: capacity)
  }

  /// Arms the proximity trigger at the last evaluation centre while geofences-only mode is over capacity, else
  /// disarms it (slice 10.2d design section 2). Arms only when the centre or radius changed.
  private func syncProximity(mode: GeofenceTrackingMode, storedCount: Int, capacity: Int) async {
    let wake = GeofenceWakePlan.of(
      enabled: true, mode: mode, storedCount: storedCount, capacity: capacity, highAccuracy: false, platform: .ios)
    guard wake.proximity else {
      disarmProximity(always: false)
      return
    }
    // Wanted but no centre yet: still armed (iOS needs no centre; Android leaves what it has registered).
    let centre = lastEvaluation
    let radius = max(1000, await state.proximityRadius) / 2
    if !forceRearm, let armed, armed.lat == centre?.lat, armed.lon == centre?.lon, armed.radius == radius { return }
    let staleExit = forceRearm && centreIsStale
    let exitIfOutside = staleExit && exitsWithoutFix < Self.maxExitsWithoutFix
    if staleExit && !exitIfOutside { log.line("geofence proximity: no fix after repeated exits") }
    forceRearm = false
    proximity.arm(centreLat: centre?.lat, centreLon: centre?.lon, radiusM: radius, exitIfOutside: exitIfOutside)
    armed = (centre?.lat, centre?.lon, radius)
    disarmedInProcess = false
    log.line("geofence proximity: armed")
  }

  private func disarmProximity(always: Bool) {
    if !always && armed == nil && disarmedInProcess { return }
    proximity.disarm()
    forceRearm = false
    armed = nil
    disarmedInProcess = true
    log.line("geofence proximity: disarmed")
  }

  private func handleProximityExit(trigger: TFix?, done: @Sendable () -> Void) async {
    defer { done() }
    log.line("geofence proximity exit")
    var found: TFix?
    if let evaluationFix, let t = await freshFix(evaluationFix), t.isUsable { found = t }
    if found == nil, let trigger, trigger.isUsable { found = trigger }
    var fix: GeofenceFix?
    if let t = found {
      // On the monotonic clock by the fix's age; an unknown time (0) counts as now.
      let age = t.timeMs > 0 ? max(0, nowWallMs() - t.timeMs) : 0
      fix = GeofenceFix(lat: t.lat, lon: t.lon, accuracy: t.accuracy, monotonicMs: nowMonotonicMs() - age, timeMs: t.timeMs)
    }
    if let fix { await transitions?.onFix(fix) } else { exitsWithoutFix += 1 }
    forceRearm = true
    // Already on the worker: merge into the pending request and run it here, so `done` follows the evaluation.
    _ = mergePending(fix, force: true)
    await drainPending()
  }

  /// One shot; a throwing port counts as no fix.
  private func freshFix(_ port: FreshFixPort) async -> TFix? {
    await withCheckedContinuation { (k: CheckedContinuation<TFix?, Never>) in
      let once = ResumeOnce(k)
      do { try port.request { once.resume($0) } } catch { once.resume(nil) }
    }
  }

  private final class ResumeOnce: @unchecked Sendable {
    private let lock = NSLock()
    private var k: CheckedContinuation<TFix?, Never>?
    init(_ k: CheckedContinuation<TFix?, Never>) { self.k = k }
    func resume(_ fix: TFix?) {
      let c = lock.withLock { () -> CheckedContinuation<TFix?, Never>? in
        defer { k = nil }
        return k
      }
      c?.resume(returning: fix)
    }
  }

  /// A geofence above the platform's largest region is never registered; say so once per id (decision 9).
  private func logTooLarge(_ rows: [StoredGeofence], _ maxRadius: Double?) {
    guard let maxRadius else { return }
    for row in rows where row.definition.radius > maxRadius && loggedTooLarge.insert(row.id).inserted {
      log.line("geofence too large for region monitoring, not registered: id=\(row.id)")
    }
  }
}
