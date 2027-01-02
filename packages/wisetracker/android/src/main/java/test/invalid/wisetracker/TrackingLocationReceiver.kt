package test.invalid.wisetracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.google.android.gms.location.LocationResult
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import wisetracker.core.EntryReason
import wisetracker.core.RestoreEntry

/**
 * The tracking runtime's location stream ([AndroidLocationProvider] asks for it through a PendingIntent). A broadcast
 * reaches the app even when the system froze it, and starts a new process when the old one is gone. Not exported.
 * Never logs a location.
 */
class TrackingLocationReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    handle(context, intent) {
      val pending = goAsync()
      val finish: () -> Unit = { pending.finish() }
      finish
    }
  }

  /** The receiver's work; [begin] runs only when there is something to deliver and returns what finishes the broadcast. */
  internal fun handle(
    context: Context,
    intent: Intent,
    timeoutMs: Long = SavedCommandRunner.TIMEOUT_MS,
    begin: () -> (() -> Unit),
  ) {
    val result =
      try {
        if (LocationResult.hasResult(intent)) LocationResult.extractResult(intent) else null
      } catch (_: Exception) {
        null
      }
    if (result == null || result.locations.isEmpty()) return
    TrackingLocationDelivery.deliver(context.applicationContext, result, timeoutMs, begin())
  }
}

/** Hands received fixes to the runtime one broadcast at a time, in order, away from the main thread. */
internal object TrackingLocationDelivery {
  /** Replaced by tests; null means the real runtime. */
  @Volatile var sink: ((Context, LocationResult) -> Unit)? = null

  private val executor = Executors.newSingleThreadExecutor { Thread(it, "wisetracker-tracking-fixes").apply { isDaemon = true } }
  private val timers =
    ScheduledThreadPoolExecutor(1) { Thread(it, "wisetracker-tracking-guard").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }

  /** Calls [done] exactly once: when the fixes were handled, on a failure, or after [timeoutMs]. */
  fun deliver(context: Context, result: LocationResult, timeoutMs: Long, done: () -> Unit) {
    val finished = AtomicBoolean(false)
    val finishOnce = { if (finished.compareAndSet(false, true)) done() }
    val guard = timers.schedule({ finishOnce() }, timeoutMs, TimeUnit.MILLISECONDS)
    executor.execute {
      try {
        (sink ?: ::toRuntime)(context, result)
      } catch (_: Throwable) {
        // A fix that cannot be handled is dropped; the next one comes in a moment.
      } finally {
        guard.cancel(false)
        finishOnce()
      }
    }
  }

  private fun toRuntime(context: Context, result: LocationResult) {
    val runtime = RuntimeHolder.get(context)
    val provider = RuntimeHolder.provider ?: return
    val hub = provider.hub ?: return
    if (hub.activeLeaseCount == 0) {
      // Nobody here asked for this stream: the process is new. Restoring starts tracking again if it was on.
      AndroidRestore.coordinator(context)
        .process(entries = emptyList(), liveLocation = null, restoreEntry = RestoreEntry.WAKE, reason = EntryReason.BACKGROUND_FETCH)
    }
    provider.handleLocationResult(result)
    // First in, first out: once this answers, the fixes above were filtered and stored.
    runtime.motionStateSnapshot().get(QUEUE_WAIT_SECONDS, TimeUnit.SECONDS)
    // Tracking is off, so the stream is a leftover. An unreadable config proves nothing: keep it for the next fix.
    if (!runtime.lastConfigLoadUnreadable) hub.dropUnownedStream()
  }

  private const val QUEUE_WAIT_SECONDS = 5L
}
