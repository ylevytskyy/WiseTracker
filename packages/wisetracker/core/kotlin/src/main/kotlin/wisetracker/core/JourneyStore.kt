package wisetracker.core

enum class AccessLevel(val wire: String) {
  ALWAYS("always"),
  WHILE_USING("whileUsing"),
  APPROXIMATE("approximate"),
  NONE("none");

  companion object {
    fun fromWire(wire: String): AccessLevel = entries.first { it.wire == wire }
  }
}

enum class Mode(val wire: String) { FULL("full"), LIMITED("limited") }

enum class Status(val wire: String) {
  STARTING("starting"),
  ACTIVE("active"),
  PAUSED("paused"),
  NEEDS_RESUME("needsResume"),
  ENDING("ending"),
  ENDED("ended")
}

/** Why a journey is paused, or why a gap started. */
enum class Reason(val wire: String) {
  ACCESS_REDUCED("accessReduced"),
  LOCATION_SERVICES_OFF("locationServicesOff"),
  PROCESS_ENDED("processEnded"),
  SAVE_FAILED("saveFailed"),

  /** Android only: the platform could not start or keep location updates after start succeeded. */
  TRACKING_FAILED("trackingFailed")
}

enum class EndReason(val wire: String) { USER("user"), TIME_LIMIT("timeLimit") }

enum class Offer(val wire: String) { END("end"), RESUME("resume") }

enum class JourneyError {
  ALREADY_ACTIVE,
  ID_CONFLICT,
  INVALID_TIME_LIMIT,
  NOT_FOUND,
  NO_SPACE,
  ACCESS_DENIED,
  DEV_TIME_SOURCE_IN_RELEASE,
  START_FAILED,
  END_FAILED,
  NOT_RESUMABLE,
  STORE_UNREADABLE
}

data class Gap(val fromMs: Long, val toMs: Long?, val reason: Reason)

/** The saved journey state. All times are protected-clock milliseconds. */
data class JourneyRecord(
  val id: String,
  val owner: String,
  val timeLimitMs: Long,
  val maxLimitMs: Long,
  val timeSource: String,
  val access: AccessLevel,
  val status: Status,
  val mode: Mode?,
  val pauseReason: Reason?,
  val needsResume: Boolean,
  val startedAtMs: Long,
  val deadlineMs: Long,
  val lastLocationAtMs: Long?,
  val gaps: List<Gap>,
  val endReason: EndReason?,
  /** True while a tracking stop has failed and still has to be retried. */
  val stopPending: Boolean = false,
  /** True while Location Services is back on but continuing failed; retried until it works. */
  val continuePending: Boolean = false
) {
  /** What the host app may offer the user. */
  val offers: List<Offer>
    get() =
      when (status) {
        Status.ACTIVE, Status.ENDING, Status.NEEDS_RESUME -> listOf(Offer.END)
        Status.PAUSED -> if (needsResume || continuePending) listOf(Offer.END, Offer.RESUME) else listOf(Offer.END)
        else -> emptyList()
      }
}

data class JourneyResult(val error: JourneyError?, val state: JourneyRecord?) {
  val ok: Boolean get() = error == null
}

/** A port call that failed. */
class PortFailure(message: String = "port failure") : Exception(message)

interface ProtectedClock {
  /** Monotonic milliseconds that include sleep. */
  fun nowMs(): Long
}

/** Ports below throw PortFailure when they fail. */
interface JourneyStore {
  fun save(record: JourneyRecord)
  fun load(): JourneyRecord?
  fun clear()
}

interface KeyPort {
  fun createKey(journeyId: String)
  fun destroyKey(journeyId: String)
}

interface TrackingPort {
  fun requestTracking(mode: Mode)
  fun stopTracking()
}

interface SpaceCheck {
  /** True when space for saving this journey's end is reserved. */
  fun endSpaceReserved(): Boolean
}
