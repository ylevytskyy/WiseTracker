import Foundation

/// The journey state machine. Pure logic: every effect goes through a port.
/// Call onLaunch first thing in every process.
public final class JourneyCore {
  private let clock: ProtectedClock
  private let store: JourneyStore
  private let keys: KeyPort
  private let tracking: TrackingPort
  private let space: SpaceCheck
  private let isRelease: Bool
  private var rec: JourneyRecord?
  private var unreadable = false

  /// Time sources a release build may start with. Empty until milestone 2 adds "trusted".
  static let releaseTimeSources: Set<String> = []

  public init(
    clock: ProtectedClock, store: JourneyStore, keys: KeyPort, tracking: TrackingPort,
    space: SpaceCheck, isRelease: Bool
  ) {
    self.clock = clock
    self.store = store
    self.keys = keys
    self.tracking = tracking
    self.space = space
    self.isRelease = isRelease
  }

  public func start(
    id: String, owner: String, timeLimitMs: Int64, maxLimitMs: Int64,
    accessLevel: AccessLevel, timeSource: String
  ) -> JourneyResult {
    if unreadable { return fail(.storeUnreadable) }
    settle()
    if rec?.status == .starting { return fail(.startFailed) }
    // Release builds accept only trusted time sources; none exists until milestone 2.
    if isRelease && !Self.releaseTimeSources.contains(timeSource) { return fail(.devTimeSourceInRelease) }
    if timeLimitMs <= 0 || timeLimitMs > maxLimitMs { return fail(.invalidTimeLimit) }
    if let current = rec {
      if current.id == id {
        let same =
          current.owner == owner && current.timeLimitMs == timeLimitMs
          && current.maxLimitMs == maxLimitMs && current.timeSource == timeSource
        return same ? ok(current) : fail(.idConflict)
      }
      if current.status != .ended { return fail(.alreadyActive) }
    }
    guard let mode = modeFor(accessLevel) else { return fail(.accessDenied) }
    if !space.endSpaceReserved() { return fail(.noSpace) }
    let now = clock.nowMs()
    let starting = JourneyRecord(
      id: id, owner: owner, timeLimitMs: timeLimitMs, maxLimitMs: maxLimitMs,
      timeSource: timeSource, access: accessLevel, status: .starting, mode: nil,
      pauseReason: nil, needsResume: false, startedAtMs: now, deadlineMs: now + timeLimitMs,
      lastLocationAtMs: nil, gaps: [], endReason: nil)
    do {
      try store.save(starting)
    } catch {
      return fail(.startFailed)
    }
    var keyMade = false
    var tracked = false
    do {
      try keys.createKey(journeyId: id)
      keyMade = true
      try tracking.requestTracking(mode: mode)
      tracked = true
      var active = starting
      active.status = .active
      active.mode = mode
      try store.save(active)
      rec = active
      return ok(active)
    } catch {
      undoStart(starting, keyMade: keyMade, tracked: tracked)
      return fail(.startFailed)
    }
  }

  /// Undoes a failed start. If tracking cannot be stopped, the key and the starting record stay,
  /// so a later event or launch retries the undo.
  private func undoStart(_ starting: JourneyRecord, keyMade: Bool, tracked: Bool) {
    if tracked && !stopTracking() {
      var pending = starting
      pending.stopPending = true
      rec = pending
      return
    }
    if keyMade { try? keys.destroyKey(journeyId: starting.id) }
    try? store.clear()
  }

  private func finishUndo(_ id: String) {
    try? keys.destroyKey(journeyId: id)
    try? store.clear()
    rec = nil
  }

  public func end(id: String) -> JourneyResult {
    if unreadable { return fail(.storeUnreadable) }
    settle()
    guard let r = rec, r.id == id, r.status != .starting else { return fail(.notFound) }
    return finishEnd(r, .user)
  }

  /// Tracking stays off until the end is saved; a failure leaves the journey ending.
  private func finishEnd(_ r: JourneyRecord, _ reason: EndReason) -> JourneyResult {
    if r.status == .ended { return ok(r) }
    var ending = r
    if r.status != .ending {
      ending.status = .ending
      ending.mode = nil
      ending.pauseReason = nil
      ending.endReason = reason
    }
    let stopped = stopTracking()
    ending.stopPending = !stopped
    rec = ending
    if !stopped { return fail(.endFailed) }
    var ended = ending
    ended.status = .ended
    ended.needsResume = false
    do {
      try store.save(ended)
    } catch {
      return fail(.endFailed)
    }
    // The key stays: the saved locations must remain readable after the end. Keys are destroyed
    // only by a start undo and by deletion (a later milestone).
    rec = ended
    return ok(ended)
  }

  public func resume(id: String) -> JourneyResult {
    if unreadable { return fail(.storeUnreadable) }
    settle(retryContinue: false)
    guard let r = rec, r.id == id, r.status != .starting else { return fail(.notFound) }
    if r.status == .active { return ok(r) }
    if r.status != .paused || !(r.needsResume || r.continuePending) { return fail(.notResumable) }
    if r.stopPending { return fail(.startFailed) }
    // Never turn tracking on past the time limit: end instead.
    if clock.nowMs() >= r.deadlineMs { return finishEnd(r, .timeLimit) }
    guard let mode = modeFor(r.access) else { return fail(.accessDenied) }
    do {
      try tracking.requestTracking(mode: mode)
    } catch {
      return fail(.startFailed)
    }
    var next = r
    next.status = .active
    next.mode = mode
    next.pauseReason = nil
    next.needsResume = false
    next.continuePending = false
    next.gaps = closeGaps(r)
    return ok(persist(next))
  }

  private func closeGaps(_ r: JourneyRecord) -> [Gap] {
    let now = clock.nowMs()
    return r.gaps.map { g in
      var g = g
      if g.toMs == nil { g.toMs = now }
      return g
    }
  }

  /// A new process never records: only End is offered.
  public func onLaunch(isNewProcess: Bool) -> JourneyResult {
    let loaded: JourneyRecord?
    do {
      loaded = try store.load()
    } catch {
      unreadable = true
      return fail(.storeUnreadable)
    }
    unreadable = false
    rec = loaded
    guard var r = loaded else { return ok(nil) }
    if r.status == .starting {
      if !stopTracking() {
        r.stopPending = true
        rec = r
        return ok(r)
      }
      finishUndo(r.id)
      return ok(nil)
    }
    let live = r.status == .active || r.status == .paused || r.status == .needsResume
    if !isNewProcess || !live {
      settle()
      return ok(rec)
    }
    let stopped = stopTracking()
    if !r.gaps.contains(where: { $0.toMs == nil }) {
      r.gaps.append(
        Gap(fromMs: r.lastLocationAtMs ?? r.startedAtMs, toMs: nil, reason: .processEnded))
    }
    r.status = .needsResume
    r.mode = nil
    r.pauseReason = nil
    r.needsResume = true
    r.stopPending = !stopped
    return ok(persist(r))
  }

  /// Keeps the state in memory even when saving fails; a new process offers End either way.
  private func persist(_ r: JourneyRecord) -> JourneyRecord {
    try? store.save(r)
    rec = r
    return r
  }

  /// Retries what failed earlier, in order: a tracking stop, a continue after Location Services
  /// came back, a tracking mode change. Runs at the start of every command and tick.
  private func settle(retryContinue: Bool = true) {
    guard var r = rec, r.status != .ending else { return }
    if r.stopPending {
      if !stopTracking() { return }
      if r.status == .starting {
        finishUndo(r.id)
        return
      }
      r.stopPending = false
      r = persist(r)
    }
    if !retryContinue { return }
    guard let mode = modeFor(r.access) else { return }
    let continuing = r.status == .paused && r.continuePending
    let changing = r.status == .active && r.mode != mode
    if !continuing && !changing { return }
    // Past the limit nothing is started; the next tick ends the journey.
    if clock.nowMs() >= r.deadlineMs { return }
    do {
      try tracking.requestTracking(mode: mode)
    } catch {
      return
    }
    if continuing {
      r.status = .active
      r.pauseReason = nil
      r.continuePending = false
      r.gaps = closeGaps(r)
    }
    r.mode = mode
    _ = persist(r)
  }

  private func stopTracking() -> Bool {
    do {
      try tracking.stopTracking()
      return true
    } catch {
      return false
    }
  }

  public func onAccessChanged(_ level: AccessLevel) -> JourneyResult {
    if unreadable { return fail(.storeUnreadable) }
    settle()
    guard var r = rec else { return ok(nil) }
    if level == r.access { return ok(r) }
    switch r.status {
    case .active:
      if let mode = modeFor(level) {
        // The new access is recorded even if the request fails; settle() retries the mode change.
        r.access = level
        do {
          try tracking.requestTracking(mode: mode)
        } catch {
          _ = persist(r)
          return fail(.startFailed)
        }
        r.mode = mode
        return ok(persist(r))
      }
      let stopped = stopTracking()
      r.access = level
      r.status = .paused
      r.mode = nil
      r.pauseReason = .accessReduced
      r.needsResume = true
      r.gaps.append(Gap(fromMs: clock.nowMs(), toMs: nil, reason: .accessReduced))
      r.stopPending = !stopped
      return ok(persist(r))
    case .paused:
      // Any access change while paused means no automatic continue: Resume is needed.
      r.access = level
      r.pauseReason = .accessReduced
      r.needsResume = true
      r.continuePending = false
      return ok(persist(r))
    case .needsResume:
      r.access = level
      return ok(persist(r))
    default:
      return ok(r)
    }
  }

  public func onLocationServices(_ on: Bool) -> JourneyResult {
    if unreadable { return fail(.storeUnreadable) }
    settle()
    guard var r = rec else { return ok(nil) }
    if r.status == .active && !on {
      let stopped = stopTracking()
      r.status = .paused
      r.mode = nil
      r.pauseReason = .locationServicesOff
      r.gaps.append(Gap(fromMs: clock.nowMs(), toMs: nil, reason: .locationServicesOff))
      r.stopPending = !stopped
      return ok(persist(r))
    }
    if r.status == .paused && r.pauseReason == .locationServicesOff {
      // Access is unchanged since the pause: any change would have set needsResume.
      if !on {
        if r.continuePending {
          r.continuePending = false
          return ok(persist(r))
        }
        return ok(r)
      }
      if clock.nowMs() >= r.deadlineMs { return finishEnd(r, .timeLimit) }
      // settle() just retried a pending continue and it failed again.
      if r.continuePending { return fail(.startFailed) }
      guard let mode = modeFor(r.access) else { return ok(r) }
      var pending = r
      pending.continuePending = true
      if r.stopPending {
        _ = persist(pending)
        return fail(.startFailed)
      }
      do {
        try tracking.requestTracking(mode: mode)
      } catch {
        _ = persist(pending)
        return fail(.startFailed)
      }
      r.status = .active
      r.mode = mode
      r.pauseReason = nil
      r.gaps = closeGaps(r)
      return ok(persist(r))
    }
    return ok(r)
  }

  /// A saved location arrived: remembers when, and closes an open save-failed gap.
  public func locationSaved(atMs: Int64) -> JourneyResult {
    if unreadable { return fail(.storeUnreadable) }
    guard var r = rec, r.status == .active else { return ok(rec) }
    r.lastLocationAtMs = atMs
    for i in r.gaps.indices where r.gaps[i].reason == .saveFailed && r.gaps[i].toMs == nil {
      r.gaps[i].toMs = atMs
    }
    return ok(persist(r))
  }

  /// Saving an accepted location failed (for example the key is unavailable). Tracking goes on;
  /// one gap is opened and stays open until a later save works. Only an active journey records.
  public func locationSaveFailed(atMs: Int64) -> JourneyResult {
    if unreadable { return fail(.storeUnreadable) }
    guard var r = rec, r.status == .active else { return ok(rec) }
    if r.gaps.contains(where: { $0.reason == .saveFailed && $0.toMs == nil }) { return ok(r) }
    r.gaps.append(Gap(fromMs: atMs, toMs: nil, reason: .saveFailed))
    return ok(persist(r))
  }

  public func tick(nowMs: Int64) -> JourneyResult {
    if unreadable { return fail(.storeUnreadable) }
    if let ending = rec, ending.status == .ending {
      return finishEnd(ending, ending.endReason ?? .user)
    }
    settle()
    guard let r = rec else { return ok(nil) }
    let live = r.status != .starting && r.status != .ended
    if live && nowMs >= r.deadlineMs { return finishEnd(r, .timeLimit) }
    return ok(r)
  }

  private func modeFor(_ level: AccessLevel) -> Mode? {
    switch level {
    case .always: return .full
    case .whileUsing: return .limited
    default: return nil
    }
  }

  private func fail(_ error: JourneyError) -> JourneyResult {
    return JourneyResult(error: error, state: rec)
  }

  private func ok(_ state: JourneyRecord?) -> JourneyResult {
    return JourneyResult(error: nil, state: state)
  }
}
