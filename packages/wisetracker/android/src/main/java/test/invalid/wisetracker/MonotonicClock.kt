package test.invalid.wisetracker

import android.location.Location
import android.os.Build
import android.os.SystemClock
import wisetracker.core.FixTiming
import wisetracker.core.ProtectedClock
import wisetracker.core.RawFix

/**
 * The protected clock: SystemClock.elapsedRealtime(), which Android documents as monotonic time
 * since boot that includes deep sleep. It is not the wall clock, so changing the date or time
 * settings cannot move it. It restarts at every reboot, so it can't measure time across one
 * (milestone 6 handles that).
 */
class MonotonicClock : ProtectedClock {
  override fun nowMs(): Long = SystemClock.elapsedRealtime()
}

/** Turns a system location into a raw fix for the core. Never log the result. */
object LocationConverter {
  fun rawFix(location: Location, receivedProtectedMs: Long, receivedWallMs: Long): RawFix {
    val recordedWall = location.time
    // The fix's own elapsed-realtime stamp is on the protected clock already. Without one, only
    // its age by the wall clock is used.
    val nanos = location.elapsedRealtimeNanos
    val recordedProtected =
      if (nanos > 0) nanos / 1_000_000
      else FixTiming.recordedProtectedMs(receivedProtectedMs, receivedWallMs, recordedWall)
    val mock = if (Build.VERSION.SDK_INT >= 31) location.isMock else @Suppress("DEPRECATION") location.isFromMockProvider
    return RawFix(
      lat = location.latitude,
      lon = location.longitude,
      accuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else -1.0,
      recordedWallMs = recordedWall,
      recordedProtectedMs = recordedProtected,
      receivedProtectedMs = receivedProtectedMs,
      simulated = mock,
    )
  }
}
