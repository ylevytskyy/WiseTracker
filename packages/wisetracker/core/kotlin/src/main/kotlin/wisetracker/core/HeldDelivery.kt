package wisetracker.core

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Holds a broadcast open while asynchronous work settles (slice 10.2c design section 2). [work] runs on [execute] and gets a `done`
 * callback; [finish] runs exactly once: when `done` is called, when [work] throws, or when the guard fires after [guardMs]. Returning
 * from [work] without calling `done` keeps the broadcast open.
 */
object HeldDelivery {
  fun run(
    execute: (Runnable) -> Unit,
    schedule: (Long, () -> Unit) -> Cancellable,
    guardMs: Long,
    finish: () -> Unit,
    work: (done: () -> Unit) -> Unit,
  ) {
    val finished = AtomicBoolean(false)
    var guard: Cancellable? = null
    val once = {
      if (finished.compareAndSet(false, true)) {
        guard?.cancel()
        finish()
      }
    }
    guard = schedule(guardMs, once)
    execute(
      Runnable {
        try {
          work(once)
        } catch (_: Throwable) {
          once()
        }
      }
    )
  }
}
