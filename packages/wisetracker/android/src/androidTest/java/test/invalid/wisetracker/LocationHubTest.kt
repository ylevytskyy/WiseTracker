package test.invalid.wisetracker

import android.app.PendingIntent
import android.location.Location
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import wisetracker.core.ConfigPlatform
import wisetracker.core.DesiredAccuracy
import wisetracker.core.LocationFix
import wisetracker.core.LocationHub
import wisetracker.core.LocationProviderPort
import wisetracker.core.LocationStreamSettings
import wisetracker.core.MergedStreamSettings
import wisetracker.core.TrackingRuntimeCore

@RunWith(AndroidJUnit4::class)
class LocationHubTest {
  private lateinit var dir: File

  @Before
  fun setUp() {
    val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    dir = File(ctx.cacheDir, "wt-loc-hub-${UUID.randomUUID()}").apply { mkdirs() }
  }

  @After
  fun tearDown() {
    dir.deleteRecursively()
  }

  @Test
  fun pluginLow100MapsToPriorityLowPowerNeverPriorityHighAccuracy() {
    // Critical regression check from spec §4.1: plugin 100 (Low) must NOT collide with
    // Android Priority.PRIORITY_HIGH_ACCURACY (which also has integer value 100).
    val accuracy = DesiredAccuracy.fromPluginValue(100)
    assertEquals(DesiredAccuracy.LOW, accuracy)
    val priority = AndroidLocationRequestMapper.toPriority(accuracy)
    assertEquals(Priority.PRIORITY_LOW_POWER, priority)
    assertNotEquals(Priority.PRIORITY_HIGH_ACCURACY, priority)

    assertEquals(Priority.PRIORITY_HIGH_ACCURACY, AndroidLocationRequestMapper.toPriority(DesiredAccuracy.NAVIGATION))
    assertEquals(Priority.PRIORITY_HIGH_ACCURACY, AndroidLocationRequestMapper.toPriority(DesiredAccuracy.HIGH))
    // Balanced power turns GPS off after seconds, and Wi-Fi fixes on a road are too rough to keep.
    assertEquals(Priority.PRIORITY_HIGH_ACCURACY, AndroidLocationRequestMapper.toPriority(DesiredAccuracy.MEDIUM))
    assertEquals(Priority.PRIORITY_PASSIVE, AndroidLocationRequestMapper.toPriority(DesiredAccuracy.VERY_LOW))
    assertEquals(Priority.PRIORITY_PASSIVE, AndroidLocationRequestMapper.toPriority(DesiredAccuracy.LOWEST))
  }

  @Test
  fun locationRequestMapperHandlesDistanceBasedTimeBasedFastestDeferAndFreshSingleFix() {
    val distanceMerged =
      MergedStreamSettings(
        accuracy = DesiredAccuracy.HIGH,
        distanceFilterMeters = 25.0,
        intervalMs = 15_000L,
        fastestIntervalMs = 5000L,
        deferTimeMs = 10_000L,
        allowsBackgroundUpdates = true,
      )
    val distReq = AndroidLocationRequestMapper.buildLocationRequest(distanceMerged)
    assertEquals(Priority.PRIORITY_HIGH_ACCURACY, distReq.priority)
    assertEquals(25f, distReq.minUpdateDistanceMeters, 0.01f)
    assertEquals(AndroidLocationRequestMapper.DISTANCE_TRACKING_BASE_INTERVAL_MS, distReq.intervalMillis)
    assertEquals(AndroidLocationRequestMapper.DISTANCE_TRACKING_BASE_INTERVAL_MS, distReq.minUpdateIntervalMillis)
    assertEquals(10_000L, distReq.maxUpdateDelayMillis)

    val timeMerged =
      MergedStreamSettings(
        accuracy = DesiredAccuracy.MEDIUM,
        distanceFilterMeters = 0.0,
        intervalMs = 5000L,
        fastestIntervalMs = 2000L,
        deferTimeMs = 0L,
        allowsBackgroundUpdates = false,
      )
    val timeReq = AndroidLocationRequestMapper.buildLocationRequest(timeMerged)
    assertEquals(Priority.PRIORITY_HIGH_ACCURACY, timeReq.priority)
    assertEquals(0f, timeReq.minUpdateDistanceMeters, 0.01f)
    assertEquals(5000L, timeReq.intervalMillis)
    assertEquals(2000L, timeReq.minUpdateIntervalMillis)

    val freshReq = AndroidLocationRequestMapper.buildFreshCurrentLocationRequest(timeoutMs = 500L)
    assertEquals(Priority.PRIORITY_HIGH_ACCURACY, freshReq.priority)
    assertEquals(0L, freshReq.maxUpdateAgeMillis)
    assertEquals(1000L, freshReq.durationMillis)
  }

  @Test
  fun multiClientLeasesPersistToTrackingDatabaseAndStoppingOneClientNeverStopsAnother() {
    val db = TrackingDatabase(dir)
    val provider =
      object : LocationProviderPort {
        override val hasForegroundPermission = true
        override val isApproximateOnly = false
        val starts = mutableListOf<MergedStreamSettings>()
        var stops = 0
        override fun startOrUpdateStream(settings: MergedStreamSettings) {
          starts.add(settings)
        }
        override fun stopStream() {
          stops += 1
        }
      }
    val hub = LocationHub(provider)
    val clock = MonotonicClock()
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationHub = hub,
        locationStore = db,
        clock = clock,
      )
    try {
      runtime.attachBridge("emu-b1") {}
      runtime.ready("emu-b1").get()
      runtime.start().get()

      val trackingLease =
        hub.acquire(
          owner = "tracking",
          settings = LocationStreamSettings(accuracy = DesiredAccuracy.LOW, distanceFilterMeters = 50.0),
          onLocation = {},
          onError = {},
        )
      val future = runtime.getCurrentPosition(mapOf("samples" to 2, "desiredAccuracy" to 15))
      val deadline = System.nanoTime() + 2_000_000_000L
      while (hub.activeLeaseCount < 2 && System.nanoTime() < deadline) {
        Thread.sleep(5)
      }
      assertEquals(DesiredAccuracy.HIGH, hub.activeMergedSettings?.accuracy)

      val loc =
        Location("fused").apply {
          latitude = 50.4501
          longitude = 30.5234
          accuracy = 7.0f
          time = System.currentTimeMillis()
          elapsedRealtimeNanos = (clock.nowMs() + 10L) * 1_000_000L
        }
      hub.deliverLocations(
        listOf(AndroidLocationRequestMapper.toLocationFix(loc, clock.nowMs(), System.currentTimeMillis()))
      )

      val result = future.get()
      assertTrue(result.containsKey("uuid"))
      assertEquals(1, db.getCount())
      // Stopping getCurrentPosition lease must NEVER stop the concurrent tracking lease!
      assertEquals(0, provider.stops)
      assertEquals(1, hub.activeLeaseCount)
      assertEquals(DesiredAccuracy.LOW, hub.activeMergedSettings?.accuracy)

      hub.release(trackingLease.leaseId)
      assertEquals(1, provider.stops)
    } finally {
      runtime.close()
      db.close()
    }
  }

  @Test
  fun theStreamIsABroadcastExceptForFixesAReceiverWaitsForWhileItHoldsItsOwnBroadcast() {
    // Broadcast: reaches an app the system froze. Callback: the next broadcast is not delivered while one is being handled.
    assertEquals(listOf("request PendingIntent", "remove PendingIntent"), deliveryOf(duringBroadcast = false))
    assertEquals(listOf("request callback", "remove callback"), deliveryOf(duringBroadcast = true))
  }

  private fun deliveryOf(duringBroadcast: Boolean): List<String> {
    val calls = mutableListOf<String>()
    val client =
      Proxy.newProxyInstance(javaClass.classLoader, arrayOf(FusedLocationProviderClient::class.java)) { _, method, args ->
        val how = if (args.any { it is PendingIntent }) "PendingIntent" else if (args.any { it is LocationCallback }) "callback" else "other"
        calls += method.name.removeSuffix("LocationUpdates") + " " + how
        Tasks.forResult<Void>(null)
      } as FusedLocationProviderClient
    val provider = AndroidLocationProvider(InstrumentationRegistry.getInstrumentation().targetContext, client, duringBroadcast = duringBroadcast)
    val hub = LocationHub(provider).also { provider.hub = it }
    hub.release(hub.acquire("test", LocationStreamSettings(accuracy = DesiredAccuracy.HIGH), onLocation = {}, onError = {}).leaseId)
    return calls
  }

  @Test
  fun androidProviderProcessesEveryFixInLocationResultLocationsInOrder() {
    val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    val provider = AndroidLocationProvider(ctx)
    val hub = LocationHub(provider)
    provider.hub = hub

    val receivedLats = mutableListOf<Double>()
    val lease =
      hub.acquire(
        owner = "batch-reader",
        settings = LocationStreamSettings(accuracy = DesiredAccuracy.HIGH, distanceFilterMeters = 0.0, allowIdenticalLocations = true),
        onLocation = { receivedLats.add(it.latitude) },
        onError = {},
      )
    try {
      val nowWall = System.currentTimeMillis()
      val baseNano = 100_000_000_000L
      val locs =
        listOf(50.10, 50.20, 50.30).mapIndexed { i, lat ->
          Location("fused").apply {
            latitude = lat
            longitude = 30.50
            accuracy = 8f
            time = nowWall + i * 1000L
            elapsedRealtimeNanos = baseNano + i * 1_000_000_000L
          }
        }
      provider.handleLocationResult(LocationResult.create(locs))
      assertEquals(listOf(50.10, 50.20, 50.30), receivedLats)
    } finally {
      hub.release(lease.leaseId)
    }
  }
}
