package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals

class HeldDeliveryTest {
  private class Harness {
    val queued = mutableListOf<Runnable>()
    var guard: (() -> Unit)? = null
    var guardCancelled = 0
    var finished = 0

    fun run(work: (() -> Unit) -> Unit) =
      HeldDelivery.run(
        execute = { queued.add(it) },
        schedule = { _, fire -> guard = fire; Cancellable { guardCancelled++ } },
        guardMs = 25_000L,
        finish = { finished++ },
        work = work,
      )

    fun drain() {
      while (queued.isNotEmpty()) queued.removeAt(0).run()
    }
  }

  @Test
  fun returningWithoutDoneKeepsTheBroadcastOpen() {
    val h = Harness()
    var done: (() -> Unit)? = null
    h.run { done = it }
    h.drain()
    assertEquals(0, h.finished)
    assertEquals(0, h.guardCancelled)
    done!!()
    assertEquals(1, h.finished)
    assertEquals(1, h.guardCancelled)
  }

  @Test
  fun doneTwiceFinishesOnce() {
    val h = Harness()
    h.run { it(); it() }
    h.drain()
    assertEquals(1, h.finished)
  }

  @Test
  fun aThrowFinishes() {
    val h = Harness()
    h.run { throw IllegalStateException("x") }
    h.drain()
    assertEquals(1, h.finished)
    assertEquals(1, h.guardCancelled)
  }

  @Test
  fun theGuardFinishesAndALateDoneDoesNothing() {
    val h = Harness()
    var done: (() -> Unit)? = null
    h.run { done = it }
    h.drain()
    h.guard!!()
    assertEquals(1, h.finished)
    done!!()
    assertEquals(1, h.finished)
  }

  @Test
  fun workRunsOnTheExecutorNotTheCaller() {
    val h = Harness()
    var ran = false
    h.run { ran = true; it() }
    assertEquals(false, ran)
    assertEquals(0, h.finished)
    h.drain()
    assertEquals(true, ran)
    assertEquals(1, h.finished)
  }
}
