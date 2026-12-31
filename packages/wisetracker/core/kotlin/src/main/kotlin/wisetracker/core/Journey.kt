package wisetracker.core

/**
 * The journey state machine. Pure logic: every effect goes through a port.
 * Call onLaunch first thing in every process.
 */
class JourneyCore(
  private val clock: ProtectedClock,
  private val store: JourneyStore,
  private val keys: KeyPort,
  private val tracking: TrackingPort,
  private val space: SpaceCheck,
  private val isRelease: Boolean
) {
  private var rec: JourneyRecord? = null
  private var unreadable = false

  companion object {
    /** Time sources a release build may start with. Empty until milestone 2 adds "trusted". */
    val RELEASE_TIME_SOURCES: Set<String> = emptySet()
  }

  fun start(
    id: String,
    owner: String,
    timeLimitMs: Long,
    maxLimitMs: Long,
    accessLevel: AccessLevel,
    timeSource: String
  ): JourneyResult {
    if (unreadable) return fail(JourneyError.STORE_UNREADABLE)
    settle()
    if (rec?.status == Status.STARTING) return fail(JourneyError.START_FAILED)
    // Release builds accept only trusted time sources; none exists until milestone 2.
    if (isRelease && timeSource !in RELEASE_TIME_SOURCES) return fail(JourneyError.DEV_TIME_SOURCE_IN_RELEASE)
    if (timeLimitMs <= 0 || timeLimitMs > maxLimitMs) return fail(JourneyError.INVALID_TIME_LIMIT)
    val current = rec
    if (current != null) {
      if (current.id == id) {
        val same =
          current.owner == owner && current.timeLimitMs == timeLimitMs &&
            current.maxLimitMs == maxLimitMs && current.timeSource == timeSource
        return if (same) ok(current) else fail(JourneyError.ID_CONFLICT)
      }
      if (current.status != Status.ENDED) return fail(JourneyError.ALREADY_ACTIVE)
    }
    val mode = modeFor(accessLevel) ?: return fail(JourneyError.ACCESS_DENIED)
    if (!space.endSpaceReserved()) return fail(JourneyError.NO_SPACE)
    val now = clock.nowMs()
    val starting =
      JourneyRecord(
        id, owner, timeLimitMs, maxLimitMs, timeSource, accessLevel, Status.STARTING, null, null,
        false, now, now + timeLimitMs, null, emptyList(), null
      )
    try {
      store.save(starting)
    } catch (e: PortFailure) {
      return fail(JourneyError.START_FAILED)
    }
    var keyMade = false
    var tracked = false
    try {
      keys.createKey(id)
      keyMade = true
      tracking.requestTracking(mode)
      tracked = true
      val active = starting.copy(status = Status.ACTIVE, mode = mode)
      store.save(active)
      rec = active
      return ok(active)
    } catch (e: PortFailure) {
      undoStart(starting, keyMade, tracked)
      return fail(JourneyError.START_FAILED)
    }
  }

  /**
   * Undoes a failed start. If tracking cannot be stopped, the key and the starting record stay,
   * so a later event or launch retries the undo.
   */
  private fun undoStart(starting: JourneyRecord, keyMade: Boolean, tracked: Boolean) {
    if (tracked && !stopTracking()) {
      rec = starting.copy(stopPending = true)
      return
    }
    if (keyMade) runCatching { keys.destroyKey(starting.id) }
    runCatching { store.clear() }
  }

  private fun finishUndo(id: String) {
    runCatching { keys.destroyKey(id) }
    runCatching { store.clear() }
    rec = null
  }

  fun end(id: String): JourneyResult {
    if (unreadable) return fail(JourneyError.STORE_UNREADABLE)
    settle()
    val r = rec
    if (r == null || r.id != id || r.status == Status.STARTING) return fail(JourneyError.NOT_FOUND)
    return finishEnd(r, EndReason.USER)
  }

  /** Tracking stays off until the end is saved; a failure leaves the journey ending. */
  private fun finishEnd(r: JourneyRecord, reason: EndReason): JourneyResult {
    if (r.status == Status.ENDED) return ok(r)
    val base =
      if (r.status == Status.ENDING) r
      else r.copy(status = Status.ENDING, mode = null, pauseReason = null, endReason = reason)
    val stopped = stopTracking()
    val ending = base.copy(stopPending = !stopped)
    rec = ending
    if (!stopped) return fail(JourneyError.END_FAILED)
    val ended = ending.copy(status = Status.ENDED, needsResume = false)
    try {
      store.save(ended)
    } catch (e: PortFailure) {
      return fail(JourneyError.END_FAILED)
    }
    // The key stays: the saved locations must remain readable after the end. Keys are destroyed
    // only by a start undo and by deletion (a later milestone).
    rec = ended
    return ok(ended)
  }

  fun resume(id: String): JourneyResult {
    if (unreadable) return fail(JourneyError.STORE_UNREADABLE)
    settle(retryContinue = false)
    val r = rec
    if (r == null || r.id != id || r.status == Status.STARTING) return fail(JourneyError.NOT_FOUND)
    if (r.status == Status.ACTIVE) return ok(r)
    if (r.status != Status.PAUSED || !(r.needsResume || r.continuePending)) {
      return fail(JourneyError.NOT_RESUMABLE)
    }
    if (r.stopPending) return fail(JourneyError.START_FAILED)
    // Never turn tracking on past the time limit: end instead.
    if (clock.nowMs() >= r.deadlineMs) return finishEnd(r, EndReason.TIME_LIMIT)
    val mode = modeFor(r.access) ?: return fail(JourneyError.ACCESS_DENIED)
    try {
      tracking.requestTracking(mode)
    } catch (e: PortFailure) {
      return fail(JourneyError.START_FAILED)
    }
    return ok(
      persist(
        r.copy(
          status = Status.ACTIVE, mode = mode, pauseReason = null, needsResume = false,
          continuePending = false, gaps = closeGap(r)
        )
      )
    )
  }

  private fun closeGap(r: JourneyRecord): List<Gap> {
    val now = clock.nowMs()
    return r.gaps.map { if (it.toMs == null) it.copy(toMs = now) else it }
  }

  /** A new process never records: only End is offered. */
  fun onLaunch(isNewProcess: Boolean): JourneyResult {
    val r =
      try {
        store.load()
      } catch (e: PortFailure) {
        unreadable = true
        return fail(JourneyError.STORE_UNREADABLE)
      }
    unreadable = false
    rec = r
    if (r == null) return ok(null)
    if (r.status == Status.STARTING) {
      if (!stopTracking()) {
        rec = r.copy(stopPending = true)
        return ok(rec)
      }
      finishUndo(r.id)
      return ok(null)
    }
    val live = r.status == Status.ACTIVE || r.status == Status.PAUSED || r.status == Status.NEEDS_RESUME
    if (!isNewProcess || !live) {
      settle()
      return ok(rec)
    }
    val stopped = stopTracking()
    val open = r.gaps.any { it.toMs == null }
    val gaps =
      if (open) r.gaps
      else r.gaps + Gap(r.lastLocationAtMs ?: r.startedAtMs, null, Reason.PROCESS_ENDED)
    val next =
      r.copy(
        status = Status.NEEDS_RESUME, mode = null, pauseReason = null, needsResume = true,
        gaps = gaps, stopPending = !stopped
      )
    return ok(persist(next))
  }

  /** Keeps the state in memory even when saving fails; a new process offers End either way. */
  private fun persist(r: JourneyRecord): JourneyRecord {
    runCatching { store.save(r) }
    rec = r
    return r
  }

  /**
   * Retries what failed earlier, in order: a tracking stop, a continue after Location Services
   * came back, a tracking mode change. Runs at the start of every command and tick.
   */
  private fun settle(retryContinue: Boolean = true) {
    var r = rec ?: return
    if (r.status == Status.ENDING) return
    if (r.stopPending) {
      if (!stopTracking()) return
      if (r.status == Status.STARTING) {
        finishUndo(r.id)
        return
      }
      r = persist(r.copy(stopPending = false))
    }
    if (!retryContinue) return
    val mode = modeFor(r.access) ?: return
    val continuing = r.status == Status.PAUSED && r.continuePending
    val changing = r.status == Status.ACTIVE && r.mode != mode
    if (!continuing && !changing) return
    // Past the limit nothing is started; the next tick ends the journey.
    if (clock.nowMs() >= r.deadlineMs) return
    try {
      tracking.requestTracking(mode)
    } catch (e: PortFailure) {
      return
    }
    persist(
      if (continuing) {
        r.copy(status = Status.ACTIVE, mode = mode, pauseReason = null, continuePending = false, gaps = closeGap(r))
      } else {
        r.copy(mode = mode)
      }
    )
  }

  private fun stopTracking(): Boolean =
    try {
      tracking.stopTracking()
      true
    } catch (e: PortFailure) {
      false
    }

  fun onAccessChanged(level: AccessLevel): JourneyResult {
    if (unreadable) return fail(JourneyError.STORE_UNREADABLE)
    settle()
    val r = rec ?: return ok(null)
    if (level == r.access) return ok(r)
    return when (r.status) {
      Status.ACTIVE -> {
        val mode = modeFor(level)
        if (mode != null) {
          // The new access is recorded even if the request fails; settle() retries the mode change.
          return try {
            tracking.requestTracking(mode)
            ok(persist(r.copy(access = level, mode = mode)))
          } catch (e: PortFailure) {
            persist(r.copy(access = level))
            fail(JourneyError.START_FAILED)
          }
        }
        val stopped = stopTracking()
        val gap = Gap(clock.nowMs(), null, Reason.ACCESS_REDUCED)
        ok(
          persist(
            r.copy(
              access = level, status = Status.PAUSED, mode = null, pauseReason = Reason.ACCESS_REDUCED,
              needsResume = true, gaps = r.gaps + gap, stopPending = !stopped
            )
          )
        )
      }
      // Any access change while paused means no automatic continue: Resume is needed.
      Status.PAUSED ->
        ok(
          persist(
            r.copy(
              access = level, pauseReason = Reason.ACCESS_REDUCED, needsResume = true,
              continuePending = false
            )
          )
        )
      Status.NEEDS_RESUME -> ok(persist(r.copy(access = level)))
      else -> ok(r)
    }
  }

  fun onLocationServices(on: Boolean): JourneyResult {
    if (unreadable) return fail(JourneyError.STORE_UNREADABLE)
    settle()
    val r = rec ?: return ok(null)
    if (r.status == Status.ACTIVE && !on) {
      val stopped = stopTracking()
      val gap = Gap(clock.nowMs(), null, Reason.LOCATION_SERVICES_OFF)
      return ok(
        persist(
          r.copy(
            status = Status.PAUSED, mode = null, pauseReason = Reason.LOCATION_SERVICES_OFF,
            gaps = r.gaps + gap, stopPending = !stopped
          )
        )
      )
    }
    if (r.status == Status.PAUSED && r.pauseReason == Reason.LOCATION_SERVICES_OFF) {
      // Access is unchanged since the pause: any change would have set needsResume.
      if (!on) return if (r.continuePending) ok(persist(r.copy(continuePending = false))) else ok(r)
      if (clock.nowMs() >= r.deadlineMs) return finishEnd(r, EndReason.TIME_LIMIT)
      // settle() just retried a pending continue and it failed again.
      if (r.continuePending) return fail(JourneyError.START_FAILED)
      val pending = r.copy(continuePending = true)
      val mode = modeFor(r.access) ?: return ok(r)
      if (r.stopPending) {
        persist(pending)
        return fail(JourneyError.START_FAILED)
      }
      return try {
        tracking.requestTracking(mode)
        ok(persist(r.copy(status = Status.ACTIVE, mode = mode, pauseReason = null, gaps = closeGap(r))))
      } catch (e: PortFailure) {
        persist(pending)
        fail(JourneyError.START_FAILED)
      }
    }
    return ok(r)
  }

  /**
   * The platform could not start or keep location updates after the request was accepted (for
   * example the foreground service refused to start). An active journey pauses with a gap and
   * needs Resume; it never stays active without tracking.
   */
  fun onTrackingFailed(): JourneyResult {
    if (unreadable) return fail(JourneyError.STORE_UNREADABLE)
    val r = rec
    if (r == null || r.status != Status.ACTIVE) return ok(rec)
    val stopped = stopTracking()
    val gap = Gap(clock.nowMs(), null, Reason.TRACKING_FAILED)
    return ok(
      persist(
        r.copy(
          status = Status.PAUSED, mode = null, pauseReason = Reason.TRACKING_FAILED, needsResume = true,
          gaps = r.gaps + gap, stopPending = !stopped
        )
      )
    )
  }

  /** A saved location arrived: remembers when, and closes an open save-failed gap. */
  fun locationSaved(atMs: Long): JourneyResult {
    if (unreadable) return fail(JourneyError.STORE_UNREADABLE)
    val r = rec
    if (r == null || r.status != Status.ACTIVE) return ok(rec)
    val gaps =
      r.gaps.map { if (it.reason == Reason.SAVE_FAILED && it.toMs == null) it.copy(toMs = atMs) else it }
    return ok(persist(r.copy(lastLocationAtMs = atMs, gaps = gaps)))
  }

  /**
   * Saving an accepted location failed (for example the key is unavailable). Tracking goes on;
   * one gap is opened and stays open until a later save works. Only an active journey records.
   */
  fun locationSaveFailed(atMs: Long): JourneyResult {
    if (unreadable) return fail(JourneyError.STORE_UNREADABLE)
    val r = rec
    if (r == null || r.status != Status.ACTIVE) return ok(rec)
    if (r.gaps.any { it.reason == Reason.SAVE_FAILED && it.toMs == null }) return ok(r)
    return ok(persist(r.copy(gaps = r.gaps + Gap(atMs, null, Reason.SAVE_FAILED))))
  }

  fun tick(nowMs: Long): JourneyResult {
    if (unreadable) return fail(JourneyError.STORE_UNREADABLE)
    val ending = rec
    if (ending != null && ending.status == Status.ENDING) {
      return finishEnd(ending, ending.endReason ?: EndReason.USER)
    }
    settle()
    val r = rec ?: return ok(null)
    val live = r.status != Status.STARTING && r.status != Status.ENDED
    if (live && nowMs >= r.deadlineMs) return finishEnd(r, EndReason.TIME_LIMIT)
    return ok(r)
  }

  private fun modeFor(level: AccessLevel): Mode? =
    when (level) {
      AccessLevel.ALWAYS -> Mode.FULL
      AccessLevel.WHILE_USING -> Mode.LIMITED
      else -> null
    }

  private fun fail(error: JourneyError) = JourneyResult(error, rec)

  private fun ok(state: JourneyRecord?) = JourneyResult(null, state)
}
