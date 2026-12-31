package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Hooks the Android adapters use to drive the foreground service from motion effects (Slice 7.1). */
class RuntimeHooksTest {
  @Test
  fun motionEffectsAreReportedAfterEachReductionWithTheNewStateAndConfig() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val seen = CopyOnWriteArrayList<List<MotionEffect>>()
      val states = CopyOnWriteArrayList<MotionState>()
      runtime.onMotionEffects = { effects, state, _ ->
        seen.add(effects)
        states.add(state)
      }
      runtime.start().get(2, TimeUnit.SECONDS)
      runtime.changePace(true).get(2, TimeUnit.SECONDS)

      val requests = seen.flatten().filterIsInstance<MotionEffect.RequestForegroundService>()
      assertEquals(1, requests.size, "effects seen: $seen")
      assertEquals(MotionPhase.STARTING, states.last().phase)
      assertEquals(states.last().transitionId, requests.single().transitionId)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun motionEffectsAreNeverReportedAsAnEmptyList() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      val seen = CopyOnWriteArrayList<List<MotionEffect>>()
      runtime.onMotionEffects = { effects, _, _ -> seen.add(effects) }
      runtime.changePace(false).get(2, TimeUnit.SECONDS)
      runtime.start().get(2, TimeUnit.SECONDS)
      runtime.changePace(true).get(2, TimeUnit.SECONDS)
      runtime.changePace(true).get(2, TimeUnit.SECONDS)
      assertTrue(seen.isNotEmpty())
      assertTrue(seen.none { it.isEmpty() }, "seen: $seen")
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aSuccessfulConfigCommitClearsTheUnreadableFlagSoTheNextRestoreDoesNotReload() {
    val store = HooksConfigStore()
    store.forcedLoadResult = ConfigLoadResult.Unreadable("keystore unavailable before first unlock")
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = store)
    try {
      runtime.restore(EntryReason.APP_LAUNCH).get(2, TimeUnit.SECONDS)
      assertTrue(runtime.lastConfigLoadUnreadable)

      runtime.attachBridge("bridge") { }
      runtime.ready("bridge", emptyMap()).get(2, TimeUnit.SECONDS)
      assertFalse(runtime.lastConfigLoadUnreadable)

      val loadsBefore = store.loadConfigCalls
      store.forcedLoadResult = null
      runtime.restore(EntryReason.SERVICE_RESTART).get(2, TimeUnit.SECONDS)
      assertEquals(loadsBefore, store.loadConfigCalls)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun anUnreadableConfigIsFlaggedUntilTheStoreCanBeRead() {
    val store = HooksConfigStore()
    store.forcedLoadResult = ConfigLoadResult.Unreadable("keystore unavailable before first unlock")
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = store)
    try {
      runtime.restore(EntryReason.APP_LAUNCH).get(2, TimeUnit.SECONDS)
      assertTrue(runtime.lastConfigLoadUnreadable)
      assertEquals(ConfigNormalizer.defaults(ConfigPlatform.ANDROID), runtime.currentConfig)

      store.forcedLoadResult = null
      runtime.restore(EntryReason.SERVICE_RESTART).get(2, TimeUnit.SECONDS)
      assertFalse(runtime.lastConfigLoadUnreadable)
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aSecondRestoreAfterASuccessfulOneKeepsTheLiveMotionState() {
    val store = HooksConfigStore()
    store.savedConfig = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = store)
    try {
      runtime.restore(EntryReason.APP_LAUNCH).get(2, TimeUnit.SECONDS)
      runtime.start().get(2, TimeUnit.SECONDS)
      runtime.changePace(true).get(2, TimeUnit.SECONDS)
      assertEquals(MotionPhase.STARTING, runtime.currentMotionState.phase)
      // The flags saved on disk still say "stopped"; a reload would wrongly reset the live phase.
      store.savedFlags = RuntimeFlags(enabled = false, isMoving = false, trackingMode = "location")

      val again = runtime.restore(EntryReason.SERVICE_RESTART).get(2, TimeUnit.SECONDS)

      assertTrue(again.enabled)
      assertTrue(again.isMoving)
      assertEquals(MotionPhase.STARTING, runtime.currentMotionState.phase)
      assertEquals(1, store.loadConfigCalls)
    } finally {
      runtime.close()
    }
  }
}

private class HooksConfigStore : ConfigStorePort {
  var savedConfig: NormalizedConfig? = null
  var savedFlags: RuntimeFlags? = null
  var forcedLoadResult: ConfigLoadResult? = null
  var loadConfigCalls = 0

  override fun loadConfig(): ConfigLoadResult {
    loadConfigCalls += 1
    return forcedLoadResult ?: savedConfig?.let { ConfigLoadResult.Loaded(it) } ?: ConfigLoadResult.NotFound
  }

  override fun saveConfig(config: NormalizedConfig) {
    savedConfig = config
  }

  override fun loadRuntimeFlags(): RuntimeFlags? = savedFlags

  override fun saveRuntimeFlags(flags: RuntimeFlags) {
    savedFlags = flags
  }
}
