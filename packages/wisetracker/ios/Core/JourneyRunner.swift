import Foundation

/// Saves one accepted fix, encrypted, before anyone is told about it. Never log the fix.
public protocol FixSaver {
  func save(_ fix: RawFix, owner: String, journeyId: String, savedAtMs: Int64) throws
  /// How many locations this journey has saved (0 if it can't be told).
  func count(owner: String, journeyId: String) -> Int
}

/// What the host app hears about. No coordinates ever.
public protocol TrackerEvents: AnyObject {
  func status(_ record: JourneyRecord)
  /// recordedAtMs is the phone's wall-clock time; ageMs is how old the fix was on arrival.
  func location(journeyId: String, count: Int, recordedAtMs: Int64, ageMs: Int64)
  func gap(journeyId: String, gap: Gap)
  func delayed(journeyId: String, sinceMs: Int64)
  /// A stable code (for example SAVE_FAILED) for something that went wrong without a command failing.
  func error(journeyId: String, code: String)
}

/// Joins the journey core, the sampler, the saver and the events. Pure logic over ports; the
/// platform tracker feeds it fixes and timer ticks. Call everything from one thread.
public final class JourneyRunner {
  private let core: JourneyCore
  private let clock: ProtectedClock
  private let saver: FixSaver
  private let events: TrackerEvents
  /// Diagnostics lines; nil (release builds) logs nothing.
  private let diag: DiagSink?
  private var state: JourneyRecord?
  private var sampler: Sampler?
  private var savedCount = 0

  public init(
    core: JourneyCore, clock: ProtectedClock, saver: FixSaver, events: TrackerEvents, diag: DiagSink? = nil
  ) {
    self.diag = diag
    self.core = core
    self.clock = clock
    self.saver = saver
    self.events = events
  }

  public func start(
    id: String, owner: String, timeLimitMs: Int64, maxLimitMs: Int64, accessLevel: AccessLevel,
    timeSource: String
  ) -> JourneyResult {
    let result = core.start(
      id: id, owner: owner, timeLimitMs: timeLimitMs, maxLimitMs: maxLimitMs,
      accessLevel: accessLevel, timeSource: timeSource)
    observe(result)
    if let d = diag {
      if let e = result.error {
        d.log(DiagLine.error(journeyId: id, code: e.rawValue))
      } else if let r = result.state, r.id == id {
        d.log(
          DiagLine.journeyStart(
            id: r.id, timeLimitMs: r.timeLimitMs, deadlineMs: r.deadlineMs, access: accessLevel, mode: r.mode))
      }
    }
    return result
  }

  /// The latest known journey state (nil when there is none).
  public var current: JourneyRecord? { return state }
  public var savedLocationCount: Int { return savedCount }

  public func end(id: String) -> JourneyResult {
    if state?.id == id { closeIntake(clock.nowMs()) }
    let result = core.end(id: id)
    observe(result)
    return result
  }

  public func resume(id: String) -> JourneyResult {
    let result = core.resume(id: id)
    observe(result)
    return result
  }

  /// First thing in every process. A new process never records.
  public func onLaunch(isNewProcess: Bool) -> JourneyResult {
    let result = core.onLaunch(isNewProcess: isNewProcess)
    observe(result)
    return result
  }

  /// The system's state after any change. While Location Services is off iOS reports access as
  /// denied, which is not a reduction of access, so the access is not passed on until it is back on.
  /// Then it is compared with the access saved at the pause: unchanged continues by itself.
  public func onSystemState(locationServicesOn: Bool, level: AccessLevel) -> JourneyResult {
    if !locationServicesOn { return onLocationServices(false) }
    _ = onAccessChanged(level)
    return onLocationServices(true)
  }

  public func onAccessChanged(_ level: AccessLevel) -> JourneyResult {
    let result = core.onAccessChanged(level)
    observe(result)
    return result
  }

  public func onLocationServices(_ on: Bool) -> JourneyResult {
    let result = core.onLocationServices(on)
    observe(result)
    return result
  }

  /// Call on a timer and after every fix: ends the journey at its time limit and reports delays.
  public func tick(where place: String = "timer") -> JourneyResult {
    let now = clock.nowMs()
    if let d = diag, let r = state, r.status == .active || r.status == .paused || r.status == .needsResume {
      let due = now >= r.deadlineMs
      // The one-second timer is logged only when it finds the deadline passed.
      if due || place != "timer" {
        d.log(DiagLine.deadlineCheck(where: place, nowMs: now, deadlineMs: r.deadlineMs, result: due ? "due" : "notDue"))
      }
    }
    if let r = state, r.status == .active || r.status == .paused || r.status == .needsResume,
      now >= r.deadlineMs
    {
      closeIntake(now)
    }
    let result = core.tick(nowMs: now)
    observe(result)
    if let r = state, r.status == .active, let s = sampler {
      for e in s.tick(nowMs: now, recordingKnown: true) where e.kind == .delayed {
        events.delayed(journeyId: r.id, sinceMs: e.sinceMs)
      }
    }
    return result
  }

  /// From now on no new fix is accepted; the last fresh fix that was skipped is saved first.
  private func closeIntake(_ now: Int64) {
    guard let s = sampler, let r = state else { return }
    s.endCalled(atProtectedMs: now)
    if let last = s.finish() { persist(last.fix, r) }
  }

  /// One fix from the platform. Dropped unless the journey is recording.
  public func onFix(_ fix: RawFix) {
    guard let r = state, r.status == .active, let s = sampler else {
      diag?.log(DiagLine.fixRejected(fix, reason: "notRecording", movement: sampler?.movement ?? .moving, saved: savedCount))
      return
    }
    switch s.accept(fix) {
    case .save(let reason):
      let ok = persist(fix, r)
      diag?.log(DiagLine.fixAccepted(fix, save: ok ? reason.rawValue : "failed", movement: s.movement, saved: savedCount))
    case .skip:
      diag?.log(DiagLine.fixAccepted(fix, save: "skipped", movement: s.movement, saved: savedCount))
    case .reject(let reason):
      diag?.log(DiagLine.fixRejected(fix, reason: reason.rawValue, movement: s.movement, saved: savedCount))
    }
  }

  @discardableResult
  private func persist(_ fix: RawFix, _ r: JourneyRecord) -> Bool {
    let now = clock.nowMs()
    do {
      try saver.save(fix, owner: r.owner, journeyId: r.id, savedAtMs: now)
    } catch {
      observe(core.locationSaveFailed(atMs: now))
      events.error(journeyId: r.id, code: "SAVE_FAILED")
      diag?.log(DiagLine.error(journeyId: r.id, code: "SAVE_FAILED"))
      return false
    }
    savedCount += 1
    observe(core.locationSaved(atMs: fix.recordedProtectedMs))
    events.location(
      journeyId: r.id, count: savedCount, recordedAtMs: fix.recordedWallMs,
      ageMs: now - fix.recordedProtectedMs)
    return true
  }

  private func observe(_ result: JourneyResult) {
    let before = state
    state = result.state
    guard let r = state else {
      sampler = nil
      return
    }
    if before?.id != r.id { savedCount = saver.count(owner: r.owner, journeyId: r.id) }
    if r.status == .active && (sampler == nil || before?.status != .active || before?.id != r.id) {
      let fresh = before?.id != r.id
      sampler = Sampler(
        startedAtProtectedMs: fresh ? r.startedAtMs : clock.nowMs(), limitAtProtectedMs: r.deadlineMs)
    } else if r.status != .active {
      sampler = nil
    }
    if before?.id != r.id { reportedGaps = [] }
    for (i, g) in r.gaps.enumerated() where i >= reportedGaps.count || reportedGaps[i] != g {
      events.gap(journeyId: r.id, gap: g)
    }
    reportedGaps = r.gaps
    if signature(r) != before.map(signature) {
      events.status(r)
      if before?.status != r.status || before?.id != r.id {
        diag?.log(
          DiagLine.status(
            id: r.id, from: before?.id == r.id ? before?.status : nil, to: r.status,
            reason: DiagLine.statusReason(before: before, after: r)))
      }
    }
  }

  private var reportedGaps: [Gap] = []

  private func signature(_ r: JourneyRecord) -> String {
    return "\(r.id)|\(r.status)|\(String(describing: r.mode))|\(String(describing: r.pauseReason))|\(r.needsResume)|\(r.gaps.count)|\(r.gaps.filter { $0.toMs != nil }.count)|\(String(describing: r.endReason))"
  }
}
