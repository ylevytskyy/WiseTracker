package wisetracker.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BoundedLogQueueTest {
  private fun makeQueue(
    store: LogStore,
    capacity: Int = 100,
    clock: TestWallClock = TestWallClock(1_000),
    pruneIntervalMs: Long = 3_600_000,
  ) = BoundedLogQueue(store, capacity, pruneIntervalMs) { clock.now }

  @Test
  fun anEnqueuedLineIsWrittenToTheStoreWithTimeLevelTagAndMessage() {
    val store = MemoryLogStore()
    val queue = makeQueue(store, clock = TestWallClock(1_700_000_000_123))
    queue.enqueue(LogLevel.INFO, "motion", "stationary->tracking reason=regionExit")
    queue.flush()
    assertEquals(
      listOf(MemoryLogStore.Row(1_700_000_000_123, 3, "motion", "stationary->tracking reason=regionExit")),
      store.rows,
    )
  }

  @Test
  fun levelsAreStoredAsErrorOneToVerboseFive() {
    val store = MemoryLogStore()
    val queue = makeQueue(store)
    for (level in listOf(LogLevel.ERROR, LogLevel.WARNING, LogLevel.INFO, LogLevel.DEBUG, LogLevel.VERBOSE)) {
      queue.enqueue(level, "t", "m")
    }
    queue.flush()
    assertEquals(listOf(1, 2, 3, 4, 5), store.rows.map { it.level })
  }

  @Test
  fun enqueueFromManyThreadsLosesNothingWhileThereIsRoom() {
    val store = MemoryLogStore()
    val queue = makeQueue(store, capacity = 1_000)
    val pool = Executors.newFixedThreadPool(8)
    try {
      val done = CountDownLatch(8)
      for (worker in 0 until 8) {
        pool.execute {
          for (i in 0 until 50) queue.enqueue(LogLevel.INFO, "t", "w$worker-$i")
          done.countDown()
        }
      }
      assertTrue(done.await(5, TimeUnit.SECONDS))
    } finally {
      pool.shutdownNow()
    }
    queue.flush()
    assertEquals(400, store.rows.size)
    assertEquals(400, store.rows.map { it.message }.toSet().size)
  }

  @Test
  fun enqueueNeverBlocksWhileTheWriterIsStuck() {
    val store = GateLogStore()
    val queue = makeQueue(store, capacity = 10)
    queue.enqueue(LogLevel.INFO, "t", "first")
    assertTrue(store.awaitEntered())
    val finished = CountDownLatch(1)
    Thread {
        for (i in 0 until 200) queue.enqueue(LogLevel.INFO, "t", "m$i")
        finished.countDown()
      }
      .start()
    val returned = finished.await(2, TimeUnit.SECONDS)
    store.release()
    queue.flush()
    assertTrue(returned, "200 enqueues must return while the writer is blocked")
  }

  @Test
  fun aFullQueueDropsVerboseThenDebugBeforeAnythingElseThenTheOldest() {
    val store = GateLogStore()
    val queue = makeQueue(store, capacity = 4)
    queue.enqueue(LogLevel.INFO, "t", "first") // in flight inside the stuck writer: not counted as pending
    assertTrue(store.awaitEntered())
    queue.enqueue(LogLevel.VERBOSE, "t", "V1")
    queue.enqueue(LogLevel.DEBUG, "t", "D1")
    queue.enqueue(LogLevel.INFO, "t", "I1")
    queue.enqueue(LogLevel.ERROR, "t", "E1")
    queue.enqueue(LogLevel.INFO, "t", "I2") // full: V1 goes
    queue.enqueue(LogLevel.INFO, "t", "I3") // full: D1 goes
    queue.enqueue(LogLevel.INFO, "t", "I4") // full of Info and above: the oldest (I1) goes
    store.release()
    queue.flush()
    assertEquals(listOf("first", "E1", "I2", "I3", "I4"), store.inner.rows.filter { it.tag == "t" }.map { it.message })
    assertEquals(3, queue.droppedTotal)
  }

  @Test
  fun anIncomingDebugLineIsTheOneDroppedWhenTheQueueHoldsOnlyInfoAndAbove() {
    val store = GateLogStore()
    val queue = makeQueue(store, capacity = 2)
    queue.enqueue(LogLevel.INFO, "t", "first")
    assertTrue(store.awaitEntered())
    queue.enqueue(LogLevel.INFO, "t", "I1")
    queue.enqueue(LogLevel.WARNING, "t", "W1")
    queue.enqueue(LogLevel.DEBUG, "t", "D1")
    queue.enqueue(LogLevel.VERBOSE, "t", "V1")
    store.release()
    queue.flush()
    assertEquals(listOf("first", "I1", "W1"), store.inner.rows.filter { it.tag == "t" }.map { it.message })
  }

  @Test
  fun droppedLinesAreReportedOnceInTheLogItself() {
    val store = GateLogStore()
    val queue = makeQueue(store, capacity = 1)
    queue.enqueue(LogLevel.INFO, "t", "first")
    assertTrue(store.awaitEntered())
    queue.enqueue(LogLevel.INFO, "t", "I1")
    queue.enqueue(LogLevel.INFO, "t", "I2")
    queue.enqueue(LogLevel.INFO, "t", "I3")
    store.release()
    queue.flush()
    val report = store.inner.rows.filter { it.tag == "log" }
    assertEquals(listOf("dropped=2"), report.map { it.message })
    assertEquals(2, report.first().level)
  }

  @Test
  fun settingTheRetentionPrunesAtOnceAndThenOnlyAfterTheInterval() {
    val store = MemoryLogStore()
    val clock = TestWallClock(10_000)
    val queue = makeQueue(store, clock = clock, pruneIntervalMs = 60_000)
    queue.setRetention(3)
    queue.flush()
    assertEquals(listOf(3), store.prunes.map { it.second })
    assertEquals(10_000L, store.prunes.first().first)

    clock.now = 50_000
    queue.enqueue(LogLevel.INFO, "t", "inside the interval")
    queue.flush()
    assertEquals(1, store.prunes.size)

    clock.now = 70_001
    queue.enqueue(LogLevel.INFO, "t", "after the interval")
    queue.flush()
    assertEquals(2, store.prunes.size)
    assertEquals(70_001L, store.prunes.last().first)
  }

  @Test
  fun changingTheRetentionPrunesAgainBeforeTheInterval() {
    val store = MemoryLogStore()
    val queue = makeQueue(store, pruneIntervalMs = 3_600_000)
    queue.setRetention(3)
    queue.setRetention(3)
    queue.setRetention(1)
    queue.flush()
    assertEquals(listOf(3, 1), store.prunes.map { it.second })
  }

  @Test
  fun aFailingStoreNeverThrowsAndLaterLinesStillArrive() {
    val store = MemoryLogStore()
    store.failFirstAppends.set(1)
    val queue = makeQueue(store)
    queue.enqueue(LogLevel.INFO, "t", "lost")
    queue.enqueue(LogLevel.INFO, "t", "kept")
    queue.flush()
    assertEquals(listOf("kept"), store.rows.map { it.message })
  }

  @Test
  fun aSecretIsRedactedBeforeTheStoreSeesIt() {
    val store = MemoryLogStore()
    val queue = makeQueue(store)
    queue.enqueue(LogLevel.INFO, "sync", "send Authorization: Bearer abcdef123456")
    queue.flush()
    assertEquals(listOf("send Authorization: [redacted]"), store.rows.map { it.message })
  }
}
