import Foundation

/// Verified geofence transitions: decide with the 10.2a core, commit state + hits + records in one transaction, then
/// send events (slice 10.2b design sections 4 and 5). Every method runs on the geofence coordinator's worker, one at a
/// time. Logs carry ids, request ids, actions, reasons and counts only.
public final class GeofenceTransitionService: @unchecked Sendable {
  private struct Parked {
    let id: Int64
    let action: TAction
    let receivedAtMs: Int64
    let initial: Bool
    /// An OS_TRIGGER initial check (option off): the fresh fix decides ENTER_SILENT or just clears the pending flag.
    var initialCheck: Bool = false
    var settle: Settle?
  }

  /// Runs its completion once, when every holder released it (the caller's own hold plus one per parked transition).
  private final class Settle: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 1
    private var fn: (@Sendable () -> Void)?
    init(_ fn: @escaping @Sendable () -> Void) { self.fn = fn }
    func hold() { lock.withLock { count += 1 } }
    func release() {
      let f: (@Sendable () -> Void)? = lock.withLock {
        count -= 1
        guard count == 0 else { return nil }
        defer { fn = nil }
        return fn
      }
      f?()
    }
  }

  private let store: GeofenceTransitionStore
  private let events: GeofenceTransitionEvents
  private let freshFix: FreshFixPort
  private let contextProvider: @Sendable () async -> GeofenceRecordContext
  private let dwellMode: DwellMode
  private let enabled: @Sendable () async -> Bool
  private let nowMs: @Sendable () -> Int64
  private let onRecordInserted: @Sendable () -> Void
  private let log: GeofenceLog
  private let initialCheck: InitialCheckMode
  private let initialState: InitialStatePort
  private let initialTriggerEntry: @Sendable () async -> Bool
  private let keepAlive: DwellKeepAlive?
  private let removeStale: @Sendable ([String]) -> Void
  private let registry: GeofenceRegistry?

  private let sinkLock = NSLock()
  private var _sink: (@Sendable (Int, TFix?) -> Void)?

  // Worker only.
  private var awaiting: [Parked] = []
  private var generation = 0
  private var inFlight = false
  private var awaitingState = Set<String>()

  public init(
    store: GeofenceTransitionStore, events: GeofenceTransitionEvents, freshFix: FreshFixPort,
    contextProvider: @escaping @Sendable () async -> GeofenceRecordContext, dwellMode: DwellMode,
    enabled: @escaping @Sendable () async -> Bool, nowMs: @escaping @Sendable () -> Int64,
    onRecordInserted: @escaping @Sendable () -> Void, log: GeofenceLog, initialCheck: InitialCheckMode = .OS_TRIGGER,
    initialState: InitialStatePort = NoInitialState(), initialTriggerEntry: @escaping @Sendable () async -> Bool = { true },
    keepAlive: DwellKeepAlive? = nil, removeStale: @escaping @Sendable ([String]) -> Void = { _ in },
    registry: GeofenceRegistry? = nil
  ) {
    self.registry = registry
    self.store = store
    self.events = events
    self.freshFix = freshFix
    self.contextProvider = contextProvider
    self.dwellMode = dwellMode
    self.enabled = enabled
    self.nowMs = nowMs
    self.onRecordInserted = onRecordInserted
    self.log = log
    self.initialCheck = initialCheck
    self.initialState = initialState
    self.initialTriggerEntry = initialTriggerEntry
    self.keepAlive = keepAlive
    self.removeStale = removeStale
  }

  /// Set by the coordinator: posts a fresh-fix answer back onto the worker as `onFreshFix(generation, fix)`.
  public var sink: (@Sendable (Int, TFix?) -> Void)? {
    get { sinkLock.withLock { _sink } }
    set { sinkLock.withLock { _sink = newValue } }
  }

  // MARK: entry points

  /// `settled` runs exactly once: when every request id was handled, a parked one after its fresh fix or its drop.
  public func onTransition(_ t: GeofenceNativeTransition, settled: @escaping @Sendable () -> Void = {}) async {
    let group = Settle(settled)
    defer { group.release() }
    if !(await enabled()) {
      await dropStale(t.requestIds)
      return
    }
    for requestId in t.requestIds {
      guard let id = GeofenceRequestId.parse(requestId) else {
        log.line("geofence transition dropped: unknown request \(requestId) action=\(t.action.rawValue)")
        continue
      }
      guard let fix = t.fix else {
        group.hold()
        awaiting.append(Parked(id: id, action: t.action, receivedAtMs: t.receivedAtMs, initial: t.initial, settle: group))
        await requestFresh()
        continue
      }
      guard fix.isUsable else {
        log.line("geofence transition dropped: unusable fix id=\(id) action=\(t.action.rawValue)")
        continue
      }
      await process(Parked(id: id, action: t.action, receivedAtMs: t.receivedAtMs, initial: t.initial), fix)
    }
  }

  /// Every runtime fix: journal it, then check pending exits and due dwells.
  public func onFix(_ fix: GeofenceFix) async {
    guard fix.isUsable else { return }
    let now = nowMs()
    await handleFix(
      TFix(lat: fix.lat, lon: fix.lon, accuracy: fix.accuracy, timeMs: fix.timeMs > 0 ? fix.timeMs : now),
      monotonicMs: fix.monotonicMs, now: now)
  }

  public func onFreshFix(_ gen: Int, _ fix: TFix?) async {
    guard gen == generation else { return }
    inFlight = false
    let parked = awaiting
    awaiting = []
    defer { for p in parked { p.settle?.release() } }
    guard let fix, fix.isUsable else {
      for p in parked {
        if p.initialCheck {
          log.line("geofence initial: request=\(GeofenceRequestId.of(p.id)) result=unknown")
        } else {
          log.line("geofence transition dropped: no fix id=\(p.id) action=\(p.action.rawValue)")
        }
      }
      return
    }
    if await !enabled() {
      if !parked.isEmpty { await dropStale(parked.map { GeofenceRequestId.of($0.id) }) }
      return
    }
    for p in parked {
      if p.initialCheck { await finishInitialCheck(p, fix) } else { await process(p, fix) }
    }
    await handleFix(fix, monotonicMs: 0, now: nowMs())
  }

  /// Newly registered geofences (the reconcile result): ask the platform for their first state (slice 10.2c section 4).
  public func onRegistered(_ ids: [Int64]) async {
    guard !ids.isEmpty, await enabled() else { return }
    switch initialCheck {
    case .REQUEST_STATE:
      let requestIds = ids.map { GeofenceRequestId.of($0) }
      awaitingState.formUnion(requestIds)
      initialState.request(requestIds)
    case .OS_TRIGGER:
      guard let rows = try? await store.transitionRows(ids) else {
        log.line("geofence initial check failed: count=\(ids.count)")
        return
      }
      let option = await initialTriggerEntry()
      var needFresh = false
      for row in rows where row.initialCheckPending {
        if option {
          await clearInitialOnly(row)
        } else {
          awaiting.append(
            Parked(id: row.stored.id, action: .ENTER_SILENT, receivedAtMs: nowMs(), initial: true, initialCheck: true))
          needFresh = true
        }
      }
      if needFresh { await requestFresh() }
    }
  }

  /// The platform's answer to `InitialStatePort.request`. An answer nobody asked for is ignored (decision 8).
  public func onInitialState(_ requestId: String, _ state: GeofenceInitialState) async {
    if !(await enabled()) {
      await dropStale([requestId])
      return
    }
    guard awaitingState.remove(requestId) != nil, let id = GeofenceRequestId.parse(requestId) else { return }
    guard let row = (try? await store.transitionRows([id]))?.first else {
      log.line("geofence initial: request=\(requestId) result=unknown")
      return
    }
    let now = nowMs()
    switch state {
    case .INSIDE:
      if await initialTriggerEntry() || !row.initialCheckPending {
        log.line("geofence initial: request=\(requestId) result=inside")
        await onTransition(
          GeofenceNativeTransition(requestIds: [requestId], action: .ENTER, fix: nil, receivedAtMs: now, initial: true))
      } else {
        await commitSilentEnter(row, now: now)
      }
    case .OUTSIDE:
      log.line("geofence initial: request=\(requestId) result=outside")
      await clearInitialOnly(row, quiet: true)
    case .UNKNOWN:
      log.line("geofence initial: request=\(requestId) result=unknown")
    }
  }

  private func clearInitialOnly(_ row: GeofenceTransitionRow, quiet: Bool = false) async {
    let g = row.toTGeofence(log: log)
    if !quiet { log.line("geofence initial: request=\(GeofenceRequestId.of(row.stored.id)) result=cleared") }
    await apply(row, g, TDecision(g.entryState), fix: nil, deliveredAtMs: nowMs(), now: nowMs(), clearInitial: true)
  }

  /// ENTER_SILENT: state 1 when 0, no event, no record, no hits; the initial check is done.
  private func commitSilentEnter(_ row: GeofenceTransitionRow, now: Int64) async {
    let g = row.toTGeofence(log: log)
    let unused = TFix(lat: g.lat, lon: g.lon, accuracy: 1, timeMs: now)
    let decision = GeofenceTransitionMachine.decide(g, action: .ENTER_SILENT, fix: unused, nowMs: now, dwellMode: dwellMode, visit: nil)
    log.line("geofence initial: request=\(GeofenceRequestId.of(row.stored.id)) result=silent")
    await apply(row, g, decision, fix: nil, deliveredAtMs: now, now: now, clearInitial: true)
  }

  private func finishInitialCheck(_ p: Parked, _ fix: TFix) async {
    guard let row = (try? await store.transitionRows([p.id]))?.first, row.initialCheckPending else { return }
    if row.toTGeofence(log: log).clearlyInside(fix) {
      await commitSilentEnter(row, now: nowMs())
    } else {
      await clearInitialOnly(row)
    }
  }

  /// A late OS event while the service reads "stopped" (also a cold launch that has not restored the runtime yet): the
  /// OS region goes only when no registry row holds it as ACTIVE or ADDING. A registry that cannot be read keeps all.
  private func dropStale(_ requestIds: [String]) async {
    log.line("geofence transition dropped: stopped")
    var live = Set<String>()
    if let registry {
      do {
        live = Set(try await registry.load().filter { $0.state != .removing }.map { $0.requestId })
      } catch {
        live = Set(requestIds)
      }
    }
    let stale = requestIds.filter { !live.contains($0) }
    log.line("geofence stale removed: count=\(stale.count) kept=\(requestIds.count - stale.count)")
    if !stale.isEmpty { removeStale(stale) }
  }

  /// The keep-alive follows the earliest due dwell over the rows that still exist. The coordinator calls it after a
  /// removal; a stopped service leaves it alone (`onStopped` released it).
  public func refreshKeepAlive() async {
    guard await enabled() else { return }
    await refreshKeepAliveRows()
  }

  private func refreshKeepAliveRows() async {
    guard dwellMode == .TIMER, let keepAlive, let rows = await load("keep-alive") else { return }
    let due = rows.filter { $0.stored.entryState == 1 || $0.stored.entryState == 2 }.compactMap { $0.dwellDueAtMs }.min()
    keepAlive.update(earliestDueAtMs: due)
  }

  /// Launch or tick: pending exits time out; due dwells need a fresh clearly-inside fix.
  public func check() async {
    guard await enabled() else { return }
    let now = nowMs()
    guard let rows = await load("check") else { return }
    var needFresh = false
    for row in rows {
      let g = row.toTGeofence(log: log)
      if g.entryState == 2 {
        await apply(row, g, PendingExitRules.check(g, fix: nil, nowMs: now), fix: nil, deliveredAtMs: now, now: now)
      } else if dwellMode == .TIMER && DwellRules.isDue(g, nowMs: now) {
        needFresh = true
      }
    }
    if needFresh { await requestFresh() }
    await refreshKeepAliveRows()
  }

  public func onStopped() async {
    let parked = awaiting
    awaiting = []
    awaitingState = []
    generation += 1
    inFlight = false
    for p in parked { p.settle?.release() }
    if dwellMode == .TIMER { keepAlive?.update(earliestDueAtMs: nil) }
  }

  // MARK: internals

  /// One fresh fix at a time. A port that throws on the request answers as "no fix": the flag is freed and every
  /// parked transition settles, so a later request is not suppressed.
  private func requestFresh() async {
    if inFlight { return }
    inFlight = true
    let gen = generation
    do {
      try freshFix.request { [weak self] r in self?.sink?(gen, r) }
    } catch {
      log.line("geofence fresh fix: result=error")
      await onFreshFix(gen, nil)
    }
  }

  private func load(_ what: String) async -> [GeofenceTransitionRow]? {
    do { return try await store.activeTransitionRows() } catch {
      log.line("geofence \(what) failed: \(type(of: error))")
      return nil
    }
  }

  private func speedLimit(_ config: NormalizedConfig) -> Double {
    LocationFilterSettings.effective(from: config).maxImpliedSpeed
  }

  private func process(_ p: Parked, _ fix: TFix) async {
    let rows: [GeofenceTransitionRow]
    do { rows = try await store.transitionRows([p.id]) } catch {
      log.line("geofence commit failed: id=\(p.id)")
      return
    }
    guard let row = rows.first else {
      log.line("geofence transition dropped: no row id=\(p.id) action=\(p.action.rawValue)")
      return
    }
    let g = row.toTGeofence(log: log)
    let now = nowMs()
    var visit: TFix?
    if p.action == .EXIT && g.entryState == 0 {
      let points = (try? await store.pathPoints()) ?? []
      let config = await contextProvider().config
      visit = PathEvidence.findVisit(g, points: points, untilMs: fix.timeMs, maxImpliedSpeedMps: speedLimit(config))
    }
    let decision = GeofenceTransitionMachine.decide(
      g, action: p.action, fix: fix, nowMs: now, dwellMode: dwellMode, visit: visit)
    await apply(row, g, decision, fix: fix, deliveredAtMs: p.receivedAtMs, now: now, action: p.action, clearInitial: p.initial)
    if decision.freshFix { await requestFresh() }
  }

  private func handleFix(_ t: TFix, monotonicMs: Int64, now: Int64) async {
    do { try await store.appendPath(t, monotonicMs: monotonicMs, nowMs: now) } catch {
      log.line("geofence path append failed: \(type(of: error))")
    }
    guard let rows = await load("fix check") else { return }
    for row in rows {
      let g = row.toTGeofence(log: log)
      var decision: TDecision
      if g.entryState == 2 {
        decision = PendingExitRules.check(g, fix: t, nowMs: now)
      } else if dwellMode == .TIMER && DwellRules.isDue(g, nowMs: now) {
        decision = DwellRules.decideDue(g, fix: t, nowMs: now)
      } else {
        continue
      }
      if dwellMode == .NATIVE {
        decision.dwell = .KEEP
        decision.dwellDueAtMs = nil
      }
      await apply(row, g, decision, fix: t, deliveredAtMs: now, now: now)
    }
  }

  /// Commit first, then events (design section 5). `action` names the native action for a rejection event; fix and tick
  /// checks only reject a spurious exit.
  private func apply(
    _ row: GeofenceTransitionRow, _ g: TGeofence, _ d: TDecision, fix: TFix?, deliveredAtMs: Int64, now: Int64,
    action: TAction = .EXIT, clearInitial: Bool = false
  ) async {
    let ctx = await contextProvider()
    let identifier = row.stored.definition.identifier
    let extras = row.stored.definition.extras
    let built = d.emits.map {
      ($0, GeofenceRecord.build(
        fix: $0.fix, action: $0.action, identifier: identifier, geofenceExtras: extras, deliveredAtMs: deliveredAtMs, ctx: ctx))
    }
    if let commit = GeofenceCommitPlan.of(
      row, decision: d, nowMs: now, records: built.compactMap { $0.1.input }, clearInitial: clearInitial, fix: fix)
    {
      do {
        let result = try await store.commitTransition(commit, config: ctx.config, enabled: ctx.enabled, nowMs: now)
        if !result.committed {
          log.line("geofence row gone: id=\(row.stored.id)")
          return
        }
        if result.inserted > 0 { onRecordInserted() }
        await refreshKeepAliveRows()
      } catch {
        log.line("geofence commit failed: id=\(row.stored.id)")
        return
      }
    }
    for (emit, b) in built {
      await events.geofence(
        GeofenceEventPayload.geofence(
          identifier: identifier, action: emit.action, recordMap: b.recordMap, extras: extras, deliveredAtMs: deliveredAtMs))
    }
    if let reason = d.reject, let fix {
      let map = GeofenceRecord.locationMap(fix, deliveredAtMs: deliveredAtMs, ctx: ctx)
      await events.locationFilter(
        GeofenceEventPayload.reject(
          recordMap: map, reason: reason, accuracy: fix.accuracy, identifier: identifier, action: action.rawValue))
    }
  }
}
