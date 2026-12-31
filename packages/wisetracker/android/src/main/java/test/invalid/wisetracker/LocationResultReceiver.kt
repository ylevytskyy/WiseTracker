package test.invalid.wisetracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import com.google.android.gms.location.LocationResult
import java.util.concurrent.Executors

/**
 * Receives the Fused Location updates that LocationTracker asked for through a PendingIntent. A
 * broadcast reaches the app even when the process was frozen, which a callback cannot. Not exported.
 * Never logs or prints a location.
 */
class LocationResultReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    handle(context, intent) {
      val pending = goAsync()
      val finish: () -> Unit = { pending.finish() }
      finish
    }
  }

  /** The receiver's work; begin runs only once there are fixes to deliver and returns what finishes the broadcast. */
  internal fun handle(context: Context, intent: Intent, begin: () -> (() -> Unit)) {
    if (!LocationResult.hasResult(intent)) return
    val locations = LocationResult.extractResult(intent)?.locations?.filterNotNull().orEmpty()
    if (locations.isEmpty()) return
    val receivedProtected = MonotonicClock().nowMs()
    val receivedWall = System.currentTimeMillis()
    val finish = begin()
    LocationDelivery.deliver(context.applicationContext, locations, receivedProtected, receivedWall) {
      finish()
    }
  }
}

/** Hands received fixes to the journey runner, in order, away from the receiver's main thread. */
object LocationDelivery {
  /** Replaced by tests; null means the real tracker host. */
  @Volatile var sink: ((Context, List<Location>, Long, Long) -> Unit)? = null

  private val executor = Executors.newSingleThreadExecutor { Thread(it, "wisetracker-fixes") }

  /** Runs the sink off the main thread, then always calls done. */
  fun deliver(context: Context, locations: List<Location>, receivedProtectedMs: Long, receivedWallMs: Long, done: () -> Unit) {
    executor.execute {
      try {
        (sink ?: ::toHost)(context, locations, receivedProtectedMs, receivedWallMs)
      } catch (e: Throwable) {
        // A fix that cannot be handled is dropped; the core records the gap.
      } finally {
        done()
      }
    }
  }

  /** The runner lives on the main thread: wait here (off it) until it has handled the fixes. */
  private fun toHost(context: Context, locations: List<Location>, receivedProtectedMs: Long, receivedWallMs: Long) {
    MainThread.gate.call {
      val host = TrackerHost.get(context)
      host.ensureLaunched()
      host.onFixes(locations, receivedProtectedMs, receivedWallMs)
    }
  }
}
