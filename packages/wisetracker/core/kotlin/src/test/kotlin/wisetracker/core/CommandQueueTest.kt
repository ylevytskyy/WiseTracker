package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommandQueueTest {
  @Test
  fun runsSubmittedCommandsSeriallyInFifoOrder() {
    val queue = CommandQueue("test-cmd-queue")
    try {
      val log = CopyOnWriteArrayList<String>()
      val firstStarted = CountDownLatch(1)
      val allowFirstToFinish = CountDownLatch(1)

      val first = queue.submit {
        log.add("first:start")
        firstStarted.countDown()
        assertTrue(allowFirstToFinish.await(2, TimeUnit.SECONDS))
        log.add("first:end")
        1
      }

      assertTrue(firstStarted.await(2, TimeUnit.SECONDS))

      val second = queue.submit {
        log.add("second:start")
        log.add("second:end")
        2
      }

      allowFirstToFinish.countDown()

      assertEquals(1, first.get(2, TimeUnit.SECONDS))
      assertEquals(2, second.get(2, TimeUnit.SECONDS))
      assertEquals(listOf("first:start", "first:end", "second:start", "second:end"), log.toList())
    } finally {
      queue.close()
    }
  }

  @Test
  fun failedCommandPropagatesErrorWithoutStallingSubsequentCommands() {
    val queue = CommandQueue("test-cmd-err")
    try {
      val first = queue.submit<Int> { throw IllegalStateException("boom") }
      val second = queue.submit { 42 }

      val ex = assertFailsWith<ExecutionException> { first.get(2, TimeUnit.SECONDS) }
      assertEquals("boom", ex.cause?.message)
      assertEquals(42, second.get(2, TimeUnit.SECONDS))
    } finally {
      queue.close()
    }
  }

  @Test
  fun runBlockingInsideQueuedCommandDoesNotDeadlock() {
    val queue = CommandQueue("test-cmd-reentrant")
    try {
      val value = queue.runBlocking {
        assertTrue(queue.isOnQueueThread())
        queue.runBlocking { 99 }
      }
      assertEquals(99, value)
    } finally {
      queue.close()
    }
  }

  @Test
  fun runtimeShellSerializesRepeatedAndConcurrentRestoreCalls() {
    val queue = CommandQueue("test-shell-restore")
    try {
      val active = AtomicInteger(0)
      val maxActive = AtomicInteger(0)
      val seen = CopyOnWriteArrayList<EntryReason>()
      val firstStarted = CountDownLatch(1)
      val allowFirst = CountDownLatch(1)

      val shell = RuntimeShell(queue) { reason ->
        val cur = active.incrementAndGet()
        maxActive.accumulateAndGet(cur, Math::max)
        seen.add(reason)
        if (reason == EntryReason.SERVICE_RESTART) {
          firstStarted.countDown()
          assertTrue(allowFirst.await(2, TimeUnit.SECONDS))
        }
        active.decrementAndGet()
        "restored:${reason.wireName}"
      }

      assertFalse(shell.isRestored)
      assertNull(shell.lastEntryReason)

      val f1 = shell.restore(EntryReason.SERVICE_RESTART)
      assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
      val f2 = shell.restore(EntryReason.JS_READY)
      allowFirst.countDown()

      assertEquals("restored:serviceRestart", f1.get(2, TimeUnit.SECONDS))
      assertEquals("restored:jsReady", f2.get(2, TimeUnit.SECONDS))
      assertEquals(1, maxActive.get())
      assertEquals(listOf(EntryReason.SERVICE_RESTART, EntryReason.JS_READY), seen.toList())
      assertTrue(shell.isRestored)
      assertEquals(EntryReason.JS_READY, shell.lastEntryReason)
    } finally {
      queue.close()
    }
  }
}
