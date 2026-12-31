package wisetracker.core

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The level survives the process so the first lines of a launch are kept; a logs.db that failed to open is retried; the flush is bounded. */
class LoggerPersistenceTest {
  private lateinit var dir: File
  private lateinit var file: File

  @BeforeTest
  fun makeDir() {
    dir = Files.createTempDirectory("wt-level").toFile()
    file = File(dir, "logger-level")
  }

  @AfterTest
  fun cleanUp() {
    uninstallTestLogger()
    dir.deleteRecursively()
  }

  private fun loggerConfig(level: String, days: Int = 3): NormalizedConfig =
    ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming = mapOf("logLevel" to level, "logMaxDays" to days),
        reset = false,
        platform = ConfigPlatform.ANDROID,
      )
      .current

  @Test
  fun aFreshLoggerStartsAtTheLevelAndRetentionTheLastApplyPersisted() {
    val first = EngineLogger(BoundedLogQueue(MemoryLogStore()), LogLevelStore(file))
    first.apply(loggerConfig("Debug", days = 5))

    val freshStore = MemoryLogStore()
    val fresh = EngineLogger(BoundedLogQueue(freshStore, capacity = 100) { 1L }, LogLevelStore(file))
    assertEquals(LogLevel.DEBUG, fresh.level)
    fresh.log(LogLevel.DEBUG, "region") { "exit event before any restore" }
    fresh.log(LogLevel.VERBOSE, "region") { "too detailed" }
    fresh.flush()
    assertEquals(listOf("region exit event before any restore"), freshStore.lines)
    assertEquals(5, freshStore.prunes.last().second)
  }

  @Test
  fun applyingOffForgetsThePersistedLevel() {
    val first = EngineLogger(BoundedLogQueue(MemoryLogStore()), LogLevelStore(file))
    first.apply(loggerConfig("Info"))
    assertTrue(file.exists())
    first.apply(loggerConfig("Off"))
    assertEquals(LogLevel.OFF, EngineLogger(BoundedLogQueue(MemoryLogStore()), LogLevelStore(file)).level)
    assertFalse(file.exists())
  }

  @Test
  fun anUnreadablePersistedLevelMeansOffAndAHugeRetentionIsClamped() {
    file.writeText("not json")
    assertEquals(LogLevel.OFF, EngineLogger(BoundedLogQueue(MemoryLogStore()), LogLevelStore(file)).level)
    file.writeText("""{"level":"loud","maxDays":1e20}""")
    assertEquals(LogLevel.OFF, EngineLogger(BoundedLogQueue(MemoryLogStore()), LogLevelStore(file)).level)
    file.writeText("""{"level":"info","maxDays":1e20}""")
    val huge = MemoryLogStore()
    val clamped = EngineLogger(BoundedLogQueue(huge), LogLevelStore(file))
    clamped.flush()
    assertEquals(LogLevel.INFO, clamped.level)
    assertEquals(365, huge.prunes.last().second)
  }

  @Test
  fun aPersistedLevelOnADisabledLoggerChangesNothing() {
    LogLevelStore(file).save(LogLevelStore.Saved(LogLevel.DEBUG, 3))
    assertEquals(LogLevel.OFF, EngineLogger(null, LogLevelStore(file)).level)
  }

  @Test
  fun aDirectoryThatIsNotAvailableYetIsFoundOnALaterUse() {
    var available: File? = null
    val store = LogLevelStore { available }
    assertNull(store.load())
    store.save(LogLevelStore.Saved(LogLevel.INFO, 3)) // nowhere to write: lost, not thrown
    available = file
    store.save(LogLevelStore.Saved(LogLevel.INFO, 4))
    assertEquals(LogLevelStore.Saved(LogLevel.INFO, 4), store.load())
  }

  @Test
  fun aLogStoreThatCouldNotBeOpenedIsRetriedOnALaterWriteButNotOnEveryLine() {
    val memory = MemoryLogStore()
    val clock = TestWallClock(1_000)
    var opens = 0
    val lazy =
      LazyLogStore(retryIntervalMs = 5_000, clock = { clock.now }) {
        opens += 1
        if (opens >= 2) memory else null
      }
    val queue = BoundedLogQueue(lazy, capacity = 100) { clock.now }
    queue.enqueue(LogLevel.INFO, "t", "lost: nothing to write to yet")
    queue.flush()
    assertEquals(1, opens)
    queue.enqueue(LogLevel.INFO, "t", "lost: too soon to retry")
    queue.flush()
    assertEquals(1, opens, "a failing open must not be retried for every line")
    assertTrue(memory.rows.isEmpty())

    clock.now = 7_000
    queue.enqueue(LogLevel.INFO, "t", "kept")
    queue.flush()
    assertEquals(2, opens)
    assertEquals(listOf("kept"), memory.rows.map { it.message })
    queue.enqueue(LogLevel.INFO, "t", "and again")
    queue.flush()
    assertEquals(2, opens, "an open store is kept")
    assertEquals(listOf("kept", "and again"), memory.rows.map { it.message })
  }

  @Test
  fun flushWithABoundReturnsFalseWhileTheWriterIsStuckAndTrueOnceItIsFree() {
    val store = GateLogStore()
    val queue = BoundedLogQueue(store, capacity = 10) { 1L }
    queue.enqueue(LogLevel.INFO, "t", "stuck")
    assertTrue(store.awaitEntered())
    val started = System.nanoTime()
    assertFalse(queue.flush(timeoutMs = 100))
    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_500)
    store.release()
    assertTrue(queue.flush(timeoutMs = 2_000))
    assertEquals(listOf("stuck"), store.inner.rows.map { it.message })
  }

  @Test
  fun theLoggerFlushWithABoundIsTrueForADisabledLogger() {
    assertTrue(EngineLogger.DISABLED.flush(timeoutMs = 10))
  }
}
