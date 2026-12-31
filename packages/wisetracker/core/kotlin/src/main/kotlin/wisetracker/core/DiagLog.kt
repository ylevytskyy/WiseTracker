package wisetracker.core

/** Where diagnostics lines go. Null in release builds, so nothing is formatted or written. */
interface DiagSink {
  fun log(line: String)
}

/**
 * One diagnostics line per event, key=value, for reading a real-phone test afterwards.
 * Safe by construction: no function takes or prints a latitude, longitude, altitude or distance
 * (a fix is reduced to its age and an accuracy bucket). Same lines as the Swift DiagLine.
 */
object DiagLine {
  fun processStart(pid: Int) = "event=processStart pid=$pid"

  fun journeyStart(id: String, timeLimitMs: Long, deadlineMs: Long, access: AccessLevel, mode: Mode?) =
    "event=journeyStart id=$id timeLimitMs=$timeLimitMs deadlineMs=$deadlineMs access=${access.wire} mode=${mode?.wire ?: "none"}"

  /** reason: user, limit, access, services, process (or saveFailed, trackingFailed). */
  fun status(id: String, from: Status?, to: Status, reason: String) =
    "event=status id=$id from=${from?.wire ?: "none"} to=${to.wire} reason=$reason"

  /** source: receiver (Android broadcast) or callback (iOS delegate). */
  fun delivery(source: String, batch: Int) = "event=delivery source=$source batch=$batch"

  /** save: the save reason (first, moved, stillInterval, last), skipped or failed. */
  fun fixAccepted(fix: RawFix, save: String, movement: Movement, saved: Int) =
    "event=fix result=accepted save=$save ${fixFields(fix, movement, saved)}"

  fun fixRejected(fix: RawFix, reason: String, movement: Movement, saved: Int) =
    "event=fix result=rejected reason=$reason ${fixFields(fix, movement, saved)}"

  private fun fixFields(fix: RawFix, movement: Movement, saved: Int) =
    "ageMs=${fix.receivedProtectedMs - fix.recordedProtectedMs} acc=${bucket(fix.accuracyM)} movement=${movement.wire} saved=$saved"

  private fun bucket(accuracyM: Double) =
    when {
      accuracyM <= 10 -> "<=10"
      accuracyM <= 50 -> "<=50"
      else -> ">50"
    }

  fun limitAlarm(nowMs: Long, deadlineMs: Long) = "event=limitAlarm nowMs=$nowMs deadlineMs=$deadlineMs"

  /** result: due or notDue. */
  fun deadlineCheck(where: String, nowMs: Long, deadlineMs: Long, result: String) =
    "event=deadlineCheck where=$where nowMs=$nowMs deadlineMs=$deadlineMs result=$result"

  /** state: start or stop. */
  fun service(state: String) = "event=service state=$state"

  fun locationRequest(state: String, mode: Mode?) =
    "event=locationRequest state=$state" + (mode?.let { " mode=${it.wire}" } ?: "")

  /** The moving watchdog found no fix since it was armed and started the location stream over. */
  fun movingWatchdogRestart() = "event=movingWatchdog action=restartStream"

  fun activityRecognitionPermissionMissing() = "event=activityRecognition state=permissionMissing"

  fun inboxDrop(dropped: Int, max: Int) = "event=inboxDrop dropped=$dropped max=$max"

  fun error(journeyId: String?, code: String) = "event=error id=${journeyId ?: "none"} code=$code"

  /** Why the journey changed status, from the new record (and the old one when it recovered). */
  fun statusReason(before: JourneyRecord?, after: JourneyRecord): String =
    when {
      after.endReason == EndReason.TIME_LIMIT -> "limit"
      after.endReason == EndReason.USER -> "user"
      after.pauseReason != null -> reasonWire(after.pauseReason)
      before?.pauseReason != null -> reasonWire(before.pauseReason)
      else -> "user"
    }

  private fun reasonWire(r: Reason) =
    when (r) {
      Reason.ACCESS_REDUCED -> "access"
      Reason.LOCATION_SERVICES_OFF -> "services"
      Reason.PROCESS_ENDED -> "process"
      Reason.SAVE_FAILED -> "saveFailed"
      Reason.TRACKING_FAILED -> "trackingFailed"
    }
}
