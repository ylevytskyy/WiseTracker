package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

object AccuracyCases {
  @Suppress("UNCHECKED_CAST")
  fun run(json: Map<String, Any?>): List<String> {
    val cases = json["accuracyCases"] as? List<Map<String, Any?>> ?: return listOf("missing accuracyCases")
    val failures = mutableListOf<String>()
    cases.forEachIndexed { idx, item ->
      val id = item["id"] as? String ?: "case-$idx"
      val expectedRaw = item["expected"] as? String ?: ""
      val expectedRank = (item["rank"] as? Number)?.toInt() ?: -1
      val actual = DesiredAccuracy.fromPluginValue(item["input"])
      if (actual.wireName != expectedRaw) {
        failures.add("$id: expected $expectedRaw, got ${actual.wireName}")
      }
      if (actual.rank != expectedRank) {
        failures.add("$id: expected rank $expectedRank, got ${actual.rank}")
      }
    }
    return failures
  }
}

class FakeLocationProvider : LocationProviderPort {
  val startCalls = mutableListOf<MergedStreamSettings>()
  var stopCount = 0
  override var hasForegroundPermission: Boolean = true
  override var isApproximateOnly: Boolean = false

  override fun startOrUpdateStream(settings: MergedStreamSettings) {
    startCalls.add(settings)
  }

  override fun stopStream() {
    stopCount += 1
  }
}

class LocationAcquisitionTest {
  @Test
  fun aStreamLeftByADeadProcessIsRemovedOnlyWhenNoClientWantsLocations() {
    val provider = FakeLocationProvider()
    val hub = LocationHub(provider)
    // A fresh process: nothing was started here, yet the OS may still hold the request of the last one.
    hub.dropUnownedStream()
    assertEquals(1, provider.stopCount)
    val lease = hub.acquire("tracking", LocationStreamSettings(accuracy = DesiredAccuracy.HIGH, distanceFilterMeters = 0.0), {}, {})
    hub.dropUnownedStream()
    assertEquals(1, provider.stopCount, "a client still wants locations")
    hub.release(lease.leaseId)
    assertEquals(2, provider.stopCount)
  }

  @Test
  fun convertsDesiredAccuracyAtBoundaryWithoutAndroidPriorityCollision() {
    assertEquals(DesiredAccuracy.LOW, DesiredAccuracy.fromPluginValue(100))
    assertEquals(DesiredAccuracy.NAVIGATION, DesiredAccuracy.fromPluginValue(-2))
    assertEquals(DesiredAccuracy.HIGH, DesiredAccuracy.fromPluginValue(-1))
    assertEquals(DesiredAccuracy.NAVIGATION, DesiredAccuracy.finest(DesiredAccuracy.LOW, DesiredAccuracy.NAVIGATION))
    assertEquals(DesiredAccuracy.MEDIUM, DesiredAccuracy.finest(DesiredAccuracy.MEDIUM, DesiredAccuracy.VERY_LOW))
  }

  @Test
  fun hubMergesFinestAccuracySmallestDistanceFilterAndNeverStopsOtherClients() {
    val provider = FakeLocationProvider()
    val hub = LocationHub(provider)

    val tracking =
      hub.acquire(
        owner = "tracking",
        settings =
          LocationStreamSettings(
            accuracy = DesiredAccuracy.LOW,
            distanceFilterMeters = 50.0,
            intervalMs = 5000L,
            fastestIntervalMs = 2000L,
            deferTimeMs = 10_000L,
            allowsBackgroundUpdates = true,
          ),
        onLocation = {},
        onError = {},
      )

    assertEquals(1, provider.startCalls.size)
    assertEquals(DesiredAccuracy.LOW, provider.startCalls[0].accuracy)
    assertEquals(50.0, provider.startCalls[0].distanceFilterMeters)
    assertEquals(10_000L, provider.startCalls[0].deferTimeMs)
    assertTrue(provider.startCalls[0].allowsBackgroundUpdates)

    val watch =
      hub.acquire(
        owner = "watch-1",
        settings =
          LocationStreamSettings(
            accuracy = DesiredAccuracy.HIGH,
            distanceFilterMeters = 0.0,
            intervalMs = 1000L,
            fastestIntervalMs = -1L,
            deferTimeMs = 0L,
            allowsBackgroundUpdates = false,
          ),
        onLocation = {},
        onError = {},
      )

    assertEquals(2, provider.startCalls.size)
    assertEquals(DesiredAccuracy.HIGH, provider.startCalls[1].accuracy)
    assertEquals(0.0, provider.startCalls[1].distanceFilterMeters)
    assertEquals(1000L, provider.startCalls[1].intervalMs)
    assertEquals(0L, provider.startCalls[1].deferTimeMs)
    assertTrue(provider.startCalls[1].allowsBackgroundUpdates)

    hub.release(watch.leaseId)
    assertEquals(0, provider.stopCount)
    assertEquals(3, provider.startCalls.size)
    assertEquals(DesiredAccuracy.LOW, provider.startCalls[2].accuracy)
    assertEquals(50.0, provider.startCalls[2].distanceFilterMeters)

    hub.release(tracking.leaseId)
    assertEquals(1, provider.stopCount)
  }

  @Test
  fun hubProcessesEveryFixInOrderAndAppliesPerClientDuplicateAndIntervalRules() {
    val provider = FakeLocationProvider()
    val hub = LocationHub(provider)

    val receivedStrict = mutableListOf<Long>()
    val receivedIdentical = mutableListOf<Long>()
    val receivedThrottled = mutableListOf<Long>()

    hub.acquire(
      owner = "strict",
      settings = LocationStreamSettings(accuracy = DesiredAccuracy.HIGH, distanceFilterMeters = 0.0, allowIdenticalLocations = false),
      onLocation = { receivedStrict.add(it.elapsedRealtimeMs) },
      onError = {},
    )
    hub.acquire(
      owner = "allow-dup",
      settings = LocationStreamSettings(accuracy = DesiredAccuracy.HIGH, distanceFilterMeters = 0.0, allowIdenticalLocations = true),
      onLocation = { receivedIdentical.add(it.elapsedRealtimeMs) },
      onError = {},
    )
    hub.acquire(
      owner = "throttled",
      settings =
        LocationStreamSettings(
          accuracy = DesiredAccuracy.HIGH,
          distanceFilterMeters = 0.0,
          intervalMs = 5000L,
          allowIdenticalLocations = false,
        ),
      onLocation = { receivedThrottled.add(it.elapsedRealtimeMs) },
      onError = {},
    )

    val fix1 = LocationFix(latitude = 50.45, longitude = 30.52, accuracy = 8.0, timestampMs = 1_700_000_000_000L, elapsedRealtimeMs = 10_000L)
    val fix1Dup = LocationFix(latitude = 50.45, longitude = 30.52, accuracy = 8.0, timestampMs = 1_700_000_000_000L, elapsedRealtimeMs = 11_000L)
    val fix2SameCoordsNewTime = LocationFix(latitude = 50.45, longitude = 30.52, accuracy = 8.0, timestampMs = 1_700_000_002_000L, elapsedRealtimeMs = 12_000L)
    val fix3AfterInterval = LocationFix(latitude = 50.46, longitude = 30.53, accuracy = 6.0, timestampMs = 1_700_000_006_000L, elapsedRealtimeMs = 16_000L)

    hub.deliverLocations(listOf(fix1, fix1Dup, fix2SameCoordsNewTime, fix3AfterInterval))

    assertEquals(listOf(10_000L, 12_000L, 16_000L), receivedStrict)
    assertEquals(listOf(10_000L, 11_000L, 12_000L, 16_000L), receivedIdentical)
    assertEquals(listOf(10_000L, 16_000L), receivedThrottled)
  }

  @Test
  fun getCurrentPositionCollectsSamplesEmitsNonPersistedIntermediatesAndReturnsBest() {
    val clock = FakeProtectedClock(50_000L)
    val timer = FakeTimerScheduler()
    val provider = FakeLocationProvider()
    val hub = LocationHub(provider)
    val store = FakeLocationStore()
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationHub = hub,
        locationStore = store,
        clock = clock,
        timerScheduler = timer,
      )
    try {
      val emitted = mutableListOf<TrackingEvent<Any?>>()
      runtime.attachBridge("b1") { emitted.add(it) }
      runtime.ready(
        "b1",
        mapOf(
          "geolocation" to mapOf("stationaryRadius" to 10),
          "persistence" to mapOf("extras" to mapOf("env" to "cfg", "shared" to "cfg")),
        ),
      ).get()
      runtime.start().get()

      val future =
        runtime.getCurrentPosition(
          mapOf("samples" to 3, "extras" to mapOf("shared" to "call", "req" to 1)),
        )

      val deadline = System.nanoTime() + 2_000_000_000L
      while (hub.activeLeaseCount == 0 && System.nanoTime() < deadline) {
        Thread.sleep(5)
      }
      assertEquals(1, hub.activeLeaseCount)

      // Pre-request cached fix must be ignored
      hub.deliverLocations(
        listOf(LocationFix(latitude = 1.0, longitude = 1.0, accuracy = 5.0, timestampMs = 1_700_000_000_000L, elapsedRealtimeMs = 49_000L))
      )
      assertEquals(1, hub.activeLeaseCount)

      hub.deliverLocations(
        listOf(
          LocationFix(latitude = 50.1, longitude = 30.1, accuracy = 30.0, timestampMs = 1_700_000_001_000L, elapsedRealtimeMs = 50_100L),
          LocationFix(latitude = 50.2, longitude = 30.2, accuracy = 12.0, timestampMs = 1_700_000_002_000L, elapsedRealtimeMs = 50_200L),
          LocationFix(latitude = 50.3, longitude = 30.3, accuracy = 18.0, timestampMs = 1_700_000_003_000L, elapsedRealtimeMs = 50_300L),
        )
      )

      val result = future.get()
      assertEquals(0, hub.activeLeaseCount)
      assertEquals(1, provider.stopCount)

      @Suppress("UNCHECKED_CAST")
      val coords = result["coords"] as Map<String, Any?>
      @Suppress("UNCHECKED_CAST")
      val extras = result["extras"] as Map<String, Any?>
      assertEquals(12.0, coords["accuracy"])
      assertEquals(50.2, coords["latitude"])
      assertEquals(false, result["sample"])
      assertEquals("cfg", extras["env"])
      assertEquals("call", extras["shared"])
      assertEquals(1, extras["req"])

      val locEvents = emitted.filter { it.name == "location" }
      assertEquals(4, locEvents.size)
      @Suppress("UNCHECKED_CAST")
      val sampleFlags = locEvents.map { (it.payload as Map<String, Any?>)["sample"] }
      assertEquals(listOf<Any?>(true, true, true, false), sampleFlags)
      assertEquals(1, store.inserted.size)
      assertEquals(InsertSource.CURRENT_POSITION, store.inserted[0].source)
      assertEquals(false, store.inserted[0].sample)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun getCurrentPositionUsesMonotonicCacheAndTimesOutWith408WhenGateFails() {
    val clock = FakeProtectedClock(100_000L)
    val timer = FakeTimerScheduler()
    val provider = FakeLocationProvider()
    val hub = LocationHub(provider)
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationHub = hub,
        clock = clock,
        timerScheduler = timer,
      )
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1").get()

      hub.deliverLocations(
        listOf(LocationFix(latitude = 40.0, longitude = -70.0, accuracy = 15.0, timestampMs = 1_700_000_000_000L, elapsedRealtimeMs = 95_000L))
      )

      val cached = runtime.getCurrentPosition(mapOf("maximumAge" to 10_000, "desiredAccuracy" to 20)).get()
      assertEquals(0, provider.startCalls.size)
      @Suppress("UNCHECKED_CAST")
      assertEquals(40.0, (cached["coords"] as Map<String, Any?>)["latitude"])

      val timeoutFuture =
        runtime.getCurrentPosition(mapOf("maximumAge" to 10_000, "desiredAccuracy" to 10, "timeout" to 0.1))
      val deadline = System.nanoTime() + 2_000_000_000L
      while (timer.scheduled.isEmpty() && System.nanoTime() < deadline) {
        Thread.sleep(5)
      }
      assertEquals(1000L, timer.scheduled.last().delayMs)
      timer.fireAll()

      val ex = kotlin.runCatching { timeoutFuture.get() }.exceptionOrNull()
      val cause = ex?.cause as? LocationRequestException
      assertEquals(LocationErrorCode.TIMEOUT, cause?.errorCode)
      assertEquals(0, hub.activeLeaseCount)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun getCurrentPositionApproximatePermissionReturnsFirstFixImmediately() {
    val clock = FakeProtectedClock(10_000L)
    val timer = FakeTimerScheduler()
    val provider = FakeLocationProvider().apply { isApproximateOnly = true }
    val hub = LocationHub(provider)
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, locationHub = hub, clock = clock, timerScheduler = timer)
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1").get()

      val future = runtime.getCurrentPosition(mapOf("samples" to 5, "desiredAccuracy" to 5))
      val deadline = System.nanoTime() + 2_000_000_000L
      while (hub.activeLeaseCount == 0 && System.nanoTime() < deadline) {
        Thread.sleep(5)
      }
      hub.deliverLocations(
        listOf(LocationFix(latitude = 51.5, longitude = -0.1, accuracy = 1500.0, timestampMs = 1_700_000_000_000L, elapsedRealtimeMs = 10_500L))
      )
      val res = future.get()
      @Suppress("UNCHECKED_CAST")
      assertEquals(1500.0, (res["coords"] as Map<String, Any?>)["accuracy"])
      assertEquals(0, hub.activeLeaseCount)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun watchPositionEmitsPerFixTimeoutWithoutKillingStreamAndCleansUpPerBridge() {
    val clock = FakeProtectedClock(20_000L)
    val timer = FakeTimerScheduler()
    val provider = FakeLocationProvider()
    val hub = LocationHub(provider)
    val store = FakeLocationStore()
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationHub = hub,
        locationStore = store,
        clock = clock,
        timerScheduler = timer,
      )
    try {
      val events = mutableListOf<TrackingEvent<Any?>>()
      runtime.attachBridge("b1") { events.add(it) }
      runtime.ready("b1").get()

      runtime.watchPosition("b1", "w-1", mapOf("interval" to 1000, "timeout" to 5000, "persist" to true)).get()
      assertEquals(1, hub.activeLeaseCount)

      timer.fireAll()
      assertEquals(1, hub.activeLeaseCount)
      assertTrue(events.any { it.name == "watchpositionerror" && it.watchId == "w-1" && it.payload == 408 })

      hub.deliverLocations(
        listOf(LocationFix(latitude = 48.85, longitude = 2.35, accuracy = 9.0, timestampMs = 1_700_000_010_000L, elapsedRealtimeMs = 26_000L))
      )
      runtime.getState().get() // flush queued watch persistence + emit
      assertTrue(events.any { it.name == "watchposition" && it.watchId == "w-1" })
      assertEquals(1, store.inserted.size)
      assertEquals(InsertSource.WATCH, store.inserted[0].source)

      runtime.detachBridge("b1")
      runtime.getState().get() // flush detach on command queue
      assertEquals(0, hub.activeLeaseCount)
      assertEquals(1, provider.stopCount)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun hubEnforcesDownstreamDistanceFilterPerClient() {
    val provider = FakeLocationProvider()
    val hub = LocationHub(provider)

    val trackingFixes = mutableListOf<Double>()
    val watchFixes = mutableListOf<Double>()

    hub.acquire(
      owner = "tracking-50m",
      settings = LocationStreamSettings(accuracy = DesiredAccuracy.HIGH, distanceFilterMeters = 50.0),
      onLocation = { trackingFixes.add(it.latitude) },
      onError = {},
    )
    hub.acquire(
      owner = "watch-0m",
      settings = LocationStreamSettings(accuracy = DesiredAccuracy.HIGH, distanceFilterMeters = 0.0),
      onLocation = { watchFixes.add(it.latitude) },
      onError = {},
    )

    hub.deliverLocations(
      listOf(
        LocationFix(latitude = 50.0000, longitude = 30.0, accuracy = 5.0, timestampMs = 1000L, elapsedRealtimeMs = 1000L),
        LocationFix(latitude = 50.0001, longitude = 30.0, accuracy = 5.0, timestampMs = 2000L, elapsedRealtimeMs = 2000L),
        LocationFix(latitude = 50.0010, longitude = 30.0, accuracy = 5.0, timestampMs = 3000L, elapsedRealtimeMs = 3000L),
      )
    )

    assertEquals(listOf(50.0000, 50.0001, 50.0010), watchFixes)
    assertEquals(listOf(50.0000, 50.0010), trackingFixes)
  }

  @Test
  fun getCurrentPositionOverridesSlowIntervalClientAndReturnsBestPartialOnTimeout() {
    val clock = FakeProtectedClock(10_000L)
    val timer = FakeTimerScheduler()
    val provider = FakeLocationProvider()
    val hub = LocationHub(provider)
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, locationHub = hub, clock = clock, timerScheduler = timer)
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1").get()

      val slow =
        hub.acquire(
          owner = "slow-watch",
          settings = LocationStreamSettings(accuracy = DesiredAccuracy.LOW, distanceFilterMeters = 0.0, intervalMs = 30_000L),
          onLocation = {},
          onError = {},
        )
      assertEquals(30_000L, hub.activeMergedSettings?.intervalMs)

      val future = runtime.getCurrentPosition(mapOf("samples" to 5, "desiredAccuracy" to 5))
      val deadline = System.nanoTime() + 2_000_000_000L
      while (hub.activeLeaseCount < 2 && System.nanoTime() < deadline) {
        Thread.sleep(5)
      }
      assertEquals(1000L, hub.activeMergedSettings?.intervalMs)

      hub.deliverLocations(
        listOf(
          LocationFix(latitude = 50.1, longitude = 30.1, accuracy = 25.0, timestampMs = 10_100L, elapsedRealtimeMs = 10_100L),
          LocationFix(latitude = 50.2, longitude = 30.2, accuracy = 14.0, timestampMs = 10_200L, elapsedRealtimeMs = 10_200L),
        )
      )
      timer.fireAll()

      val res = future.get()
      @Suppress("UNCHECKED_CAST")
      assertEquals(14.0, (res["coords"] as Map<String, Any?>)["accuracy"])
      assertEquals(1, hub.activeLeaseCount)
      assertEquals(30_000L, hub.activeMergedSettings?.intervalMs)
      hub.release(slow.leaseId)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun permissionDeniedRejectsGetCurrentPositionAndPreventsZombieWatch() {
    val timer = FakeTimerScheduler()
    val provider = FakeLocationProvider().apply { hasForegroundPermission = false }
    val hub = LocationHub(provider)
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, locationHub = hub, timerScheduler = timer)
    try {
      val events = mutableListOf<TrackingEvent<Any?>>()
      runtime.attachBridge("b1") { events.add(it) }
      runtime.ready("b1").get()

      val ex = kotlin.runCatching { runtime.getCurrentPosition().get() }.exceptionOrNull()
      assertEquals(LocationErrorCode.PERMISSION_DENIED, (ex?.cause as? LocationRequestException)?.errorCode)

      runtime.watchPosition("b1", "w-denied", emptyMap()).get()
      assertEquals(0, hub.activeLeaseCount)
      assertEquals(0, timer.scheduled.size)
      assertTrue(events.any { it.name == "watchpositionerror" && it.watchId == "w-denied" && it.payload == 1 })
    } finally {
      runtime.close()
    }
  }

  @Test
  fun persistFalseAndMaxRecordsZeroGatePersistence() {
    val clock = FakeProtectedClock(10_000L)
    val provider = FakeLocationProvider()
    val hub = LocationHub(provider)
    val store = FakeLocationStore()
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, locationHub = hub, locationStore = store, clock = clock)
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1").get()
      runtime.start().get()

      hub.deliverLocations(
        listOf(LocationFix(latitude = 50.0, longitude = 30.0, accuracy = 5.0, timestampMs = 10_000L, elapsedRealtimeMs = 9_500L))
      )
      runtime.getCurrentPosition(mapOf("maximumAge" to 5000, "persist" to false)).get()
      assertEquals(0, store.inserted.size)

      runtime.setConfig(mapOf("persistence" to mapOf("maxRecordsToPersist" to 0))).get()
      runtime.getCurrentPosition(mapOf("maximumAge" to 5000, "persist" to true)).get()
      assertEquals(0, store.inserted.size)
    } finally {
      runtime.close()
    }
  }
}

class FakeProtectedClock(var currentMs: Long) : ProtectedClock {
  override fun nowMs(): Long = currentMs
}

class FakeTimerScheduler : LocationTimerScheduler {
  data class ScheduledItem(val id: String, val delayMs: Long, val block: () -> Unit)
  val scheduled = java.util.concurrent.CopyOnWriteArrayList<ScheduledItem>()

  override fun schedule(delayMs: Long, block: () -> Unit): CancellableTimer {
    val item = ScheduledItem(java.util.UUID.randomUUID().toString(), delayMs, block)
    scheduled.add(item)
    return CancellableTimer { scheduled.removeIf { it.id == item.id } }
  }

  fun fireAll() {
    val items = scheduled.toList()
    scheduled.clear()
    for (item in items) {
      item.block()
    }
  }
}

class FakeLocationStore : TrackingLocationStorePort {
  val inserted = mutableListOf<LocationRecordInput>()
  override fun insertLocation(
    input: LocationRecordInput,
    enabled: Boolean,
    config: NormalizedConfig,
    nowMs: Long,
  ): InsertLocationResult {
    if (!PersistencePolicy.shouldPersist(input.source, input.sample, input.requestedPersist, enabled, config)) {
      return InsertLocationResult.Skipped
    }
    inserted.add(input)
    return InsertLocationResult.Inserted(inserted.size.toLong(), input.uuid)
  }
}
