package test.invalid.wisetracker

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import com.google.android.gms.location.GeofencingRequest
import wisetracker.core.GeofenceDefinition
import wisetracker.core.GeofenceRegistrationPlan
import wisetracker.core.GeofenceRequestId
import wisetracker.core.GeofenceSettings
import wisetracker.core.GeofenceTrackingMode
import wisetracker.core.LoweredCapacity
import wisetracker.core.MonitoredGeofence
import wisetracker.core.MonitoredState
import wisetracker.core.OsAddResult
import wisetracker.core.StoredGeofence

class GeofenceAndroidTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val ctx = instrumentation.targetContext
  private val mutableFlag = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0

  @After
  fun tearDown() {
    TrackingIntents.userGeofence(ctx).cancel()
  }

  // The same identity the production code uses, looked up without creating one.
  private fun find(requestCode: Int, receiver: Class<*>): PendingIntent? =
    PendingIntent.getBroadcast(ctx, requestCode, Intent(ctx, receiver), PendingIntent.FLAG_NO_CREATE or mutableFlag)

  @Test
  fun theUserGeofencePendingIntentIsStableAndDistinctFromTheOthers() {
    assertEquals(TrackingIntents.userGeofence(ctx), TrackingIntents.userGeofence(ctx))
    val all =
      setOf(
        TrackingIntents.userGeofence(ctx), TrackingIntents.geofence(ctx),
        TrackingIntents.activity(ctx), TrackingIntents.significantChanges(ctx),
      )
    assertEquals(4, all.size)
    assertNotEquals(TrackingIntents.userGeofence(ctx), TrackingIntents.geofence(ctx))
  }

  @Test
  fun theUserGeofencePendingIntentTargetsTheTransitionReceiver() {
    assertNull(find(7213, GeofenceTransitionReceiver::class.java))
    TrackingIntents.userGeofence(ctx)
    assertNotNull(find(7213, GeofenceTransitionReceiver::class.java))
  }

  @Test
  fun cancellingTheUserGeofencePendingIntentLeavesTheStationaryOneAlone() {
    TrackingIntents.geofence(ctx)
    TrackingIntents.userGeofence(ctx)
    TrackingIntents.userGeofence(ctx).cancel()
    assertNull(find(7213, GeofenceTransitionReceiver::class.java))
    assertNotNull(find(7211, StationaryGeofenceReceiver::class.java))
  }

  @Test
  fun cancellingTheStationaryPendingIntentLeavesTheUserOneAlone() {
    TrackingIntents.geofence(ctx)
    TrackingIntents.userGeofence(ctx)
    TrackingIntents.geofence(ctx).cancel()
    assertNull(find(7211, StationaryGeofenceReceiver::class.java))
    assertNotNull(find(7213, GeofenceTransitionReceiver::class.java))
  }

  @Test
  fun theTransitionReceiverIgnoresAnIntentWithoutAnEvent() {
    GeofenceTransitionReceiver().onReceive(ctx, Intent())
    GeofenceTransitionReceiver().onReceive(ctx, Intent("test.invalid.wisetracker.NOT_A_GEOFENCE_EVENT"))
  }

  @Test
  fun aGroupRequestCarriesItsInitialTriggerAndOneGeofencePerRow() {
    fun row(id: Long, dwell: Boolean = false, delayMs: Long = 0) =
      StoredGeofence(id, GeofenceDefinition("g$id", 1.0, 2.0, 100.0, true, true, dwell, delayMs, null), 0, 0, null)
    val client = PlayGeofenceOsClient(ctx)
    val groups = GeofenceRegistrationPlan.split(listOf(row(1), row(2, dwell = true, delayMs = 5_000), row(3)), setOf(2L), false)
    val requests = groups.map { client.buildRequest(it) }
    assertEquals(listOf(GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_DWELL, 0), requests.map { it.initialTrigger })
    assertEquals(listOf(listOf(GeofenceRequestId.of(1), GeofenceRequestId.of(3)), listOf(GeofenceRequestId.of(2))), requests.map { r -> r.geofences.map { it.requestId } })
  }

  @Test
  fun theStateReadsTheRuntimeSettingsTheBootIdAndTheLoweredCapacity() {
    var settings = GeofenceSettings(true, GeofenceTrackingMode.GEOFENCES, 1500.0)
    val registry = InMemoryRegistry()
    val capacity = LoweredCapacity(registry) { }
    val state = AndroidGeofenceState(ctx, { settings }, capacity)
    assertTrue(state.enabled)
    assertEquals(GeofenceTrackingMode.GEOFENCES, state.trackingMode)
    assertEquals(1500.0, state.proximityRadius, 0.0)
    assertEquals(AndroidBootId.current(ctx), state.epoch())
    assertNull(state.maxRegisterableRadius())
    assertEquals(96, state.capacity())
    for (id in 1L..40L) registry.rows.add(MonitoredGeofence(id, GeofenceRequestId.of(id), "g$id", "e", MonitoredState.ACTIVE))
    capacity.lowerAfterTooMany()
    assertEquals(40, state.capacity())
    settings = GeofenceSettings(false, GeofenceTrackingMode.LOCATION, 1000.0)
    assertFalse(state.enabled)
  }

  private fun geofence(id: Long) =
    StoredGeofence(
      id, GeofenceDefinition("gf-$id", -20.0 + id * 0.01, -30.0, 100.0, true, true, false, 0L, null), 0, 0, null,
    )

  private fun playServicesAvailable() =
    GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) == ConnectionResult.SUCCESS

  private fun grantLocation() {
    val pkg = ctx.packageName
    for (p in listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION", "android.permission.ACCESS_BACKGROUND_LOCATION")) {
      runCatching { instrumentation.uiAutomation.grantRuntimePermission(pkg, p) }
    }
  }

  /** Real Play services: add two, remove them, and see what removing an id the OS never had returns. */
  @Test
  fun theOsClientAddsAndRemovesRegistrationsAndRemovingAnUnknownIdSucceeds() {
    assumeTrue("Play services not available", playServicesAvailable())
    grantLocation()
    val client = PlayGeofenceOsClient(ctx, timeoutMs = 20_000L)
    val rows = listOf(geofence(9_001), geofence(9_002))
    val ids = rows.map { GeofenceRequestId.of(it.id) }
    try {
      assertEquals(OsAddResult.OK, client.add(rows))
      assertTrue(client.remove(ids))
      assertTrue("removing ids the OS no longer holds", client.remove(ids))
      assertTrue(client.remove(listOf(GeofenceRequestId.of(9_999))))
    } finally {
      runCatching { client.remove(ids) }
    }
  }

  @Test
  fun theOsClientRejectsAnInvalidGeofenceAsFailedWithoutThrowing() {
    assumeTrue("Play services not available", playServicesAvailable())
    grantLocation()
    val client = PlayGeofenceOsClient(ctx, timeoutMs = 20_000L)
    val bad = StoredGeofence(9_003, GeofenceDefinition("bad", 0.0, 0.0, -1.0, true, true, false, 0L, null), 0, 0, null)
    assertEquals(OsAddResult.FAILED, client.add(listOf(bad)))
  }

  private class InMemoryRegistry : wisetracker.core.GeofenceRegistry {
    val rows = mutableListOf<MonitoredGeofence>()

    override fun load() = rows.toList()

    override fun saveAdding(rows: List<MonitoredGeofence>) = Unit

    override fun markRemoving(geofenceIds: List<Long>) = Unit

    override fun markActive(geofenceIds: List<Long>) = Unit

    override fun delete(geofenceIds: List<Long>) = Unit
  }
}
