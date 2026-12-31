package test.invalid.wisetracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Design review fix 8 on a real phone: Play services fires an exit at once when the proximity geofence is re-added with
 * exitIfOutside and the device is already outside, and stays silent for the plain re-add (initial trigger 0). Runs only with the
 * instrumentation argument proximityDevice=1 (about 3 min, needs a device location); the centre is made-up open sea, never logged.
 * Uses its own request id and a non-exported receiver, so it never touches the app's proximity geofence and no other app can fake an event.
 */
class ProximityTriggerDeviceTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val ctx = instrumentation.targetContext
  private val client = LocationServices.getGeofencingClient(ctx)
  private val port = AndroidProximityTriggerPort(ctx)
  private val events = LinkedBlockingQueue<GeofencingEvent>()
  private val receiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) {
        GeofencingEvent.fromIntent(intent)?.let { events.add(it) }
      }
    }
  private lateinit var pending: PendingIntent

  @Before
  fun setUp() {
    assumeTrue(InstrumentationRegistry.getArguments().getString("proximityDevice") == "1")
    val ui = instrumentation.uiAutomation
    ui.grantRuntimePermission(ctx.packageName, Manifest.permission.ACCESS_FINE_LOCATION)
    ui.grantRuntimePermission(ctx.packageName, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    val filter = IntentFilter(ACTION)
    if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) else ctx.registerReceiver(receiver, filter)
    pending = PendingIntent.getBroadcast(ctx, 9901, Intent(ACTION).setPackage(ctx.packageName), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
  }

  @After
  fun tearDown() {
    if (!::pending.isInitialized) return
    runCatching { Tasks.await(client.removeGeofences(pending), 10, TimeUnit.SECONDS) }
    runCatching { ctx.unregisterReceiver(receiver) }
    pending.cancel()
  }

  @SuppressLint("MissingPermission")
  @Test
  fun aReAddWithExitIfOutsideFiresAtOnceWhenTheDeviceIsOutsideAndThePlainAddDoesNot() {
    Tasks.await(client.addGeofences(port.buildRequest(FAR_LAT, FAR_LON, 500.0, exitIfOutside = false, requestId = TEST_REQUEST_ID), pending), 10, TimeUnit.SECONDS)
    assertNull("plain add: no exit while already outside", events.poll(60, TimeUnit.SECONDS))
    val startMs = System.currentTimeMillis()
    Tasks.await(client.addGeofences(port.buildRequest(FAR_LAT, FAR_LON, 500.0, exitIfOutside = true, requestId = TEST_REQUEST_ID), pending), 10, TimeUnit.SECONDS)
    val event = events.poll(120, TimeUnit.SECONDS)
    assertNotNull("re-add with exitIfOutside: an exit within 120 s", event)
    event!!
    assertEquals(false, event.hasError())
    assertEquals(Geofence.GEOFENCE_TRANSITION_EXIT, event.geofenceTransition)
    assertEquals(listOf(TEST_REQUEST_ID), event.triggeringGeofences?.map { it.requestId })
    val loc = event.triggeringLocation
    // Evidence for the design's assumption that the exit brings its own location; logged without coordinates.
    Log.i(TAG, "exit after ${System.currentTimeMillis() - startMs} ms; triggeringLocation=${if (loc == null) "none" else "present accuracy=${loc.accuracy}"}")
  }

  private companion object {
    const val ACTION = "test.invalid.wisetracker.TEST_PROXIMITY"
    const val TAG = "WtProximityDeviceTest"
    const val TEST_REQUEST_ID = "wisetracker-proximity-device-test"
    // Made-up open sea, thousands of km from any land test site.
    const val FAR_LAT = -30.0
    const val FAR_LON = -20.0
  }
}
