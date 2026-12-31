package wisetracker.core

import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EngineLoggerTest {
  private lateinit var store: MemoryLogStore
  private lateinit var logger: EngineLogger

  @BeforeTest
  fun install() {
    store = MemoryLogStore()
    logger = EngineLogger(BoundedLogQueue(store, capacity = 100) { 5_000L })
    EngineLog.install(logger)
  }

  @AfterTest fun uninstall() = uninstallTestLogger()

  @Test
  fun levelNamesParseCaseInsensitivelyAndAnythingElseIsOff() {
    assertEquals(LogLevel.OFF, LogLevel.parse("Off"))
    assertEquals(LogLevel.ERROR, LogLevel.parse("Error"))
    assertEquals(LogLevel.WARNING, LogLevel.parse("warning"))
    assertEquals(LogLevel.INFO, LogLevel.parse("INFO"))
    assertEquals(LogLevel.DEBUG, LogLevel.parse(" Debug "))
    assertEquals(LogLevel.VERBOSE, LogLevel.parse("Verbose"))
    assertEquals(LogLevel.OFF, LogLevel.parse("loud"))
    assertEquals(LogLevel.OFF, LogLevel.parse(null))
  }

  @Test
  fun theDefaultLevelIsOffAndOffWritesNothingAndNeverBuildsTheMessage() {
    assertEquals(LogLevel.OFF, logger.level)
    var built = 0
    val build = { built += 1; "never" }
    EngineLog.error("t", build)
    EngineLog.verbose("t", build)
    logger.flush()
    assertEquals(0, built, "with the level Off the message must not even be formatted")
    assertTrue(store.rows.isEmpty())
  }

  @Test
  fun aLineIsWrittenOnlyWhenItsLevelIsAtOrBelowTheConfiguredLevel() {
    logger.level = LogLevel.INFO
    EngineLog.error("t") { "e" }
    EngineLog.warning("t") { "w" }
    EngineLog.info("t") { "i" }
    EngineLog.debug("t") { "d" }
    EngineLog.verbose("t") { "v" }
    logger.flush()
    assertEquals(listOf("e", "w", "i"), store.rows.map { it.message })

    logger.level = LogLevel.VERBOSE
    EngineLog.debug("t") { "d2" }
    EngineLog.verbose("t") { "v2" }
    logger.flush()
    assertEquals(listOf("d2", "v2"), store.rows.map { it.message }.takeLast(2))
  }

  @Test
  fun aMessageBuilderThatThrowsNeverReachesTheEngine() {
    logger.level = LogLevel.INFO
    EngineLog.info("t") { error("boom") }
    EngineLog.info("t") { "after" }
    logger.flush()
    assertEquals(listOf("after"), store.rows.map { it.message })
  }

  @Test
  fun setConfigChangesTheLevelLiveAndOffStopsWriting() {
    val runtime = TrackingRuntimeCore()
    try {
      runtime.setConfig(mapOf("logLevel" to "Debug")).get(2, TimeUnit.SECONDS)
      assertEquals(LogLevel.DEBUG, logger.level)
      EngineLog.debug("t") { "visible at debug" }
      EngineLog.verbose("t") { "hidden at debug" }

      runtime.setConfig(mapOf("logLevel" to "Off")).get(2, TimeUnit.SECONDS)
      assertEquals(LogLevel.OFF, logger.level)
      EngineLog.error("t") { "hidden when off" }
      logger.flush()
      val messages = store.rows.map { it.message }
      assertTrue("visible at debug" in messages)
      assertFalse("hidden at debug" in messages)
      assertFalse("hidden when off" in messages)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aLevelChangeIsLoggedWithTheOldAndTheNewLevel() {
    val runtime = TrackingRuntimeCore()
    try {
      runtime.setConfig(mapOf("logLevel" to "Info")).get(2, TimeUnit.SECONDS)
      logger.flush()
      assertEquals(listOf("log level off->info"), store.lines.filter { it.startsWith("log ") })
    } finally {
      runtime.close()
    }
  }

  @Test
  fun readyWithALoggerConfigAppliesTheLevel() {
    val runtime = TrackingRuntimeCore()
    try {
      runtime.attachBridge("bridge") {}
      runtime.ready("bridge", mapOf("logLevel" to "Verbose")).get(2, TimeUnit.SECONDS)
      assertEquals(LogLevel.VERBOSE, logger.level)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aRestoredRuntimeAppliesTheStoredLevelAndRetentionBeforeAnyCall() {
    val stored =
      ConfigNormalizer.commit(
          current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
          incoming = mapOf("logLevel" to "Debug", "logMaxDays" to 5),
          reset = false,
          platform = ConfigPlatform.ANDROID,
        )
        .current
    val configStore =
      object : ConfigStorePort {
        override fun loadConfig(): ConfigLoadResult = ConfigLoadResult.Loaded(stored)

        override fun saveConfig(config: NormalizedConfig) {}

        override fun loadRuntimeFlags(): RuntimeFlags? = null

        override fun saveRuntimeFlags(flags: RuntimeFlags) {}
      }
    val runtime = TrackingRuntimeCore(configStore = configStore)
    try {
      runtime.restore(EntryReason.APP_LAUNCH).get(2, TimeUnit.SECONDS)
      logger.flush()
      assertEquals(LogLevel.DEBUG, logger.level)
      assertEquals(5, store.prunes.last().second)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun logMaxDaysFromConfigPrunesTheStore() {
    val runtime = TrackingRuntimeCore()
    try {
      runtime.setConfig(mapOf("logMaxDays" to 2)).get(2, TimeUnit.SECONDS)
      logger.flush()
      assertEquals(2, store.prunes.last().second)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun theDisabledLoggerIgnoresConfigSoItCanNeverStartWriting() {
    EngineLog.install(EngineLogger.DISABLED)
    val runtime = TrackingRuntimeCore()
    try {
      runtime.setConfig(mapOf("logLevel" to "Verbose")).get(2, TimeUnit.SECONDS)
      assertEquals(LogLevel.OFF, EngineLog.current.level)
    } finally {
      runtime.close()
    }
  }
}
