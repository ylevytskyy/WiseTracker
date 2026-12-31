package wisetracker.core

/**
 * Feeds fixes that arrived from the platform to the journey runner, in order. Whenever no journey
 * is recording after a delivery, the platform updates are asked to stop, so a registration left over
 * from a dead process or a finished journey cannot wake the app forever.
 */
class FixIntake(
  private val runner: JourneyRunner,
  private val stopTracking: () -> Unit,
  /** Runs after each fix (timer, alarm and service upkeep). */
  private val afterFix: () -> Unit = {}
) {
  fun onFixes(fixes: List<RawFix>) {
    for (fix in fixes) {
      runner.onFix(fix)
      runner.tick("fix")
      afterFix()
    }
    if (fixes.isNotEmpty() && runner.current?.status != Status.ACTIVE) stopTracking()
  }
}

/** Removes the platform updates; a failure is logged and tried once more. */
object UpdatesRemoval {
  /** attempt starts one removal and calls the given function if it fails. */
  fun remove(diag: DiagSink?, attempt: ((Throwable) -> Unit) -> Unit) {
    var retried = false
    fun fail(e: Throwable) {
      diag?.log(DiagLine.locationRequest("stopFailed", null))
      if (!retried) {
        retried = true
        attempt(::fail)
      }
    }
    attempt(::fail)
  }
}
