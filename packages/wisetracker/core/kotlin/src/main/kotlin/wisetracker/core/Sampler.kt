package wisetracker.core

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class SaveReason(val wire: String) { FIRST("first"), MOVED("moved"), STILL_INTERVAL("stillInterval"), LAST("last") }

data class FinishedFix(val fix: RawFix, val reason: SaveReason)

enum class Movement(val wire: String) { MOVING("moving"), STILL("still") }

sealed class Decision {
  data class Save(val reason: SaveReason) : Decision()
  object Skip : Decision()
  data class Reject(val reason: RejectReason) : Decision()
}

/** sinceMs is when the unbroken stretch began: the last accepted location's arrival, or the journey start. */
data class SamplerEvent(val kind: Kind, val sinceMs: Long) {
  enum class Kind(val wire: String) { DELAYED("delayed"), GAP("gap") }
}

/** Mean earth radius in metres used for every distance. */
const val EARTH_RADIUS_METERS = 6_371_008.8

fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
  val p1 = lat1 * Math.PI / 180
  val p2 = lat2 * Math.PI / 180
  val dp = p2 - p1
  val dl = (lon2 - lon1) * Math.PI / 180
  val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
  return 2 * EARTH_RADIUS_METERS * asin(minOf(1.0, sqrt(a)))
}

/**
 * Decides which accepted locations to save, tracks moving or still, and reports delays and gaps.
 * Pure: all times are protected-clock ms passed in. One instance per journey.
 */
class Sampler(startedAtProtectedMs: Long, limitAtProtectedMs: Long) {
  companion object {
    const val MIN_DISTANCE_M = 30.0
    const val MIN_INTERVAL_MS = 5_000L
    const val STILL_AFTER_MS = 300_000L
    const val STILL_INTERVAL_MS = 300_000L
    const val DELAYED_AFTER_MS = 120_000L
  }

  var movement: Movement = Movement.MOVING
    private set
  private var journey = GateJourney(startedAtProtectedMs, limitAtProtectedMs)
  private var lastSaved: RawFix? = null
  private val savedKeys = HashSet<String>()
  private var pendingLast: RawFix? = null
  private var anchor: RawFix? = null
  private var lastArrivalMs = startedAtProtectedMs
  private var delayedReported = false
  private var gapReported = false

  /** From now on, locations recorded or received at or after this time are rejected. */
  fun endCalled(atProtectedMs: Long) {
    // Repeated calls keep the earliest time.
    journey = journey.copy(endCalledAtProtectedMs = minOf(journey.endCalledAtProtectedMs ?: atProtectedMs, atProtectedMs))
  }

  /** Same recorded time and position. Negative zero counts as zero. */
  private fun key(f: RawFix): String {
    val lat = if (f.lat == 0.0) 0.0 else f.lat
    val lon = if (f.lon == 0.0) 0.0 else f.lon
    return "${f.recordedWallMs}|$lat|$lon"
  }

  private fun isDuplicate(fix: RawFix): Boolean {
    val k = key(fix)
    if (k in savedKeys) return true
    val p = pendingLast
    return p != null && key(p) == k
  }

  fun accept(fix: RawFix): Decision {
    val reason = LocationGate.check(fix, journey, isDuplicate(fix))
    if (reason != null) return Decision.Reject(reason)
    updateMovement(fix)
    lastArrivalMs = fix.receivedProtectedMs
    delayedReported = false
    val saved = lastSaved ?: return save(fix, SaveReason.FIRST)
    val sinceSaved = fix.recordedProtectedMs - saved.recordedProtectedMs
    when (movement) {
      Movement.MOVING -> {
        val d = haversineMeters(saved.lat, saved.lon, fix.lat, fix.lon)
        if (d >= MIN_DISTANCE_M && sinceSaved >= MIN_INTERVAL_MS) return save(fix, SaveReason.MOVED)
      }
      Movement.STILL -> if (sinceSaved >= STILL_INTERVAL_MS) return save(fix, SaveReason.STILL_INTERVAL)
    }
    // Keep only a fix recorded later than the last saved one and any other pending one.
    if (fix.recordedProtectedMs > saved.recordedProtectedMs &&
      fix.recordedProtectedMs > (pendingLast?.recordedProtectedMs ?: Long.MIN_VALUE)
    ) {
      pendingLast = fix
    }
    return Decision.Skip
  }

  /** The last fresh location, when it was skipped. The caller saves it when the journey ends. */
  fun finish(): FinishedFix? {
    val f = pendingLast ?: return null
    pendingLast = null
    return FinishedFix(f, SaveReason.LAST)
  }

  /** Call periodically. recordingKnown false means the recording state can't be told: a gap. */
  fun tick(nowMs: Long, recordingKnown: Boolean): List<SamplerEvent> {
    if (!recordingKnown) {
      if (gapReported) return emptyList()
      gapReported = true
      return listOf(SamplerEvent(SamplerEvent.Kind.GAP, lastArrivalMs))
    }
    gapReported = false
    if (movement == Movement.MOVING && !delayedReported && nowMs - lastArrivalMs >= DELAYED_AFTER_MS) {
      delayedReported = true
      return listOf(SamplerEvent(SamplerEvent.Kind.DELAYED, lastArrivalMs))
    }
    return emptyList()
  }

  private fun save(fix: RawFix, reason: SaveReason): Decision {
    lastSaved = fix
    savedKeys.add(key(fix))
    pendingLast = null
    return Decision.Save(reason)
  }

  /**
   * Still after 5 minutes without clear movement; clear movement means the distance minus both
   * accuracies is at least 30 m from where the phone last clearly moved.
   */
  private fun updateMovement(fix: RawFix) {
    val a = anchor
    if (a == null) {
      anchor = fix
      return
    }
    val d = haversineMeters(a.lat, a.lon, fix.lat, fix.lon) - a.accuracyM - fix.accuracyM
    if (d >= MIN_DISTANCE_M) {
      movement = Movement.MOVING
      anchor = fix
    } else if (movement == Movement.MOVING && fix.recordedProtectedMs - a.recordedProtectedMs >= STILL_AFTER_MS) {
      movement = Movement.STILL
    }
  }
}
