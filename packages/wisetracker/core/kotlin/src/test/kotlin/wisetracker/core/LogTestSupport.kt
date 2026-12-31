package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class TestStoreError : RuntimeException("store failed")

/** Keeps every appended row and every prune call in memory. */
class MemoryLogStore : LogStore {
  data class Row(val createdAtMs: Long, val level: Int, val tag: String?, val message: String)

  private val storedRows = CopyOnWriteArrayList<Row>()
  private val storedPrunes = CopyOnWriteArrayList<Pair<Long, Int>>()

  /** Throws on the first N appends. */
  val failFirstAppends = AtomicInteger(0)

  val rows: List<Row> get() = storedRows.toList()

  /** "tag message", the way a line reads in the log. */
  val lines: List<String> get() = storedRows.map { "${it.tag ?: ""} ${it.message}" }

  /** (nowMs, maxDays) of every prune call. */
  val prunes: List<Pair<Long, Int>> get() = storedPrunes.toList()

  override fun append(createdAtMs: Long, level: Int, tag: String?, message: String): Long {
    if (failFirstAppends.get() > 0 && failFirstAppends.getAndDecrement() > 0) throw TestStoreError()
    storedRows.add(Row(createdAtMs, level, tag, message))
    return storedRows.size.toLong()
  }

  override fun prune(nowMs: Long, maxDays: Int) {
    storedPrunes.add(nowMs to maxDays)
  }
}

/** Blocks inside the first append until [release], so a test can fill the queue while the writer is stuck. */
class GateLogStore : LogStore {
  val inner = MemoryLogStore()
  private val entered = CountDownLatch(1)
  private val gate = CountDownLatch(1)
  private val blocked = AtomicBoolean(false)

  fun awaitEntered(): Boolean = entered.await(2, TimeUnit.SECONDS)

  fun release() = gate.countDown()

  override fun append(createdAtMs: Long, level: Int, tag: String?, message: String): Long {
    if (blocked.compareAndSet(false, true)) {
      entered.countDown()
      gate.await(5, TimeUnit.SECONDS)
    }
    return inner.append(createdAtMs, level, tag, message)
  }

  override fun prune(nowMs: Long, maxDays: Int) = inner.prune(nowMs, maxDays)
}

class TestWallClock(start: Long) {
  private val value = AtomicLong(start)
  var now: Long
    get() = value.get()
    set(v) = value.set(v)
}

/** A logger at [level] writing to [store]; installed as the process logger until [uninstall]. */
fun installTestLogger(store: LogStore, level: String): EngineLogger {
  val logger = EngineLogger(BoundedLogQueue(store, capacity = 500, clock = { 9_000L }))
  logger.level = LogLevel.parse(level)
  EngineLog.install(logger)
  return logger
}

fun uninstallTestLogger() = EngineLog.install(EngineLogger.DISABLED)
