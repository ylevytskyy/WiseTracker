package wisetracker.core

/** Turns the Android location permissions into the core's access level. Coarse-only is approximate. */
object AccessMapper {
  fun level(fine: Boolean, coarse: Boolean, background: Boolean): AccessLevel =
    when {
      fine && background -> AccessLevel.ALWAYS
      fine -> AccessLevel.WHILE_USING
      coarse -> AccessLevel.APPROXIMATE
      else -> AccessLevel.NONE
    }
}

/**
 * While Using access cannot start or resume tracking from the background, so limited mode is only
 * turned on while the app is open. The core retries until it works.
 */
object TrackingGate {
  fun allows(mode: Mode, appIsActive: Boolean): Boolean = mode == Mode.FULL || appIsActive
}

/**
 * Puts a fix's recorded time on the protected clock, from how old it was on arrival by the wall
 * clock. Only the fix's age comes from the wall clock, so a wrong date setting can't shift a
 * journey's limit; at worst a fix looks too old or invalid and the gate rejects it.
 */
object FixTiming {
  /** Recording times up to 2 s in the future count as "just now" (clock jitter between sources). */
  const val JITTER_TOLERANCE_MS = 2000L

  fun recordedProtectedMs(receivedProtectedMs: Long, receivedWallMs: Long, recordedWallMs: Long): Long {
    var age = receivedWallMs - recordedWallMs
    if (age < 0 && age > -JITTER_TOLERANCE_MS) age = 0
    return receivedProtectedMs - age
  }
}
