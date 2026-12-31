package wisetracker.core

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The stationary geofence decisions of the Android executor write short, coordinate-free lines to the log store. */
class EngineLogExecutorTest {
  private val anchor = MotionAnchor(50.4501, 30.5234, 10.0, timestampMs = 1, elapsedRealtimeMs = 1)

  @AfterTest fun uninstall() = uninstallTestLogger()

  private fun logged(block: (ExecutorHarness) -> Unit): List<String> {
    val store = MemoryLogStore()
    val logger = installTestLogger(store, "Debug")
    block(ExecutorHarness())
    logger.flush()
    return store.lines
  }

  @Test
  fun armingAndConfirmingTheStationaryGeofenceAreLogged() {
    val lines = logged { h ->
      h.geofence.autoResult = true
      h.exec(MotionEffect.ArmStationaryRegion(7, anchor, 150.0))
    }
    assertEquals(listOf("region arm tid=7 radius=150m rearm=false", "region armed tid=7"), lines)
  }

  @Test
  fun aSecondArmWhileOneIsActiveIsLoggedAsARearm() {
    val lines = logged { h ->
      h.geofence.autoResult = true
      h.exec(MotionEffect.ArmStationaryRegion(7, anchor, 150.0))
      h.state = h.state.copy(transitionId = 8)
      h.exec(MotionEffect.ArmStationaryRegion(8, anchor, 150.0))
    }
    assertEquals("region arm tid=8 radius=150m rearm=true", lines[2])
  }

  @Test
  fun aFailedArmIsLoggedAsAWarning() {
    val store = MemoryLogStore()
    val logger = installTestLogger(store, "Debug")
    val h = ExecutorHarness()
    h.geofence.autoResult = false
    h.exec(MotionEffect.ArmStationaryRegion(7, anchor, 150.0))
    logger.flush()
    assertTrue(store.rows.any { it.level == 2 && it.tag == "region" && it.message == "arm failed tid=7" }, "got ${store.lines}")
  }

  @Test
  fun anArmThatConfirmsAfterANewerTransitionIsLoggedAsStale() {
    val lines = logged { h ->
      h.exec(MotionEffect.ArmStationaryRegion(7, anchor, 150.0))
      h.state = h.state.copy(transitionId = 8)
      h.geofence.arms.single().callback(true)
    }
    assertTrue("region arm stale tid=7 success=true" in lines, "got $lines")
    assertFalse(lines.any { it.startsWith("region armed") })
  }

  @Test
  fun ensuringTheRegionAfterARestoreIsLoggedAndAFailureIsAWarning() {
    val store = MemoryLogStore()
    val logger = installTestLogger(store, "Debug")
    val h = ExecutorHarness()
    h.state = h.state.copy(stationaryAnchor = anchor)
    h.geofence.autoResult = false
    h.exec(MotionEffect.EnsureStationaryRegionActive)
    logger.flush()
    assertEquals(listOf("region ensure tid=7 radius=150m", "region ensure failed tid=7"), store.lines)
    assertEquals(listOf(3, 2), store.rows.map { it.level })
  }

  @Test
  fun aGeofenceExitEventLogsWhetherItIsTheCurrentRegionAndWhetherItCarriedAFix() {
    val lines = logged { h ->
      val entry = InboxEntry("g", InboxKind.GEOFENCE_EXIT, 5, regionId = StationaryRegionId.make(7))
      h.executor.handleInboxEntry(entry)
      h.executor.handleInboxEntry(entry, liveLocation = anchor)
      h.state = h.state.copy(transitionId = 8)
      h.exec(MotionEffect.ArmStationaryRegion(8, anchor, 150.0))
      h.geofence.arms.single().callback(true)
      h.executor.handleInboxEntry(entry)
    }
    val exits = lines.filter { it.startsWith("region exit event") }
    assertEquals(
      listOf(
        "region exit event current=true lastFix=none",
        "region exit event current=true lastFix=used",
        "region exit event current=false lastFix=none",
      ),
      exits,
    )
    for (line in lines) {
      assertFalse(line.contains("50.45"), "a coordinate reached the log: $line")
      assertFalse(line.contains("30.52"), "a coordinate reached the log: $line")
    }
  }

  @Test
  fun aMissingActivityRecognitionPermissionIsLogged() {
    val lines = logged { h ->
      h.ar.hasPermission = false
      h.exec(MotionEffect.StartMotionRecognition)
    }
    assertEquals(listOf("auth activityRecognition permissionMissing"), lines)
  }
}
