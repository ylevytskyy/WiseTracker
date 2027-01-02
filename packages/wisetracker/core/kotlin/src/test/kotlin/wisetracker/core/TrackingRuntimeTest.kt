package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class TrackingRuntimeTest {
  @Test
  fun readyFlushesBufferedEventsAndUpdatesState() {
    val runtime = TrackingRuntimeCore()
    try {
      val delivered = CopyOnWriteArrayList<TrackingEvent<Any?>>()
      runtime.attachBridge("b1") { delivered.add(it) }
      runtime.emitEvent("heartbeat", mapOf("seq" to 1))
      assertTrue(delivered.isEmpty())

      val state = runtime.ready("b1", mapOf("distanceFilter" to 25)).get(2, TimeUnit.SECONDS)
      assertTrue(state.ready)
      assertFalse(state.enabled)
      assertEquals("location", state.trackingMode)
      assertEquals(1, delivered.size)
      assertEquals("heartbeat", delivered[0].name)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun startStopAndChangePaceUpdateStateAndEmitOrderedMotionTransition() {
    val runtime = TrackingRuntimeCore()
    try {
      val delivered = CopyOnWriteArrayList<TrackingEvent<Any?>>()
      runtime.attachBridge("b1") { delivered.add(it) }
      runtime.ready("b1", emptyMap()).get(2, TimeUnit.SECONDS)

      val started = runtime.start().get(2, TimeUnit.SECONDS)
      assertTrue(started.enabled)
      assertEquals("location", started.trackingMode)

      val moving = runtime.changePace(true).get(2, TimeUnit.SECONDS)
      assertTrue(moving.isMoving)

      val names = delivered.map { it.name }
      val locIdx = names.indexOf("location")
      val mcIdx = names.indexOf("motionchange")
      assertTrue(locIdx >= 0 && mcIdx >= 0, "Expected location and motionchange, got $names")
      assertTrue(locIdx < mcIdx, "Expected location before motionchange, got $names")

      val stopped = runtime.stop().get(2, TimeUnit.SECONDS)
      assertFalse(stopped.enabled)
      assertFalse(stopped.isMoving)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun bridgeDetachCleansBridgeWatchesWithoutStoppingNativeTracking() {
    val runtime = TrackingRuntimeCore()
    try {
      val b1Events = CopyOnWriteArrayList<String>()
      val b2Events = CopyOnWriteArrayList<String>()

      runtime.attachBridge("b1") { b1Events.add(it.name) }
      runtime.ready("b1", emptyMap()).get(2, TimeUnit.SECONDS)
      runtime.start().get(2, TimeUnit.SECONDS)
      runtime.watchPosition("b1", "w-1", emptyMap()).get(2, TimeUnit.SECONDS)
      assertEquals(setOf("w-1"), runtime.activeWatchIds())

      runtime.detachBridge("b1")

      val stateAfterDetach = runtime.getState().get(2, TimeUnit.SECONDS)
      assertTrue(stateAfterDetach.enabled)
      assertTrue(runtime.activeWatchIds().isEmpty())

      runtime.emitEvent("heartbeat", mapOf("afterReload" to true))
      assertTrue(b1Events.none { it == "heartbeat" })

      runtime.attachBridge("b2") { b2Events.add(it.name) }
      runtime.ready("b2", mapOf("reset" to false)).get(2, TimeUnit.SECONDS)
      assertEquals(listOf("heartbeat"), b2Events.toList())
    } finally {
      runtime.close()
    }
  }

  @Test
  fun deepCopyMapIsolatesNestedMapsAndListsFromCallerMutation() {
    val nestedList = mutableListOf<Any?>("a", mutableMapOf("k" to 1))
    val nestedMap = mutableMapOf<String, Any?>("list" to nestedList)
    val original = mutableMapOf<String, Any?>("nested" to nestedMap, "count" to 5)

    val copied = MapCopier.deepCopy(original)
    assertNotSame(original, copied)

    original["count"] = 99
    nestedList.add("mutated")
    @Suppress("UNCHECKED_CAST")
    (nestedList[1] as MutableMap<String, Any?>)["k"] = 999

    assertEquals(5, copied["count"])
    @Suppress("UNCHECKED_CAST")
    val copiedNested = copied["nested"] as Map<String, Any?>
    @Suppress("UNCHECKED_CAST")
    val copiedList = copiedNested["list"] as List<Any?>
    assertEquals(2, copiedList.size)
    @Suppress("UNCHECKED_CAST")
    assertEquals(1, (copiedList[1] as Map<String, Any?>)["k"])
  }

  @Test
  fun staleReadyAndDetachedBridgeWatchAreIgnoredAndStateReadyTracksDetach() {
    val runtime = TrackingRuntimeCore()
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1", mapOf("distanceFilter" to 20)).get(2, TimeUnit.SECONDS)

      runtime.detachBridge("b1")
      val detachedState = runtime.getState().get(2, TimeUnit.SECONDS)
      assertFalse(detachedState.ready)

      runtime.watchPosition("b1", "orphan", emptyMap()).get(2, TimeUnit.SECONDS)
      assertTrue(runtime.activeWatchIds().isEmpty())

      runtime.attachBridge("b2") {}
      val stale = runtime.ready("b1", mapOf("distanceFilter" to 999)).get(2, TimeUnit.SECONDS)
      assertFalse(stale.ready)
      assertEquals(20, stale.config["distanceFilter"])
    } finally {
      runtime.close()
    }
  }

  @Test
  fun atomicConfigCommitPersistsAndNotifiesDiffsWithoutResettingRuntimeFlags() {
    val store = InMemoryConfigStore()
    val diffs = mutableListOf<Set<String>>()
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        configStore = store,
        onConfigChanged = { diffs.add(it.changedKeys) },
      )
    try {
      runtime.attachBridge("b1") {}
      val readyState =
        runtime
          .ready(
            "b1",
            mapOf(
              "geolocation" to mapOf("distanceFilter" to 35),
              "http" to mapOf("url" to "https://example.invalid/a"),
            ),
          )
          .get(2, TimeUnit.SECONDS)
      assertFalse(readyState.isFirstBoot)
      assertEquals(35, readyState.normalizedConfig.valueAt("geolocation.distanceFilter"))
      assertEquals(35, store.savedConfig?.valueAt("geolocation.distanceFilter"))
      assertTrue(diffs.last().contains("geolocation.distanceFilter"))

      runtime.start().get(2, TimeUnit.SECONDS)
      assertEquals(RuntimeFlags(enabled = true, isMoving = false, trackingMode = "location"), store.savedFlags)

      val afterReset =
        runtime.reset(mapOf("http" to mapOf("url" to "https://example.invalid/b"))).get(2, TimeUnit.SECONDS)
      assertTrue(afterReset.enabled)
      assertEquals("location", afterReset.trackingMode)
      assertEquals(10, afterReset.normalizedConfig.valueAt("geolocation.distanceFilter"))
      assertEquals("https://example.invalid/b", afterReset.normalizedConfig.valueAt("http.url"))
      assertEquals(setOf("geolocation.distanceFilter", "http.url"), diffs.last())
    } finally {
      runtime.close()
    }
  }

  @Test
  fun unreadableConfigStartsStoppedOnDefaultsWithoutTouchingStoreAndRecoversOnReady() {
    val store = InMemoryConfigStore()
    store.forcedLoadResult = ConfigLoadResult.Unreadable("keystore unavailable before first unlock")
    store.savedFlags = RuntimeFlags(enabled = true, isMoving = true, trackingMode = "location")

    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = store)
    try {
      val restored = runtime.restore(EntryReason.APP_LAUNCH).get(2, TimeUnit.SECONDS)
      assertFalse(restored.enabled)
      assertFalse(restored.isMoving)
      assertTrue(restored.isFirstBoot)
      assertEquals(ConfigNormalizer.defaults(ConfigPlatform.ANDROID), restored.normalizedConfig)
      assertEquals(0, store.saveConfigCalls)
      assertEquals(0, store.saveFlagsCalls)

      store.forcedLoadResult = null
      runtime.attachBridge("b1") {}
      val recovered =
        runtime.ready("b1", mapOf("persistence" to mapOf("maxRecordsToPersist" to 50))).get(2, TimeUnit.SECONDS)
      assertFalse(recovered.isFirstBoot)
      assertEquals(50, recovered.normalizedConfig.valueAt("persistence.maxRecordsToPersist"))
      assertEquals(1, store.saveConfigCalls)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun anEventBeforeTheSavedStateWasReadKeepsTheSavedFlagsButACommandReplacesThem() {
    val store = InMemoryConfigStore()
    store.savedConfig = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)
    val sharing = RuntimeFlags(enabled = true, isMoving = false, trackingMode = "location")
    store.savedFlags = sharing
    val exit = MotionInput.StationaryExit(location = null, isCurrentRegion = true)
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = store)
    try {
      runtime.submitMotionInput(exit).get(2, TimeUnit.SECONDS)
      assertEquals(sharing, store.savedFlags)

      store.forcedLoadResult = ConfigLoadResult.Unreadable("keystore unavailable before first unlock")
      runtime.restore(EntryReason.APP_LAUNCH).get(2, TimeUnit.SECONDS)
      runtime.submitMotionInput(exit).get(2, TimeUnit.SECONDS)
      assertEquals(sharing, store.savedFlags)

      store.forcedLoadResult = null
      assertTrue(runtime.restore(EntryReason.APP_LAUNCH).get(2, TimeUnit.SECONDS).enabled)

      runtime.stop().get(2, TimeUnit.SECONDS)
      assertEquals(false, store.savedFlags?.enabled)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun restoreLoadsSavedConfigAndPlaintextRuntimeFlags() {
    val store = InMemoryConfigStore()
    store.savedConfig =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming = mapOf("http" to mapOf("url" to "https://persisted.invalid")),
        reset = true,
        platform = ConfigPlatform.ANDROID,
      ).current
    store.savedFlags = RuntimeFlags(enabled = true, isMoving = true, trackingMode = "location")

    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = store)
    try {
      val restored = runtime.restore(EntryReason.APP_LAUNCH).get(2, TimeUnit.SECONDS)
      assertFalse(restored.isFirstBoot)
      assertTrue(restored.enabled)
      assertTrue(restored.isMoving)
      assertEquals("https://persisted.invalid", restored.normalizedConfig.valueAt("http.url"))
    } finally {
      runtime.close()
    }
  }

  @Test
  fun readyResetFalseBeforeRestoreDoesNotOverwritePersistedConfig() {
    val store = InMemoryConfigStore()
    store.savedConfig =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming = mapOf("http" to mapOf("url" to "https://persisted.invalid/keep")),
        reset = true,
        platform = ConfigPlatform.ANDROID,
      ).current
    store.savedFlags = RuntimeFlags(enabled = true, isMoving = false, trackingMode = "location")

    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = store)
    try {
      runtime.attachBridge("b1") {}
      val state = runtime.ready("b1", mapOf("reset" to false)).get(2, TimeUnit.SECONDS)
      assertFalse(state.isFirstBoot)
      assertTrue(state.enabled)
      assertEquals("https://persisted.invalid/keep", state.normalizedConfig.valueAt("http.url"))
      assertEquals(0, store.saveConfigCalls)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun disablingPreventSuspendRevertsHeartbeatIntervalAndOutOfRangeFloatFallsBackToDefault() {
    val first =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.IOS),
        incoming = mapOf("app" to mapOf("preventSuspend" to true)),
        reset = true,
        platform = ConfigPlatform.IOS,
      ).current
    assertEquals(60, first.valueAt("app.heartbeatInterval"))

    val second =
      ConfigNormalizer.commit(
        current = first,
        incoming = mapOf("app" to mapOf("preventSuspend" to false)),
        reset = false,
        platform = ConfigPlatform.IOS,
      ).current
    assertEquals(-1, second.valueAt("app.heartbeatInterval"))

    val outOfRange =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming = mapOf("persistence" to mapOf("maxDaysToPersist" to Float.MAX_VALUE)),
        reset = true,
        platform = ConfigPlatform.ANDROID,
      ).current
    assertEquals(1, outOfRange.valueAt("persistence.maxDaysToPersist"))
  }
}

private class InMemoryConfigStore : ConfigStorePort {
  var savedConfig: NormalizedConfig? = null
  var savedFlags: RuntimeFlags? = null
  var forcedLoadResult: ConfigLoadResult? = null
  var saveConfigCalls = 0
  var saveFlagsCalls = 0

  override fun loadConfig(): ConfigLoadResult =
    forcedLoadResult ?: savedConfig?.let { ConfigLoadResult.Loaded(it) } ?: ConfigLoadResult.NotFound

  override fun saveConfig(config: NormalizedConfig) {
    saveConfigCalls += 1
    savedConfig = config
  }

  override fun loadRuntimeFlags(): RuntimeFlags? = savedFlags

  override fun saveRuntimeFlags(flags: RuntimeFlags) {
    saveFlagsCalls += 1
    savedFlags = flags
  }
}
