package wisetracker.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The decision points of the runtime write short, greppable, coordinate-free lines to the log store. */
class EngineLogInstrumentationTest {
  @AfterTest fun uninstall() = uninstallTestLogger()

  private fun <T> CompletableFuture<T>.await(): T = get(2, TimeUnit.SECONDS)

  private fun fix(lat: Double, lon: Double, acc: Double, at: Long) =
    LocationFix(latitude = lat, longitude = lon, accuracy = acc, timestampMs = 1_700_000_000_000L + at, elapsedRealtimeMs = at)

  private fun withRuntime(level: String, block: (TrackingRuntimeCore, MemoryLogStore, EngineLogger) -> Unit) {
    val store = MemoryLogStore()
    val logger = installTestLogger(store, level)
    val runtime = TrackingRuntimeCore()
    try {
      block(runtime, store, logger)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aMotionStartAndStopAreLoggedAsPhaseChangesWithTheirReason() =
    withRuntime("Info") { runtime, store, logger ->
      runtime.start().await()
      runtime.stop().await()
      logger.flush()
      val lines = store.lines
      assertTrue(lines.any { it.startsWith("motion disabled->") && it.endsWith(" reason=start") }, "got $lines")
      assertTrue(lines.any { it.startsWith("motion ") && it.endsWith("->disabled reason=stop") }, "got $lines")
    }

  @Test
  fun acceptedAndRejectedFixesAreDebugLinesWithAccuracyAndNoCoordinates() =
    withRuntime("Debug") { runtime, store, logger ->
      runtime.start().await()
      runtime.processTrackingFix(fix(50.4501, 30.5234, 10.0, 1_000)).await()
      // Far too inaccurate to be tracked: rejected by the location filter.
      runtime.processTrackingFix(fix(50.4560, 30.5234, 5_000.0, 2_000)).await()
      logger.flush()
      val fixRows = store.rows.filter { it.tag == "fix" }
      assertTrue(fixRows.any { it.level == 4 && it.message.startsWith("accepted acc=10m step=") }, "got ${store.lines}")
      assertTrue(fixRows.any { it.level == 4 && it.message == "rejected reason=low-accuracy acc=5000m" }, "got ${store.lines}")
      for (line in store.lines) {
        assertFalse(line.contains("50.45"), "a coordinate reached the log: $line")
        assertFalse(line.contains("30.52"), "a coordinate reached the log: $line")
      }
    }

  @Test
  fun aFixThatIsIgnoredIsLoggedWithItsReason() =
    withRuntime("Debug") { runtime, store, logger ->
      runtime.processTrackingFix(fix(50.4501, 30.5234, 10.0, 1_000)).await()
      logger.flush()
      assertTrue("fix ignored reason=disabled" in store.lines, "got ${store.lines}")
    }

  @Test
  fun fixLinesAreNotWrittenAtInfo() =
    withRuntime("Info") { runtime, store, logger ->
      runtime.start().await()
      runtime.processTrackingFix(fix(50.4501, 30.5234, 10.0, 1_000)).await()
      logger.flush()
      assertFalse(store.lines.any { it.startsWith("fix ") }, "fix lines are Debug, got ${store.lines}")
    }

  @Test
  fun nothingIsWrittenWhenTheLevelIsOff() =
    withRuntime("Off") { runtime, store, logger ->
      runtime.start().await()
      runtime.processTrackingFix(fix(50.4501, 30.5234, 10.0, 1_000)).await()
      runtime.stop().await()
      logger.flush()
      assertTrue(store.rows.isEmpty())
    }

  @Test
  fun aConfigChangeLogsOnlyTheKeysNeverTheValues() =
    withRuntime("Info") { runtime, store, logger ->
      runtime.setConfig(mapOf("accessToken" to "abc123SECRETvalue", "distanceFilter" to 25)).await()
      logger.flush()
      val line = store.lines.first { it.startsWith("config changed keys=") }
      assertTrue(line.contains("authorization.accessToken"))
      assertTrue(line.contains("geolocation.distanceFilter"))
      assertFalse(line.contains("abc123SECRETvalue"))
    }

  @Test
  fun aLocationAuthorizationChangeIsLogged() =
    withRuntime("Info") { runtime, store, logger ->
      runtime.setMotionEnvironment(MotionEnvironment(authorization = LocationAuthLevel.WHEN_IN_USE))
      runtime.setMotionEnvironment(MotionEnvironment(authorization = LocationAuthLevel.WHEN_IN_USE))
      runtime.setMotionEnvironment(MotionEnvironment(authorization = LocationAuthLevel.DENIED))
      logger.flush()
      assertEquals(
        listOf("auth location always->whenInUse", "auth location whenInUse->denied"),
        store.lines.filter { it.startsWith("auth ") },
      )
    }

  @Test
  fun aPermissionRevokedInputIsLoggedAsAPhaseChangeWithItsReason() =
    withRuntime("Info") { runtime, store, logger ->
      runtime.start().await()
      runtime.submitMotionInput(MotionInput.PermissionRevoked).await()
      logger.flush()
      assertTrue(store.lines.any { it.startsWith("motion ") && it.endsWith(" reason=permissionRevoked") }, "got ${store.lines}")
    }
}
