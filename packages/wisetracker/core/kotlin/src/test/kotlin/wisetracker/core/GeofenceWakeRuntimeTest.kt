package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class WakeHooks : GeofenceRuntimeHooks {
  val fixes = CopyOnWriteArrayList<GeofenceFix>()
  val stops = AtomicInteger()

  override fun onFix(fix: GeofenceFix) {
    fixes.add(fix)
  }

  override fun onForce() {}

  override fun onStopped() {
    stops.incrementAndGet()
  }
}

private class WakeHighAccuracy(private val order: MutableList<String>) : GeofenceHighAccuracyPort {
  val started = CopyOnWriteArrayList<MergedStreamSettings>()
  var stops = 0

  override fun start(settings: MergedStreamSettings) {
    started.add(settings)
    order.add("ha:start")
  }

  override fun stop() {
    stops++
    order.add("ha:stop")
  }
}

private class WakeClock : ProtectedClock {
  override fun nowMs(): Long = 10_000L
}

/** Slice 10.2d design sections 3, 4 and 6: geofence-source fixes and the mode-switch order. */
class GeofenceWakeRuntimeTest {
  private fun fix(lat: Double = 10.0, lon: Double = 20.0, accuracy: Double = 8.0) =
    LocationFix(latitude = lat, longitude = lon, accuracy = accuracy, timestampMs = 1_700_000_000_000L, elapsedRealtimeMs = 10_500L)

  private class Rig(
    val order: MutableList<String>,
    val ha: WakeHighAccuracy,
    val hooks: WakeHooks,
    val store: FakeLocationStore,
    val events: MutableList<String>,
    val runtime: TrackingRuntimeCore,
  )

  private fun withRig(
    config: Map<String, Any?> = emptyMap(),
    platform: ConfigPlatform = ConfigPlatform.ANDROID,
    needsService: Boolean = false,
    diagLines: MutableList<String> = CopyOnWriteArrayList(),
    block: (Rig) -> Unit,
  ) {
    val order = CopyOnWriteArrayList<String>()
    val ha = WakeHighAccuracy(order)
    val hooks = WakeHooks()
    val store = FakeLocationStore()
    val events = CopyOnWriteArrayList<String>()
    val runtime =
      TrackingRuntimeCore(
        platform = platform, locationStore = store, clock = WakeClock(), timerScheduler = DefaultLocationTimerScheduler(), geofenceHighAccuracy = ha,
        geofenceHighAccuracyNeedsService = needsService, diag = object : DiagSink { override fun log(line: String) { diagLines.add(line) } },
      )
    try {
      runtime.attachBridge("b1") { events.add(it.name) }
      runtime.ready("b1", config).get(5, TimeUnit.SECONDS)
      runtime.geofenceHooks = hooks
      runtime.onMotionEffects = { _, _, _ -> order.add("motion") }
      // The config commit in ready() already stopped a possible leftover; the tests look at what the switches do.
      order.clear()
      block(Rig(order, ha, hooks, store, events, runtime))
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aGeofenceSourceFixReachesTheHookAndNothingElse() =
    withRig { r ->
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      val motionBefore = r.runtime.motionStateSnapshot().get(5, TimeUnit.SECONDS)
      val odometerBefore = r.runtime.getState().get(5, TimeUnit.SECONDS).odometer
      r.events.clear()
      r.runtime.processGeofenceSourceFix(fix(lat = 10.5, lon = 20.5)).get(5, TimeUnit.SECONDS)
      assertEquals(listOf(GeofenceFix(10.5, 20.5, 8.0, 10_500L, 1_700_000_000_000L)), r.hooks.fixes.toList())
      assertTrue(r.store.inserted.isEmpty())
      assertFalse("location" in r.events)
      assertTrue(r.events.isEmpty(), r.events.toString())
      assertEquals(odometerBefore, r.runtime.getState().get(5, TimeUnit.SECONDS).odometer)
      assertEquals(motionBefore, r.runtime.motionStateSnapshot().get(5, TimeUnit.SECONDS))
    }

  @Test
  fun aGeofenceSourceFixWhileDisabledIsIgnored() =
    withRig { r ->
      r.runtime.processGeofenceSourceFix(fix()).get(5, TimeUnit.SECONDS)
      assertTrue(r.hooks.fixes.isEmpty())
    }

  @Test
  fun anInvalidGeofenceSourceFixIsIgnored() =
    withRig { r ->
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      r.runtime.processGeofenceSourceFix(fix(lat = 95.0)).get(5, TimeUnit.SECONDS)
      assertTrue(r.hooks.fixes.isEmpty())
    }

  @Test
  fun startingGeofencesAppliesHighAccuracyBeforeTheMotionInputAndStartingLocationRemovesItAfter() =
    withRig(mapOf("geofenceModeHighAccuracy" to true, "distanceFilter" to 25)) { r ->
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      assertEquals(listOf("ha:start", "motion"), r.order.toList())
      assertEquals(25.0, r.ha.started.single().distanceFilterMeters)
      r.order.clear()
      r.runtime.start().get(5, TimeUnit.SECONDS)
      assertEquals(listOf("motion", "ha:stop"), r.order.toList())
      assertEquals(0, r.hooks.stops.get())
    }

  @Test
  fun switchingBackToGeofencesKeepsTheStatesAndStartsHighAccuracyFirstAgain() =
    withRig(mapOf("geofenceModeHighAccuracy" to true)) { r ->
      r.runtime.start().get(5, TimeUnit.SECONDS)
      r.order.clear()
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      assertEquals(listOf("ha:start", "motion"), r.order.toList())
      assertEquals(0, r.hooks.stops.get())
    }

  @Test
  fun stopStopsHighAccuracyAndResetsTheGeofences() =
    withRig(mapOf("geofenceModeHighAccuracy" to true)) { r ->
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      r.runtime.stop().get(5, TimeUnit.SECONDS)
      assertEquals("ha:stop", r.order.last())
      assertEquals(1, r.hooks.stops.get())
    }

  @Test
  fun withHighAccuracyOffTheLeftoverIsStoppedOncePerProcessAndNeverStarted() =
    withRig { r ->
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      r.runtime.start().get(5, TimeUnit.SECONDS)
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      assertTrue(r.ha.started.isEmpty())
      assertEquals(1, r.ha.stops)    }

  @Test
  fun turningTheOptionOnWhileInGeofencesModeStartsHighAccuracy() =
    withRig { r ->
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      r.runtime.setConfig(mapOf("geofenceModeHighAccuracy" to true)).get(5, TimeUnit.SECONDS)
      assertEquals(1, r.ha.started.size)
      r.runtime.setConfig(mapOf("geofenceModeHighAccuracy" to false)).get(5, TimeUnit.SECONDS)
      assertEquals(listOf("ha:start", "ha:stop"), r.order.filter { it.startsWith("ha:") }.takeLast(2))
    }

  // Review fix rule 5: updates start only after the foreground service start is accepted.
  @Test
  fun highAccuracyStartsOnlyAfterTheServiceStartIsAccepted() =
    withRig(mapOf("geofenceModeHighAccuracy" to true), needsService = true) { r ->
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      assertTrue(r.ha.started.isEmpty())
      r.runtime.geofenceServiceAccepted().get(5, TimeUnit.SECONDS)
      assertEquals(1, r.ha.started.size)
    }

  @Test
  fun aRefusedServiceStartLeavesHighAccuracyOffLogsItAndTheNextAcceptanceRetries() {
    val lines = CopyOnWriteArrayList<String>()
    withRig(mapOf("geofenceModeHighAccuracy" to true), needsService = true, diagLines = lines) { r ->
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      r.runtime.geofenceServiceRefused().get(5, TimeUnit.SECONDS)
      assertTrue(r.ha.started.isEmpty())
      assertTrue(lines.contains("geofence high accuracy: refused"), lines.toString())
      r.runtime.geofenceServiceAccepted().get(5, TimeUnit.SECONDS)
      assertEquals(1, r.ha.started.size)
    }
  }

  @Test
  fun iosNeverStartsHighAccuracy() =
    withRig(mapOf("geofenceModeHighAccuracy" to true), ConfigPlatform.IOS) { r ->
      r.runtime.startGeofences().get(5, TimeUnit.SECONDS)
      assertTrue(r.ha.started.isEmpty())
    }
}
