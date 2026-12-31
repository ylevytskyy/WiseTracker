package wisetracker.core

/** A raw location fix as the platform reports it. No ID yet. Never log these values. */
data class RawFix(
  val lat: Double,
  val lon: Double,
  val accuracyM: Double,
  val recordedWallMs: Long,
  val recordedProtectedMs: Long,
  val receivedProtectedMs: Long,
  val simulated: Boolean,
)

enum class RejectReason(val wire: String) {
  INVALID("invalid"),
  DUPLICATE("duplicate"),
  TOO_OLD("tooOld"),
  BEFORE_START("beforeStart"),
  AFTER_TIME_LIMIT("afterTimeLimit"),
  RECEIVED_AFTER_END("receivedAfterEnd"),
  RECORDED_AFTER_END("recordedAfterEnd"),
}

data class GateJourney(
  val startedAtProtectedMs: Long,
  val limitAtProtectedMs: Long,
  val endCalledAtProtectedMs: Long? = null,
)

/**
 * Accepts or rejects one raw fix against the journey. Pure. The first matching reason wins, in
 * this order: invalid, recordedAfterEnd, receivedAfterEnd, afterTimeLimit, beforeStart, tooOld,
 * duplicate. Poor accuracy is never a reason to reject.
 */
object LocationGate {
  /** A fix older than this (received minus recorded, protected clock) when it arrives is too old. */
  const val MAX_AGE_MS = 60_000L

  fun check(fix: RawFix, journey: GateJourney, isDuplicate: Boolean): RejectReason? {
    if (!fix.lat.isFinite() || !fix.lon.isFinite() || !fix.accuracyM.isFinite() ||
      Math.abs(fix.lat) > 90 || Math.abs(fix.lon) > 180 || fix.accuracyM < 0 ||
      fix.recordedProtectedMs > fix.receivedProtectedMs
    ) {
      return RejectReason.INVALID
    }
    val end = journey.endCalledAtProtectedMs
    if (end != null) {
      if (fix.recordedProtectedMs >= end) return RejectReason.RECORDED_AFTER_END
      if (fix.receivedProtectedMs >= end) return RejectReason.RECEIVED_AFTER_END
    }
    if (fix.recordedProtectedMs > journey.limitAtProtectedMs) return RejectReason.AFTER_TIME_LIMIT
    if (fix.recordedProtectedMs < journey.startedAtProtectedMs) return RejectReason.BEFORE_START
    if (fix.receivedProtectedMs - fix.recordedProtectedMs > MAX_AGE_MS) return RejectReason.TOO_OLD
    if (isDuplicate) return RejectReason.DUPLICATE
    return null
  }
}
