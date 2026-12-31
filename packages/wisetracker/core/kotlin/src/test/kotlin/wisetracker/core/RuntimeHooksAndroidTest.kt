package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Runtime hooks the Android effect executor relies on (Slice 7.2a), mirroring the Swift M6 runtime diff. */
class RuntimeHooksAndroidTest {
  private fun fix(speed: Double, elapsedMs: Long) =
    LocationFix(
      latitude = 37.0,
      longitude = -122.0,
      accuracy = 8.0,
      speed = speed,
      timestampMs = 1_700_000_000_000L + elapsedMs,
      elapsedRealtimeMs = elapsedMs,
    )

  @Test
  fun elasticityChangeIsReportedOnlyWhenTheEffectiveDistanceFilterChanges() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val seen = CopyOnWriteArrayList<Double>()
      runtime.onElasticityChanged = { seen.add(it) }
      runtime.start().get(2, TimeUnit.SECONDS)
      runtime.changePace(true).get(2, TimeUnit.SECONDS)

      // Base filter 10 m, multiplier 1: 12 m/s rounds up to 15 m/s, so (15 / 5) * 10 = 30 m.
      runtime.processTrackingFix(fix(speed = 12.0, elapsedMs = 1_000L)).get(2, TimeUnit.SECONDS)
      assertEquals(listOf(30.0), seen.toList())

      runtime.processTrackingFix(fix(speed = 12.0, elapsedMs = 2_000L)).get(2, TimeUnit.SECONDS)
      assertEquals(listOf(30.0), seen.toList(), "same effective filter must not be reported again")
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aConfigCommitWithChangedKeysIsReportedWithTheResultAndTheNewConfig() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val results = CopyOnWriteArrayList<Pair<ConfigCommitResult, NormalizedConfig>>()
      runtime.onConfigCommitted = { result, config -> results.add(result to config) }

      runtime.setConfig(mapOf("geolocation" to mapOf("distanceFilter" to 33))).get(2, TimeUnit.SECONDS)

      val (result, config) = results.single()
      assertTrue("geolocation.distanceFilter" in result.changedKeys, "changed: ${result.changedKeys}")
      assertEquals(33, config.valueAt("geolocation.distanceFilter"))
      assertEquals(config, runtime.currentConfig)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aConfigCommitThatChangesNothingIsNotReported() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      runtime.setConfig(mapOf("geolocation" to mapOf("distanceFilter" to 33))).get(2, TimeUnit.SECONDS)
      val results = CopyOnWriteArrayList<ConfigCommitResult>()
      runtime.onConfigCommitted = { result, _ -> results.add(result) }

      runtime.setConfig(mapOf("geolocation" to mapOf("distanceFilter" to 33))).get(2, TimeUnit.SECONDS)

      assertTrue(results.isEmpty(), "reported: $results")
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aNamedEventCanBeEmittedForTheHeartbeat() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val events = CopyOnWriteArrayList<TrackingEvent<Any?>>()
      runtime.attachBridge("b1") { events.add(it) }
      runtime.ready("b1", emptyMap()).get(2, TimeUnit.SECONDS)

      runtime.emitEvent("heartbeat", mapOf("location" to null))

      val heartbeat = events.single { it.name == "heartbeat" }
      assertEquals(mapOf("location" to null), heartbeat.payload)
      assertNull(heartbeat.watchId)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aMotionInputSubmittedWithAWakeSourceExposesItWhileTheEffectsAreReported() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val sources = CopyOnWriteArrayList<LaunchSource?>()
      runtime.onMotionEffects = { _, _, _ -> sources.add(runtime.currentWakeSource) }
      runtime.start().get(2, TimeUnit.SECONDS)
      runtime.submitMotionInput(MotionInput.ChangePace(true), LaunchSource.GEOFENCE).get(2, TimeUnit.SECONDS)
      runtime.submitMotionInput(MotionInput.ChangePace(false)).get(2, TimeUnit.SECONDS)

      assertTrue(LaunchSource.GEOFENCE in sources, "sources: $sources")
      assertNull(sources.last(), "the wake source must not leak into the next input; sources: $sources")
      assertNull(runtime.currentWakeSource)
    } finally {
      runtime.close()
    }
  }
}
