package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class HookRecorder : GeofenceRuntimeHooks {
  val fixes = CopyOnWriteArrayList<GeofenceFix>()
  val forces = AtomicInteger()
  val stops = AtomicInteger()

  override fun onFix(fix: GeofenceFix) {
    fixes.add(fix)
  }

  override fun onForce() {
    forces.incrementAndGet()
  }

  override fun onStopped() {
    stops.incrementAndGet()
  }
}

private class HookProvider : LocationProviderPort {
  override val hasForegroundPermission = true
  override val isApproximateOnly = true

  override fun startOrUpdateStream(settings: MergedStreamSettings) {}

  override fun stopStream() {}
}

private class HookClock(private val now: Long) : ProtectedClock {
  override fun nowMs(): Long = now
}

private class HookTimer : LocationTimerScheduler {
  override fun schedule(delayMs: Long, block: () -> Unit): CancellableTimer = CancellableTimer {}
}

/** The runtime feeds the geofence coordinator through [GeofenceRuntimeHooks] (slice 10.1c design section 1). */
class GeofenceRuntimeHooksTest {
  private fun fix(lat: Double = 10.0, lon: Double = 20.0, accuracy: Double = 8.0, elapsed: Long = 10_500L, time: Long = 1_700_000_000_000L) =
    LocationFix(latitude = lat, longitude = lon, accuracy = accuracy, timestampMs = time, elapsedRealtimeMs = elapsed)

  private fun withRuntime(hub: LocationHub? = null, block: (TrackingRuntimeCore, HookRecorder) -> Unit) {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, locationHub = hub, clock = HookClock(10_000L), timerScheduler = HookTimer())
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1").get(5, TimeUnit.SECONDS)
      val rec = HookRecorder()
      runtime.geofenceHooks = rec
      block(runtime, rec)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun anAcceptedTrackingFixReachesOnFixWithItsMonotonicTime() =
    withRuntime { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      runtime.processTrackingFix(fix(lat = 10.5, lon = 20.5, accuracy = 8.0, elapsed = 4_321L)).get(5, TimeUnit.SECONDS)
      assertEquals(listOf(GeofenceFix(10.5, 20.5, 8.0, 4_321L, 1_700_000_000_000L)), rec.fixes.toList())
    }

  @Test
  fun theRecordContextReadsTheCommittedState() =
    withRuntime { runtime, _ ->
      val ctx = runtime.geofenceRecordContext()
      assertEquals(false, ctx.enabled)
      assertEquals(false, ctx.isMoving)
      assertEquals(0.0, ctx.odometer)
    }

  @Test
  fun aFilterRejectedTrackingFixStillReachesOnFix() =
    withRuntime { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      val decision = runtime.processTrackingFix(fix(accuracy = 150.0)).get(5, TimeUnit.SECONDS)
      assertTrue(decision is LocationFilterDecision.Reject)
      assertEquals(1, rec.fixes.size)
      assertEquals(150.0, rec.fixes[0].accuracy)
    }

  @Test
  fun anIgnoredFixDoesNotReachOnFix() =
    withRuntime { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      val decision = runtime.processTrackingFix(fix(lat = 95.0)).get(5, TimeUnit.SECONDS)
      assertTrue(decision is LocationFilterDecision.Ignore)
      assertTrue(rec.fixes.isEmpty())
    }

  @Test
  fun aFixWhileDisabledDoesNotReachOnFix() =
    withRuntime { runtime, rec ->
      runtime.processTrackingFix(fix()).get(5, TimeUnit.SECONDS)
      assertTrue(rec.fixes.isEmpty())
    }

  @Test
  fun aTransitionFixReachesOnFix() =
    withRuntime { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      val tid = runtime.currentMotionState.transitionId
      val anchor = MotionAnchor(latitude = 11.0, longitude = 21.0, accuracy = 12.0, timestampMs = 1_700_000_123_000L, elapsedRealtimeMs = 777L)
      runtime.submitMotionInput(MotionInput.TransitionFixResult(tid, anchor)).get(5, TimeUnit.SECONDS)
      assertEquals(listOf(GeofenceFix(11.0, 21.0, 12.0, 777L, 1_700_000_123_000L)), rec.fixes.toList())
    }

  @Test
  fun aGetCurrentPositionFixReachesOnFixWhileEnabled() {
    val hub = LocationHub(HookProvider())
    withRuntime(hub) { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      val future = runtime.getCurrentPosition(mapOf("samples" to 1))
      awaitLease(hub)
      hub.deliverLocations(listOf(fix(lat = 30.0, lon = 40.0, accuracy = 5.0, elapsed = 10_600L)))
      future.get(5, TimeUnit.SECONDS)
      assertEquals(listOf(GeofenceFix(30.0, 40.0, 5.0, 10_600L, 1_700_000_000_000L)), rec.fixes.toList())
    }
  }

  @Test
  fun aGetCurrentPositionFixWhileDisabledDoesNotReachOnFix() {
    val hub = LocationHub(HookProvider())
    withRuntime(hub) { runtime, rec ->
      val future = runtime.getCurrentPosition(mapOf("samples" to 1))
      awaitLease(hub)
      hub.deliverLocations(listOf(fix(elapsed = 10_600L)))
      future.get(5, TimeUnit.SECONDS)
      assertTrue(rec.fixes.isEmpty())
    }
  }

  @Test
  fun eachWatchPositionFixReachesOnFixWhileEnabled() {
    val hub = LocationHub(HookProvider())
    withRuntime(hub) { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      runtime.watchPosition("b1", "w-1", mapOf("interval" to 1000, "timeout" to 5000)).get(5, TimeUnit.SECONDS)
      hub.deliverLocations(listOf(fix(lat = 1.0, elapsed = 10_100L)))
      hub.deliverLocations(listOf(fix(lat = 2.0, elapsed = 11_300L)))
      runtime.getState().get(5, TimeUnit.SECONDS)
      assertEquals(listOf(1.0, 2.0), rec.fixes.map { it.lat })
    }
  }

  @Test
  fun eachWatchPositionFixCarriesItsTimestampAsTimeMs() {
    val hub = LocationHub(HookProvider())
    withRuntime(hub) { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      runtime.watchPosition("b1", "w-1", mapOf("interval" to 1000, "timeout" to 5000)).get(5, TimeUnit.SECONDS)
      hub.deliverLocations(listOf(fix(lat = 1.0, elapsed = 10_100L, time = 1_700_000_001_000L)))
      hub.deliverLocations(listOf(fix(lat = 2.0, elapsed = 11_300L, time = 1_700_000_002_000L)))
      runtime.getState().get(5, TimeUnit.SECONDS)
      assertEquals(listOf(1_700_000_001_000L, 1_700_000_002_000L), rec.fixes.map { it.timeMs })
    }
  }

  @Test
  fun aWatchPositionFixWhileDisabledDoesNotReachOnFix() {
    val hub = LocationHub(HookProvider())
    withRuntime(hub) { runtime, rec ->
      runtime.watchPosition("b1", "w-1", mapOf("interval" to 1000, "timeout" to 5000)).get(5, TimeUnit.SECONDS)
      hub.deliverLocations(listOf(fix(elapsed = 10_100L)))
      runtime.getState().get(5, TimeUnit.SECONDS)
      assertTrue(rec.fixes.isEmpty())
    }
  }

  @Test
  fun startForcesOneEvaluation() =
    withRuntime { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      assertEquals(1, rec.forces.get())
      assertEquals(0, rec.stops.get())
    }

  @Test
  fun startGeofencesForcesOneEvaluation() =
    withRuntime { runtime, rec ->
      runtime.startGeofences().get(5, TimeUnit.SECONDS)
      assertEquals(1, rec.forces.get())
    }

  @Test
  fun aModeChangeWhileEnabledForcesOneEvaluation() =
    withRuntime { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      runtime.startGeofences().get(5, TimeUnit.SECONDS)
      assertEquals(2, rec.forces.get())
    }

  @Test
  fun aRepeatedStartDoesNotForceAgain() =
    withRuntime { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      runtime.start().get(5, TimeUnit.SECONDS)
      assertEquals(1, rec.forces.get())
    }

  @Test
  fun enteringStationaryForcesOneEvaluation() =
    withRuntime { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      val before = rec.forces.get()
      val tid = runtime.currentMotionState.transitionId
      val anchor = MotionAnchor(latitude = 11.0, longitude = 21.0, accuracy = 12.0, elapsedRealtimeMs = 777L)
      runtime.submitMotionInput(MotionInput.StationaryRegionArmed(tid, true, anchor)).get(5, TimeUnit.SECONDS)
      assertEquals(MotionPhase.STATIONARY, runtime.currentMotionState.phase)
      assertEquals(before + 1, rec.forces.get())
    }

  @Test
  fun stopReportsOneStopAndNoForce() =
    withRuntime { runtime, rec ->
      runtime.start().get(5, TimeUnit.SECONDS)
      val forces = rec.forces.get()
      runtime.stop().get(5, TimeUnit.SECONDS)
      assertEquals(1, rec.stops.get())
      assertEquals(forces, rec.forces.get())
    }

  @Test
  fun restoreForcesOneEvaluation() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val rec = HookRecorder()
      runtime.geofenceHooks = rec
      runtime.restore(EntryReason.APP_LAUNCH).get(5, TimeUnit.SECONDS)
      assertEquals(1, rec.forces.get())
    } finally {
      runtime.close()
    }
  }

  @Test
  fun readyForcesOneEvaluation() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val rec = HookRecorder()
      runtime.geofenceHooks = rec
      runtime.attachBridge("b1") {}
      runtime.ready("b1").get(5, TimeUnit.SECONDS)
      assertEquals(1, rec.forces.get())
    } finally {
      runtime.close()
    }
  }

  @Test
  fun settingsReadTheEnabledFlagModeAndProximityRadius() =
    withRuntime { runtime, _ ->
      assertEquals(GeofenceSettings(false, GeofenceTrackingMode.LOCATION, 1000.0), runtime.geofenceSettings())
      runtime.setConfig(mapOf("geolocation" to mapOf("geofenceProximityRadius" to 2500))).get(5, TimeUnit.SECONDS)
      runtime.startGeofences().get(5, TimeUnit.SECONDS)
      assertEquals(GeofenceSettings(true, GeofenceTrackingMode.GEOFENCES, 2500.0), runtime.geofenceSettings())
    }

  private fun awaitLease(hub: LocationHub) {
    val deadline = System.nanoTime() + 2_000_000_000L
    while (hub.activeLeaseCount == 0 && System.nanoTime() < deadline) Thread.sleep(5)
  }
}
