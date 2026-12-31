package wisetracker.core

import java.util.concurrent.CountDownLatch

/**
 * Keeps the journey runner on one thread. isMain tells whether the caller is on that thread and
 * post queues work onto it. call runs inline when already there (no deadlock), otherwise queues
 * the block and waits for its result.
 */
class MainThreadGate(private val isMain: () -> Boolean, private val post: (Runnable) -> Unit) {
  fun assertOn() = check(isMain()) { "journey runner called off the main thread" }

  /** Queues the block on the main thread and returns at once (like dispatching async). */
  fun postAsync(block: () -> Unit) = post(Runnable { block() })

  fun <T> call(block: () -> T): T {
    if (isMain()) return block()
    val latch = CountDownLatch(1)
    var result: Result<T>? = null
    post(
      Runnable {
        result = runCatching(block)
        latch.countDown()
      }
    )
    latch.await()
    return result!!.getOrThrow()
  }
}

/** Sets and cancels the alarm that ends a journey at its time limit. Times are protected-clock ms. */
interface LimitAlarm {
  fun set(atProtectedMs: Long)

  fun cancel()
}

/** Keeps one alarm at the deadline of the live journey; cancels it when the journey is not live. */
class LimitAlarmSync(private val alarm: LimitAlarm) {
  private var scheduled: Long? = null

  fun sync(r: JourneyRecord?) {
    val live = r != null && (r.status == Status.ACTIVE || r.status == Status.PAUSED || r.status == Status.NEEDS_RESUME)
    if (live) {
      if (scheduled != r!!.deadlineMs) {
        alarm.set(r.deadlineMs)
        scheduled = r.deadlineMs
      }
    } else if (scheduled != null) {
      alarm.cancel()
      scheduled = null
    }
  }
}

object TrackingDeadline {
  /** How long location updates may run: until the deadline; null when it has already passed. */
  fun requestDurationMs(deadlineMs: Long, nowMs: Long): Long? = (deadlineMs - nowMs).takeIf { it > 0 }
}

/** Offers a value only when it differs from the last one offered. */
class ChangeGate<T> {
  private var last: T? = null
  private var has = false

  fun changed(v: T): Boolean {
    if (has && last == v) return false
    last = v
    has = true
    return true
  }

  fun reset() {
    has = false
    last = null
  }
}

enum class ServiceAction { POST_IF_CHANGED, STOP_SERVICE, CANCEL_NOTIFICATION, REPOST_RUNTIME_NOTIFICATION }

object ServiceSync {
  /** What to do with the foreground service and its notification after a journey change. */
  fun actions(wanted: Boolean, serviceRunning: Boolean, runtimeWants: Boolean = false): Set<ServiceAction> =
    when {
      wanted -> if (serviceRunning) setOf(ServiceAction.POST_IF_CHANGED) else emptySet()
      // The runtime still holds the service: never stop it or cancel its notification. A journey
      // notification (with End) that is still showing gives way to the runtime one.
      runtimeWants -> if (serviceRunning) setOf(ServiceAction.REPOST_RUNTIME_NOTIFICATION) else emptySet()
      else ->
        buildSet {
          if (serviceRunning) add(ServiceAction.STOP_SERVICE)
          add(ServiceAction.CANCEL_NOTIFICATION)
        }
    }
}
