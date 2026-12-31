package wisetracker.core

import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What `logger.logLevel` and `logger.logMaxDays` may hold: the config is committed before it is applied and applied on every launch. */
class LoggerSettingsTest {
  private lateinit var store: MemoryLogStore
  private lateinit var logger: EngineLogger

  @BeforeTest
  fun install() {
    store = MemoryLogStore()
    logger = EngineLogger(BoundedLogQueue(store, capacity = 100) { 5_000L })
    EngineLog.install(logger)
  }

  @AfterTest fun uninstall() = uninstallTestLogger()

  private fun committed(key: String, value: Any?): Any? =
    ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming = mapOf(key to value),
        reset = false,
        platform = ConfigPlatform.ANDROID,
      )
      .current
      .valueAt(if (key == "logLevel") "logger.logLevel" else "logger.logMaxDays")

  private fun applied(days: Any?): Int? {
    val values = ConfigNormalizer.defaults(ConfigPlatform.ANDROID).values.toMutableMap()
    values["logger.logLevel"] = "Info"
    values["logger.logMaxDays"] = days
    logger.apply(NormalizedConfig(ConfigPlatform.ANDROID, values))
    logger.flush()
    return store.prunes.lastOrNull()?.second
  }

  @Test
  fun aHugePositiveLogMaxDaysIsClampedToAYear() {
    assertEquals(365, committed("logMaxDays", 1e20))
    assertEquals(365, committed("logMaxDays", Int.MAX_VALUE))
    assertEquals(365, committed("logMaxDays", Long.MAX_VALUE))
  }

  @Test
  fun aHugeNegativeLogMaxDaysIsClampedToOneDay() {
    assertEquals(1, committed("logMaxDays", -1e20))
    assertEquals(1, committed("logMaxDays", Int.MIN_VALUE))
    assertEquals(1, committed("logMaxDays", 0))
  }

  @Test
  fun aNonNumericOrNonFiniteLogMaxDaysFallsBackToTheDefaultThreeDays() {
    for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, "many", true, null)) {
      assertEquals(3, committed("logMaxDays", bad), "$bad")
    }
  }

  @Test
  fun aFractionalLogMaxDaysIsCutToWholeDays() {
    assertEquals(7, committed("logMaxDays", 7.9))
  }

  @Test
  fun aStoredConfigWithAnOutOfRangeLogMaxDaysCannotCrashTheApply() {
    // A config saved before the sanitizer existed is applied as read from disk.
    assertEquals(365, applied(1e20))
    assertEquals(1, applied(-1e20))
    assertEquals(1, applied(-1e20))
    applied(Double.NaN) // keeps the retention in force, never throws
    assertEquals(1, store.prunes.last().second)
    assertEquals(7, applied(7.9))
  }

  @Test
  fun aLogLevelThatIsNotOneOfTheLevelNamesIsStoredAsOff() {
    for (bad in listOf(5, true, "loud", 1e20, null)) assertEquals("Off", committed("logLevel", bad), "$bad")
    assertEquals("verbose", committed("logLevel", "verbose"))
  }

  @Test
  fun anUnreadableConfigDoesNotResetTheLevelToOff() {
    logger.level = LogLevel.INFO
    val config = UnreadableConfigStore()
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = config)
    try {
      runtime.restore(EntryReason.APP_LAUNCH).get(2, TimeUnit.SECONDS)
      assertEquals(LogLevel.INFO, logger.level, "a config that cannot be read says nothing about the level")
    } finally {
      runtime.close()
    }
  }
}

private class UnreadableConfigStore : ConfigStorePort {
  override fun loadConfig(): ConfigLoadResult = ConfigLoadResult.Unreadable("keystore unavailable before first unlock")

  override fun saveConfig(config: NormalizedConfig) {}

  override fun loadRuntimeFlags(): RuntimeFlags? = null

  override fun saveRuntimeFlags(flags: RuntimeFlags) {}
}
