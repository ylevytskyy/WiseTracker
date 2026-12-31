package wisetracker.core

import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private class InMemoryOdometerStore : TrackingLocationStorePort {
  var insertedCount = 0
  var odometerSnapshot: OdometerSnapshot? = null

  override fun insertLocation(
    input: LocationRecordInput,
    enabled: Boolean,
    config: NormalizedConfig,
    nowMs: Long,
  ): InsertLocationResult {
    insertedCount += 1
    return InsertLocationResult.Inserted(insertedCount.toLong(), input.uuid)
  }

  override fun saveOdometerState(stateJson: String, updatedAtMs: Long) {
    odometerSnapshot = OdometerSnapshot(stateJson, updatedAtMs)
  }

  override fun loadOdometerState(): OdometerSnapshot? = odometerSnapshot
}

private class MockOdoProvider : LocationProviderPort {
  override var hasForegroundPermission: Boolean = true
  override var isApproximateOnly: Boolean = false
  var startCount = 0

  override fun startOrUpdateStream(settings: MergedStreamSettings) {
    startCount += 1
  }

  override fun stopStream() {}
}

private class ExplodingPermissionProvider : LocationProviderPort {
  @Volatile var explode = false
  override val hasForegroundPermission: Boolean
    get() = if (explode) throw IllegalStateException("permission probe failed") else true
  override val isApproximateOnly: Boolean = false

  override fun startOrUpdateStream(settings: MergedStreamSettings) {}

  override fun stopStream() {}
}

private class FixedOdoClock(var now: Long = 10_000L) : ProtectedClock {
  override fun nowMs(): Long = now
}

class FilterAndOdometerRuntimeTest {
  @Test
  fun setOdometerWhileStoppedReturnsSyntheticZeroZeroWithoutStartingLocationOrAnchoring() {
    val provider = MockOdoProvider()
    val hub = LocationHub(provider)
    val store = InMemoryOdometerStore()
    val clock = FixedOdoClock()
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationHub = hub,
        locationStore = store,
        clock = clock,
        bootIdProvider = { "boot-1" },
      )
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1", emptyMap()).get(5, TimeUnit.SECONDS)

      val synthetic = runtime.setOdometer(250.0).get(5, TimeUnit.SECONDS)
      assertEquals(0, provider.startCount, "setOdometer while stopped must not start location updates")
      assertEquals(250.0, runtime.getOdometer().get(5, TimeUnit.SECONDS), 1e-6)

      @Suppress("UNCHECKED_CAST")
      val coords = synthetic["coords"] as Map<String, Any?>
      assertEquals(0.0, coords["latitude"])
      assertEquals(0.0, coords["longitude"])
      assertEquals(250.0, synthetic["odometer"])

      // Start tracking and process first real fix far from (0, 0): must add 0 distance
      runtime.start().get(5, TimeUnit.SECONDS)
      runtime.changePace(true).get(5, TimeUnit.SECONDS)
      runtime
        .processTrackingFix(
          LocationFix(
            latitude = 37.0,
            longitude = -122.0,
            accuracy = 8.0,
            speed = 5.0,
            timestampMs = 1_700_000_001_000L,
            elapsedRealtimeMs = 1_000L,
          )
        )
        .get(5, TimeUnit.SECONDS)
      assertEquals(250.0, runtime.getOdometer().get(5, TimeUnit.SECONDS), 1e-6)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun setOdometerFailsInsteadOfHangingWhenThePermissionCheckThrows() {
    val provider = ExplodingPermissionProvider()
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationHub = LocationHub(provider),
        locationStore = InMemoryOdometerStore(),
        clock = FixedOdoClock(),
        bootIdProvider = { "boot-1" },
      )
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1", emptyMap()).get(5, TimeUnit.SECONDS)
      runtime.start().get(5, TimeUnit.SECONDS)
      provider.explode = true

      val error = assertFailsWith<java.util.concurrent.ExecutionException> { runtime.setOdometer(10.0).get(2, TimeUnit.SECONDS) }
      assertEquals("permission probe failed", error.cause?.message)
    } finally {
      provider.explode = false
      runtime.close()
    }
  }

  @Test
  fun setOdometerFailsInsteadOfHangingWhenAnchoringTheFixThrows() {
    val provider = MockOdoProvider()
    val hub = LocationHub(provider)
    val explodeBootId = java.util.concurrent.atomic.AtomicBoolean(false)
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationHub = hub,
        locationStore = InMemoryOdometerStore(),
        clock = FixedOdoClock(50_000L),
        bootIdProvider = { if (explodeBootId.get()) throw IllegalStateException("boot id unreadable") else "boot-1" },
      )
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1", emptyMap()).get(5, TimeUnit.SECONDS)
      runtime.start().get(5, TimeUnit.SECONDS)
      explodeBootId.set(true)

      val future = runtime.setOdometer(10.0)
      val deadline = System.nanoTime() + 2_000_000_000L
      while (hub.activeLeaseCount == 0 && System.nanoTime() < deadline) Thread.sleep(5)
      assertEquals(1, hub.activeLeaseCount)
      hub.deliverLocations(
        (1..3).map { i ->
          LocationFix(
            latitude = 50.0 + i * 0.001,
            longitude = 30.0,
            accuracy = 5.0,
            timestampMs = 1_700_000_000_000L + i * 1000L,
            elapsedRealtimeMs = 50_000L + i * 100L,
          )
        }
      )

      val error = assertFailsWith<java.util.concurrent.ExecutionException> { future.get(2, TimeUnit.SECONDS) }
      assertEquals("boot id unreadable", error.cause?.message)
    } finally {
      explodeBootId.set(false)
      runtime.close()
    }
  }

  @Test
  fun trackingFixPipelineFiltersRejectionsAdvancesOdometerPersistsAndRestoresAcrossRestart() {
    val store = InMemoryOdometerStore()
    val clock = FixedOdoClock()
    val events = mutableListOf<TrackingEvent<Any?>>()
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationStore = store,
        clock = clock,
        bootIdProvider = { "boot-1" },
      )
    val restarted =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationStore = store,
        clock = clock,
        bootIdProvider = { "boot-2" },
      )
    try {
      runtime.attachBridge("b1") { events.add(it) }
      runtime
        .ready(
          "b1",
          mapOf(
            "geolocation" to
              mapOf(
                "distanceFilter" to 10,
                "filter" to
                  mapOf(
                    "policy" to "Conservative",
                    "trackingAccuracyThreshold" to 100,
                    "odometerUseKalmanFilter" to false,
                  ),
              )
          ),
        )
        .get(5, TimeUnit.SECONDS)
      runtime.start().get(5, TimeUnit.SECONDS)
      runtime.changePace(true).get(5, TimeUnit.SECONDS)

      val d1 =
        runtime
          .processTrackingFix(
            LocationFix(
              latitude = 37.0,
              longitude = -122.0,
              accuracy = 150.0,
              speed = 10.0,
              timestampMs = 1_700_000_001_000L,
              elapsedRealtimeMs = 1_000L,
            )
          )
          .get(5, TimeUnit.SECONDS)
      assertTrue(d1 is LocationFilterDecision.Reject && d1.reason == LocationFilterRejectionReason.LOW_ACCURACY)
      assertEquals(1, events.count { it.name == "locationfilter" })
      assertEquals(0.0, runtime.getOdometer().get(5, TimeUnit.SECONDS), 1e-6)

      runtime
        .processTrackingFix(
          LocationFix(
            latitude = 37.0,
            longitude = -122.0,
            accuracy = 8.0,
            speed = 10.0,
            timestampMs = 1_700_000_002_000L,
            elapsedRealtimeMs = 2_000L,
          )
        )
        .get(5, TimeUnit.SECONDS)
      runtime
        .processTrackingFix(
          LocationFix(
            latitude = 37.001,
            longitude = -122.0,
            accuracy = 8.0,
            speed = 10.0,
            timestampMs = 1_700_000_012_000L,
            elapsedRealtimeMs = 12_000L,
          )
        )
        .get(5, TimeUnit.SECONDS)
      val odo1 = runtime.getOdometer().get(5, TimeUnit.SECONDS)
      assertTrue(abs(odo1 - 111.19) < 0.2, "expected ~111.19 m, got $odo1")
      assertNotNull(store.odometerSnapshot)

      restarted.attachBridge("b2") {}
      restarted.restore(EntryReason.APP_LAUNCH).get(5, TimeUnit.SECONDS)
      restarted
        .ready(
          "b2",
          mapOf(
            "reset" to true,
            "geolocation" to mapOf("filter" to mapOf("odometerUseKalmanFilter" to false)),
          ),
        )
        .get(5, TimeUnit.SECONDS)
      assertEquals(odo1, restarted.getOdometer().get(5, TimeUnit.SECONDS), 1e-6)

      // Process a post-reboot fix while started -> recovers straight-line gap from persisted anchor
      restarted.start().get(5, TimeUnit.SECONDS)
      restarted.changePace(true).get(5, TimeUnit.SECONDS)
      restarted
        .processTrackingFix(
          LocationFix(
            latitude = 37.003,
            longitude = -122.0,
            accuracy = 8.0,
            speed = 10.0,
            timestampMs = 1_700_000_050_000L,
            elapsedRealtimeMs = 500L,
          )
        )
        .get(5, TimeUnit.SECONDS)
      val afterRebootFix = restarted.getOdometer().get(5, TimeUnit.SECONDS)
      assertTrue(abs(afterRebootFix - 333.58) < 0.4, "expected ~333.58 m, got $afterRebootFix")

      // Stopped runtime ignores late tracking fixes
      restarted.stop().get(5, TimeUnit.SECONDS)
      val ignored =
        restarted
          .processTrackingFix(
            LocationFix(
              latitude = 37.01,
              longitude = -122.0,
              accuracy = 8.0,
              speed = 10.0,
              timestampMs = 1_700_000_060_000L,
              elapsedRealtimeMs = 10_500L,
            )
          )
          .get(5, TimeUnit.SECONDS)
      assertEquals(LocationFilterDecision.Ignore("disabled"), ignored)
      assertEquals(afterRebootFix, restarted.getOdometer().get(5, TimeUnit.SECONDS), 1e-6)
    } finally {
      runtime.close()
      restarted.close()
    }
  }

  @Test
  fun odometerFromJsonRejectsNegativeAndBooleanTotals() {
    assertEquals(null, OdometerState.fromJson("""{"total":-5}"""))
    assertEquals(null, OdometerState.fromJson("""{"total":true}"""))
  }

  @Test
  fun odometerPausedInGeofencesOnlyModeAndElasticityResetsOnConfigChange() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, bootIdProvider = { "boot-1" })
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1", mapOf("distanceFilter" to 30)).get(5, TimeUnit.SECONDS)
      runtime.startGeofences().get(5, TimeUnit.SECONDS)

      runtime
        .processTrackingFix(
          LocationFix(
            latitude = 37.0,
            longitude = -122.0,
            accuracy = 8.0,
            speed = 7.7,
            timestampMs = 1_700_000_001_000L,
            elapsedRealtimeMs = 1_000L,
          )
        )
        .get(5, TimeUnit.SECONDS)
      runtime
        .processTrackingFix(
          LocationFix(
            latitude = 37.001,
            longitude = -122.0,
            accuracy = 8.0,
            speed = 7.7,
            timestampMs = 1_700_000_011_000L,
            elapsedRealtimeMs = 11_000L,
          )
        )
        .get(5, TimeUnit.SECONDS)
      assertEquals(60.0, runtime.activeDistanceFilterMeters(), 1e-6)
      assertEquals(0.0, runtime.getOdometer().get(5, TimeUnit.SECONDS), 1e-6)

      runtime.setConfig(mapOf("distanceFilter" to 20)).get(5, TimeUnit.SECONDS)
      assertEquals(20.0, runtime.activeDistanceFilterMeters(), 1e-6)
    } finally {
      runtime.close()
    }
  }
}
