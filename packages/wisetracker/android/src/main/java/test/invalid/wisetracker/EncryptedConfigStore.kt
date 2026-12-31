package test.invalid.wisetracker

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject
import wisetracker.core.ConfigLoadResult
import wisetracker.core.ConfigStorePort
import wisetracker.core.NormalizedConfig
import wisetracker.core.RuntimeFlags

/**
 * AES-256-GCM encrypted configuration store on Android using AndroidKeyStore (no user-auth lock
 * so locked-device background work after first unlock succeeds), plus a separate plaintext
 * `runtime-flags.json` file. All calls are designed to run off the main thread via CommandQueue.
 */
class EncryptedConfigStore(
  val directory: File,
  private val keyAlias: String = "wisetracker.config.v1",
  private val keyProvider: ((Boolean) -> SecretKey)? = null,
) : ConfigStorePort {
  private val lock = Any()

  val configFile: File
    get() = File(directory, "config.enc")

  val runtimeFlagsFile: File
    get() = File(directory, "runtime-flags.json")

  override fun loadConfig(): ConfigLoadResult =
    synchronized(lock) {
      if (!configFile.exists()) return ConfigLoadResult.NotFound
      val blob =
        try {
          configFile.readBytes()
        } catch (e: Exception) {
          return ConfigLoadResult.Unreadable("failed to read config file: ${e.message}")
        }
      if (blob.size < 12 + 16) {
        return ConfigLoadResult.Unreadable("config blob truncated")
      }
      val key =
        try {
          loadOrCreateKey(createIfMissing = false)
        } catch (e: Exception) {
          return ConfigLoadResult.Unreadable("config key unavailable: ${e.message}")
        }
      val plain =
        try {
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12))
          cipher.updateAAD(AAD)
          cipher.doFinal(blob, 12, blob.size - 12)
        } catch (e: Exception) {
          return ConfigLoadResult.Unreadable("config decryption failed")
        }
      return try {
        val obj = JSONObject(String(plain, Charsets.UTF_8))
        val parsed = jsonObjectToMap(obj)
        val config = NormalizedConfig.fromPersistenceMap(parsed)
        if (config != null) ConfigLoadResult.Loaded(config)
        else ConfigLoadResult.Unreadable("invalid config payload")
      } catch (e: Exception) {
        ConfigLoadResult.Unreadable("invalid config json")
      }
    }

  override fun saveConfig(config: NormalizedConfig) {
    synchronized(lock) {
      ensureDirectory()
      val key = loadOrCreateKey(createIfMissing = true)
      val plain = mapToJsonObject(config.toPersistenceMap()).toString().toByteArray(Charsets.UTF_8)
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.ENCRYPT_MODE, key)
      cipher.updateAAD(AAD)
      val sealed = cipher.iv + cipher.doFinal(plain)
      writeAtomic(configFile, sealed)
    }
  }

  override fun loadRuntimeFlags(): RuntimeFlags? =
    synchronized(lock) {
      if (!runtimeFlagsFile.exists()) return null
      return try {
        val obj = JSONObject(runtimeFlagsFile.readText(Charsets.UTF_8))
        RuntimeFlags.fromMap(jsonObjectToMap(obj))
      } catch (_: Exception) {
        null
      }
    }

  override fun saveRuntimeFlags(flags: RuntimeFlags) {
    synchronized(lock) {
      ensureDirectory()
      val bytes = mapToJsonObject(flags.toMap()).toString().toByteArray(Charsets.UTF_8)
      writeAtomic(runtimeFlagsFile, bytes)
    }
  }

  /** For tests: removes the Keystore entry. */
  fun destroyKey() {
    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (ks.containsAlias(keyAlias)) {
      ks.deleteEntry(keyAlias)
    }
  }

  private fun ensureDirectory() {
    if (!directory.isDirectory && !directory.mkdirs()) {
      throw IllegalStateException("could not create config directory")
    }
  }

  private fun loadOrCreateKey(createIfMissing: Boolean): SecretKey {
    if (keyProvider != null) {
      return keyProvider.invoke(createIfMissing)
    }
    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val existing = ks.getKey(keyAlias, null) as? SecretKey
    if (existing != null) return existing
    if (!createIfMissing) throw IllegalStateException("config key missing")
    val spec =
      KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .setRandomizedEncryptionRequired(true)
        .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
      init(spec)
      generateKey()
    }
  }

  private fun writeAtomic(target: File, bytes: ByteArray) {
    val tmp = File(target.parentFile, "${target.name}.tmp")
    FileOutputStream(tmp).use { out ->
      out.write(bytes)
      out.fd.sync()
    }
    if (!tmp.renameTo(target)) {
      if (target.exists()) target.delete()
      if (!tmp.renameTo(target)) {
        tmp.delete()
        throw IllegalStateException("atomic rename failed for ${target.name}")
      }
    }
  }

  companion object {
    private val AAD = "wisetracker.config.v1".toByteArray(Charsets.UTF_8)

    internal fun mapToJsonObject(map: Map<String, Any?>): JSONObject {
      val obj = JSONObject()
      for ((k, v) in map) {
        obj.put(k, toJsonValue(v))
      }
      return obj
    }

    @Suppress("UNCHECKED_CAST")
    private fun toJsonValue(value: Any?): Any =
      when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> mapToJsonObject(value as Map<String, Any?>)
        is List<*> -> JSONArray().apply { value.forEach { put(toJsonValue(it)) } }
        else -> value
      }

    internal fun jsonObjectToMap(obj: JSONObject): Map<String, Any?> {
      val out = LinkedHashMap<String, Any?>()
      val keys = obj.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        out[k] = fromJsonValue(obj.get(k))
      }
      return out
    }

    private fun fromJsonValue(value: Any?): Any? =
      when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> jsonObjectToMap(value)
        is JSONArray -> List(value.length()) { i -> fromJsonValue(value.get(i)) }
        else -> value
      }
  }
}
