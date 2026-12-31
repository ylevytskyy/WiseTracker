package test.invalid.wisetracker

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import wisetracker.core.ConfigLoadResult
import wisetracker.core.ConfigNormalizer
import wisetracker.core.ConfigPlatform
import wisetracker.core.ConfigStorePort
import wisetracker.core.EntryReason
import wisetracker.core.NormalizedConfig
import wisetracker.core.RuntimeFlags
import wisetracker.core.TrackingRuntimeCore

@RunWith(AndroidJUnit4::class)
class EncryptedConfigStoreTest {
  private lateinit var dir: File
  private lateinit var alias: String

  @Before
  fun setUp() {
    val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    dir = File(ctx.noBackupFilesDir, "wt-cfg-test-${UUID.randomUUID()}")
    alias = "wisetracker.config.test.${UUID.randomUUID()}"
  }

  @After
  fun tearDown() {
    EncryptedConfigStore(dir, keyAlias = alias).destroyKey()
    dir.deleteRecursively()
  }

  @Test
  fun encryptedConfigRoundTripHidesPlaintextAndPreservesSeparateRuntimeFlags() {
    val store = EncryptedConfigStore(dir, keyAlias = alias)
    val config =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming =
          mapOf(
            "http" to mapOf("url" to "https://secret-endpoint.invalid/upload"),
            "authorization" to mapOf("accessToken" to "tok-super-secret-value"),
            "persistence" to mapOf("maxRecordsToPersist" to 123),
          ),
        reset = true,
        platform = ConfigPlatform.ANDROID,
      ).current

    store.saveConfig(config)
    store.saveRuntimeFlags(RuntimeFlags(enabled = true, isMoving = true, trackingMode = "location"))

    val rawText = store.configFile.readBytes().toString(Charsets.ISO_8859_1)
    assertFalse(rawText.contains("secret-endpoint.invalid"))
    assertFalse(rawText.contains("tok-super-secret-value"))

    val loaded = store.loadConfig()
    assertTrue(loaded is ConfigLoadResult.Loaded)
    assertEquals(config, (loaded as ConfigLoadResult.Loaded).config)
    assertEquals(RuntimeFlags(enabled = true, isMoving = true, trackingMode = "location"), store.loadRuntimeFlags())
  }

  @Test
  fun unreadableConfigFallsBackSafelyAndLoadsOffMainThread() {
    val store = EncryptedConfigStore(dir, keyAlias = alias)
    val config =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming = mapOf("geolocation" to mapOf("distanceFilter" to 77)),
        reset = true,
        platform = ConfigPlatform.ANDROID,
      ).current
    store.saveConfig(config)
    store.saveRuntimeFlags(RuntimeFlags(enabled = true, isMoving = true, trackingMode = "location"))

    val tampered = store.configFile.readBytes()
    tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0xFF).toByte()
    store.configFile.writeBytes(tampered)

    val loadedOffMain = AtomicBoolean(false)
    val wrappedStore =
      object : ConfigStorePort by store {
        override fun loadConfig(): ConfigLoadResult {
          loadedOffMain.set(Thread.currentThread() != Looper.getMainLooper().thread)
          return store.loadConfig()
        }
      }

    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = wrappedStore)
    try {
      val restored = runtime.restore(EntryReason.APP_LAUNCH).get(5, TimeUnit.SECONDS)
      assertTrue("config must load off the Android main thread", loadedOffMain.get())
      assertFalse(restored.enabled)
      assertFalse(restored.isMoving)
      assertTrue(restored.isFirstBoot)
      assertArrayEquals(tampered, store.configFile.readBytes())
      assertEquals(true, store.loadRuntimeFlags()?.enabled)

      runtime.attachBridge("b1") {}
      val recovered =
        runtime.ready("b1", mapOf("geolocation" to mapOf("distanceFilter" to 42))).get(5, TimeUnit.SECONDS)
      assertFalse(recovered.isFirstBoot)
      assertEquals(42, recovered.normalizedConfig.valueAt("geolocation.distanceFilter"))
    } finally {
      runtime.close()
    }
  }

  @Test
  fun missingKeystoreKeyWhileConfigFileExistsReturnsUnreadableWithoutTouchingFile() {
    val store = EncryptedConfigStore(dir, keyAlias = alias)
    store.saveConfig(ConfigNormalizer.defaults(ConfigPlatform.ANDROID))
    val originalBytes = store.configFile.readBytes()

    store.destroyKey()
    assertTrue(store.loadConfig() is ConfigLoadResult.Unreadable)
    assertArrayEquals(originalBytes, store.configFile.readBytes())
  }
}
