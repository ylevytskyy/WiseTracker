package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RuntimeAuthorizationTest {
  private class Store : ConfigStorePort {
    @Volatile var saved: NormalizedConfig? = null

    override fun loadConfig(): ConfigLoadResult = saved?.let { ConfigLoadResult.Loaded(it) } ?: ConfigLoadResult.NotFound

    override fun saveConfig(config: NormalizedConfig) {
      saved = config
    }

    override fun loadRuntimeFlags(): RuntimeFlags? = null

    override fun saveRuntimeFlags(flags: RuntimeFlags) = Unit
  }

  private fun runtimeWith(store: Store, tokens: Map<String, Any?>, changes: MutableList<Set<String>> = CopyOnWriteArrayList()): TrackingRuntimeCore {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = store, onConfigChanged = { changes.add(it.changedKeys) })
    runtime.setConfig(mapOf("authorization" to tokens)).get(2, TimeUnit.SECONDS)
    return runtime
  }

  private val start = mapOf("accessToken" to "AT-1", "refreshToken" to "RT-1", "expires" to 100)

  @Test
  fun aMatchingSwapWritesTheNewTokensAndSavesThemToTheStore() {
    val store = Store()
    val runtime = runtimeWith(store, start)
    try {
      val wrote = runtime.compareAndSwapAuthorization("AT-1", "RT-1", "AT-2", "RT-2", 5000).get(2, TimeUnit.SECONDS)
      isTrue("swap wrote", wrote)
      for (cfg in listOf(runtime.currentConfig, store.saved!!)) {
        same("access", "AT-2", cfg.valueAt("authorization.accessToken"))
        same("refresh", "RT-2", cfg.valueAt("authorization.refreshToken"))
        assertEquals(5000L, (cfg.valueAt("authorization.expires") as Number).toLong())
      }
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aSwapAfterTheAppChangedTheAccessTokenKeepsTheAppsValues() {
    val store = Store()
    val runtime = runtimeWith(store, start)
    try {
      runtime.setConfig(mapOf("authorization" to mapOf("accessToken" to "AT-app"))).get(2, TimeUnit.SECONDS)
      val wrote = runtime.compareAndSwapAuthorization("AT-1", "RT-1", "AT-2", "RT-2", 5000).get(2, TimeUnit.SECONDS)
      assertFalse(wrote)
      same("access", "AT-app", runtime.currentConfig.valueAt("authorization.accessToken"))
      same("refresh", "RT-1", runtime.currentConfig.valueAt("authorization.refreshToken"))
      same("saved access", "AT-app", store.saved!!.valueAt("authorization.accessToken"))
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aSwapAfterTheAppChangedOnlyTheRefreshTokenIsRefused() {
    val runtime = runtimeWith(Store(), start)
    try {
      runtime.setConfig(mapOf("authorization" to mapOf("refreshToken" to "RT-app"))).get(2, TimeUnit.SECONDS)
      assertFalse(runtime.compareAndSwapAuthorization("AT-1", "RT-1", "AT-2", "RT-2", 5000).get(2, TimeUnit.SECONDS))
      same("refresh", "RT-app", runtime.currentConfig.valueAt("authorization.refreshToken"))
    } finally {
      runtime.close()
    }
  }

  @Test
  fun aSwapOnlyChangesAuthorizationKeysAndLeavesOtherConfigAlone() {
    val changes = CopyOnWriteArrayList<Set<String>>()
    val runtime = runtimeWith(Store(), start, changes)
    try {
      runtime.setConfig(mapOf("geolocation" to mapOf("distanceFilter" to 42))).get(2, TimeUnit.SECONDS)
      changes.clear()
      runtime.compareAndSwapAuthorization("AT-1", "RT-1", "AT-2", "RT-2", 5000).get(2, TimeUnit.SECONDS)
      assertEquals(42, runtime.currentConfig.valueAt("geolocation.distanceFilter"))
      assertEquals(1, changes.size)
      assertTrue(changes[0].all { it.startsWith("authorization.") }, "changed keys: ${changes[0]}")
    } finally {
      runtime.close()
    }
  }

  @Test
  fun theAdapterReadsTheCommittedGroupAndSwapsFromTheSyncThread() {
    val store = Store()
    val runtime = runtimeWith(store, start + mapOf("refreshUrl" to "https://a.example/r", "refreshPayload" to mapOf("t" to "{refreshToken}")))
    try {
      val port = RuntimeAuthConfigPort(runtime)
      same("read", AuthState.from(runtime.currentConfig), port.read())
      assertEquals("https://a.example/r", port.read().refreshUrl)
      var result: Boolean? = null
      // A plain thread blocks on the runtime queue the way the sync worker does; the queue never waits on it.
      val t = Thread { result = port.compareAndSwap("AT-1", "RT-1", "AT-2", "RT-2", 7) }
      t.start()
      t.join(3000)
      assertFalse(t.isAlive, "adapter blocked")
      assertEquals(true, result)
      same("read after", "AT-2", port.read().accessToken)
      assertEquals(false, port.compareAndSwap("AT-1", "RT-1", "AT-3", "RT-3", 7))
    } finally {
      runtime.close()
    }
  }

  @Test
  fun theAdapterFailsInsteadOfWaitingForeverWhenTheQueueIsStuck() {
    val runtime = TrackingRuntimeCore()
    val gate = java.util.concurrent.CountDownLatch(1)
    try {
      runtime.queue.submit { gate.await(10, TimeUnit.SECONDS) }
      val port = RuntimeAuthConfigPort(runtime, timeoutMs = 100)
      val began = System.nanoTime()
      val failed = runCatching { port.compareAndSwap("a", "b", "c", "d", 1) }.isFailure
      assertTrue(failed)
      assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(3))
    } finally {
      gate.countDown()
      runtime.close()
    }
  }

  @Test
  fun aSwapThatTimedOutStillLandsWhenTheQueueFreesUp() {
    val store = Store()
    val runtime = runtimeWith(store, start)
    val gate = java.util.concurrent.CountDownLatch(1)
    try {
      runtime.queue.submit { gate.await(10, TimeUnit.SECONDS) }
      val port = RuntimeAuthConfigPort(runtime, timeoutMs = 100)
      assertTrue(runCatching { port.compareAndSwap("AT-1", "RT-1", "AT-2", "RT-2", 5000) }.isFailure)
      gate.countDown()
      runtime.setConfig(emptyMap()).get(2, TimeUnit.SECONDS) // queued behind the late write
      same("access", "AT-2", runtime.currentConfig.valueAt("authorization.accessToken"))
      same("refresh", "RT-2", runtime.currentConfig.valueAt("authorization.refreshToken"))
      same("saved access", "AT-2", store.saved!!.valueAt("authorization.accessToken"))
    } finally {
      gate.countDown()
      runtime.close()
    }
  }

  @Test
  fun theEventPayloadCarriesSuccessAndStatusAndOnlyTheNonNullResponseAndError() {
    assertEquals(
      mapOf<String, Any?>("success" to false, "status" to 401, "error" to "HTTP_401"),
      AuthorizationEvents.payload(AuthorizationEvent(false, 401, null, "HTTP_401")),
    )
    val response = mapOf("access_token" to "[REDACTED]", "n" to 1L, "list" to listOf("x", 2.5, true, null))
    assertEquals(
      mapOf<String, Any?>("success" to true, "status" to 200, "response" to response),
      AuthorizationEvents.payload(AuthorizationEvent(true, 200, response, null)),
    )
    assertEquals(
      mapOf<String, Any?>("success" to true, "status" to 200, "error" to "NO_TOKEN"),
      AuthorizationEvents.payload(AuthorizationEvent(true, 200, null, "NO_TOKEN")),
    )
  }

  @Test
  fun theEventPayloadHoldsOnlyBridgeSafeValues() {
    val parsed = StrictJson.parse("""{"a":{"b":[1,2.5,"s",true,null,{"c":"d"}]}}""")
    val payload = AuthorizationEvents.payload(AuthorizationEvent(true, 200, parsed, null))
    fun safe(v: Any?): Boolean =
      when (v) {
        null, is String, is Number, is Boolean -> true
        is Map<*, *> -> v.keys.all { it is String } && v.values.all(::safe)
        is List<*> -> v.all(::safe)
        else -> false
      }
    assertTrue(safe(payload))
  }
}
