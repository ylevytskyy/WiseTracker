package wisetracker.core

/** Saves one accepted fix, encrypted, before anyone is told about it. Never log the fix. */
interface FixSaver {
  /** Throws (any exception) when the fix could not be saved. */
  fun save(fix: RawFix, owner: String, journeyId: String, savedAtMs: Long)

  /** How many locations this journey has saved (0 if it can't be told). */
  fun count(owner: String, journeyId: String): Int
}

/** What the host app hears about. No coordinates ever. */
interface TrackerEvents {
  fun status(record: JourneyRecord)

  /** recordedAtMs is the phone's wall-clock time; ageMs is how old the fix was on arrival. */
  fun location(journeyId: String, count: Int, recordedAtMs: Long, ageMs: Long)

  fun gap(journeyId: String, gap: Gap)

  fun delayed(journeyId: String, sinceMs: Long)

  /** A stable code (for example SAVE_FAILED) for something that went wrong without a command failing. */
  fun error(journeyId: String, code: String)
}

/**
 * Joins the journey core, the sampler, the saver and the events. Pure logic over ports; the
 * platform tracker feeds it fixes and timer ticks. Call everything from one thread. Same design
 * and same cases as the Swift JourneyRunner.
 */
class JourneyRunner(
  private val core: JourneyCore,
  private val clock: ProtectedClock,
  private val saver: FixSaver,
  private val events: TrackerEvents,
  /** Diagnostics lines; null (release builds) logs nothing. */
  private val diag: DiagSink? = null
) {
  private var state: JourneyRecord? = null
  private var sampler: Sampler? = null
  private var savedCount = 0
  private var reportedGaps: List<Gap> = emptyList()

  /** The latest known journey state (null when there is none). */
  val current: JourneyRecord?
    get() = state

  val savedLocationCount: Int
    get() = savedCount

  fun start(
    id: String,
    owner: String,
    timeLimitMs: Long,
    maxLimitMs: Long,
    accessLevel: AccessLevel,
    timeSource: String
  ): JourneyResult {
    val result = observe(core.start(id, owner, timeLimitMs, maxLimitMs, accessLevel, timeSource))
    val r = result.state
    if (diag != null && result.error == null && r != null && r.id == id) {
      diag.log(DiagLine.journeyStart(r.id, r.timeLimitMs, r.deadlineMs, accessLevel, r.mode))
    }
    result.error?.let { diag?.log(DiagLine.error(id, it.name)) }
    return result
  }

  fun end(id: String): JourneyResult {
    if (state?.id == id) closeIntake(clock.nowMs())
    return observe(core.end(id))
  }

  fun resume(id: String): JourneyResult = observe(core.resume(id))

  /** First thing in every process. A new process never records. */
  fun onLaunch(isNewProcess: Boolean): JourneyResult = observe(core.onLaunch(isNewProcess))

  /**
   * The system's state after any change. While Location Services is off its access is not passed
   * on, because a reading taken then is not a reduction of access. Once it is back on, the access
   * is compared with the access saved at the pause: unchanged continues by itself.
   */
  fun onSystemState(locationServicesOn: Boolean, level: AccessLevel): JourneyResult {
    if (!locationServicesOn) return onLocationServices(false)
    onAccessChanged(level)
    return onLocationServices(true)
  }

  /** The platform could not start or keep location updates: pause with a gap and report TRACKING_FAILED. */
  fun onTrackingFailed(): JourneyResult {
    val wasActive = state?.status == Status.ACTIVE
    val result = observe(core.onTrackingFailed())
    if (wasActive && result.state?.status == Status.PAUSED) {
      state?.let {
        events.error(it.id, "TRACKING_FAILED")
        diag?.log(DiagLine.error(it.id, "TRACKING_FAILED"))
      }
    }
    return result
  }

  fun onAccessChanged(level: AccessLevel): JourneyResult = observe(core.onAccessChanged(level))

  fun onLocationServices(on: Boolean): JourneyResult = observe(core.onLocationServices(on))

  /** Call on a timer and after every fix: ends the journey at its time limit and reports delays. */
  fun tick(where: String = "timer"): JourneyResult {
    val now = clock.nowMs()
    val r0 = state
    if (diag != null && r0 != null && (r0.status == Status.ACTIVE || r0.status == Status.PAUSED || r0.status == Status.NEEDS_RESUME)) {
      val due = now >= r0.deadlineMs
      // The one-second timer is logged only when it finds the deadline passed.
      if (due || where != "timer") diag.log(DiagLine.deadlineCheck(where, now, r0.deadlineMs, if (due) "due" else "notDue"))
    }
    if (r0 != null &&
      (r0.status == Status.ACTIVE || r0.status == Status.PAUSED || r0.status == Status.NEEDS_RESUME) &&
      now >= r0.deadlineMs
    ) {
      closeIntake(now)
    }
    val result = observe(core.tick(now))
    val r = state
    val s = sampler
    if (r != null && r.status == Status.ACTIVE && s != null) {
      for (e in s.tick(now, true)) {
        if (e.kind == SamplerEvent.Kind.DELAYED) events.delayed(r.id, e.sinceMs)
      }
    }
    return result
  }

  /** From now on no new fix is accepted; the last fresh fix that was skipped is saved first. */
  private fun closeIntake(now: Long) {
    val s = sampler ?: return
    val r = state ?: return
    s.endCalled(now)
    s.finish()?.let { persist(it.fix, r) }
  }

  /** One fix from the platform. Dropped unless the journey is recording. */
  fun onFix(fix: RawFix) {
    val r = state
    val s = sampler
    if (r == null || s == null || r.status != Status.ACTIVE) {
      diag?.log(DiagLine.fixRejected(fix, "notRecording", s?.movement ?: Movement.MOVING, savedCount))
      return
    }
    when (val d = s.accept(fix)) {
      is Decision.Save -> {
        val ok = persist(fix, r)
        diag?.log(DiagLine.fixAccepted(fix, if (ok) d.reason.wire else "failed", s.movement, savedCount))
      }
      is Decision.Skip -> diag?.log(DiagLine.fixAccepted(fix, "skipped", s.movement, savedCount))
      is Decision.Reject -> diag?.log(DiagLine.fixRejected(fix, d.reason.wire, s.movement, savedCount))
    }
  }

  private fun persist(fix: RawFix, r: JourneyRecord): Boolean {
    val now = clock.nowMs()
    try {
      saver.save(fix, r.owner, r.id, now)
    } catch (e: Exception) {
      observe(core.locationSaveFailed(now))
      events.error(r.id, "SAVE_FAILED")
      diag?.log(DiagLine.error(r.id, "SAVE_FAILED"))
      return false
    }
    savedCount += 1
    observe(core.locationSaved(fix.recordedProtectedMs))
    events.location(r.id, savedCount, fix.recordedWallMs, now - fix.recordedProtectedMs)
    return true
  }

  private fun observe(result: JourneyResult): JourneyResult {
    val before = state
    state = result.state
    val r = state
    if (r == null) {
      sampler = null
      return result
    }
    if (before?.id != r.id) savedCount = saver.count(r.owner, r.id)
    if (r.status == Status.ACTIVE && (sampler == null || before?.status != Status.ACTIVE || before.id != r.id)) {
      val fresh = before?.id != r.id
      sampler = Sampler(if (fresh) r.startedAtMs else clock.nowMs(), r.deadlineMs)
    } else if (r.status != Status.ACTIVE) {
      sampler = null
    }
    if (before?.id != r.id) reportedGaps = emptyList()
    for ((i, g) in r.gaps.withIndex()) {
      if (i >= reportedGaps.size || reportedGaps[i] != g) events.gap(r.id, g)
    }
    reportedGaps = r.gaps
    if (before == null || signature(r) != signature(before)) {
      events.status(r)
      if (before?.status != r.status || before.id != r.id) {
        diag?.log(DiagLine.status(r.id, if (before?.id == r.id) before.status else null, r.status, DiagLine.statusReason(before, r)))
      }
    }
    return result
  }

  private fun signature(r: JourneyRecord): String =
    "${r.id}|${r.status}|${r.mode}|${r.pauseReason}|${r.needsResume}|${r.gaps.size}|" +
      "${r.gaps.count { it.toMs != null }}|${r.endReason}"
}
