package wisetracker.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The boot id an unreadable OS value maps to: "unknown", which the restore policy never treats as a reboot. */
object BootIds {
  const val UNKNOWN = "0"

  fun readOrUnknown(read: () -> Int): String =
    try {
      read().toString()
    } catch (_: Exception) {
      UNKNOWN
    }
}

/** Waits for an OS call that answers through a callback (a Play services Task), bounded. */
object AsyncOutcome {
  /** True only when the callback reported success within [timeoutMs]; false on failure, timeout or a throw. */
  fun await(timeoutMs: Long, start: ((Boolean) -> Unit) -> Unit): Boolean {
    val outcome = CompletableFuture<Boolean>()
    return try {
      start { outcome.complete(it) }
      outcome.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: Exception) {
      false
    }
  }
}
