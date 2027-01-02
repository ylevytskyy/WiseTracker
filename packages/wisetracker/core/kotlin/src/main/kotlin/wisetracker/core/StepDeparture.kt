package wisetracker.core

/**
 * The phone's own motion sensors, independent of Play services. They work only while the process runs, so they need the
 * app to be exempt from battery limits on phones that freeze background apps.
 */
interface DepartureSensorPort {
  /**
   * Starts listening; idempotent, and picks up a sensor whose permission arrived since. [onSteps] gets the step total
   * since boot and when that step was taken (elapsed-realtime ms); [onSignificantMotion] runs when the hardware reports
   * a likely change of place. Both arrive on one sensor thread. Returns whether steps are being counted.
   */
  fun start(onSteps: (Long, Long) -> Unit, onSignificantMotion: () -> Unit): Boolean

  /** Whether the OS would let a trip start now: refused, it would leave the engine waiting for a service. */
  val canStartTrip: Boolean

  /**
   * Makes the step counter report its total even when nothing changed, asks for significant motion again (the system can use up that
   * one-shot request without telling), and keeps the processor awake for [awakeMs].
   */
  fun poll(awakeMs: Long)

  fun stop()
}

/** Decides from the step counter whether somebody is walking away. Not thread-safe. */
class StepDeparture(private val minSteps: Long = MIN_STEPS, private val windowMs: Long = WINDOW_MS) {
  private val samples = ArrayDeque<Pair<Long, Long>>()

  /** Adds a reading. True when [minSteps] were taken within the window, or since the reading before this one. */
  fun record(total: Long, atMs: Long): Boolean {
    val previous = samples.lastOrNull()
    // The counter restarts at a reboot.
    if (previous != null && total < previous.first) samples.clear()
    samples.addLast(total to atMs)
    // The reading before this one always stays: after a sleep it is the only baseline there is.
    while (samples.size > 2 && samples.first().second < atMs - windowMs) samples.removeFirst()
    return total - samples.first().first >= minSteps
  }

  /** Forgets everything: the counter is not listened to any more. */
  fun clear() = samples.clear()

  /** Forgets the steps so far; the last reading becomes the new baseline. */
  fun restart() {
    val last = samples.lastOrNull() ?: return
    samples.clear()
    samples.addLast(last)
  }

  companion object {
    /** About 30 m: more than a trip across a room. */
    const val MIN_STEPS = 40L
    const val WINDOW_MS = 120_000L
  }
}
