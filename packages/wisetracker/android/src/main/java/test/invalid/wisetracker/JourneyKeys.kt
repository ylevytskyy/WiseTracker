package test.invalid.wisetracker

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import wisetracker.core.KeyPort
import wisetracker.core.PortFailure

/**
 * Per-journey AES-GCM 256 keys in the Android Keystore. No user authentication is required, so a
 * locked phone can still save. Key bytes never leave the Keystore. Keystore keys are deleted with
 * the app on uninstall (unlike iOS Keychain items, which may outlive a reinstall).
 */
class JourneyKeys(private val aliasPrefix: String = "wisetracker.journey.") : KeyPort {
  private fun store(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

  override fun createKey(journeyId: String) {
    try {
      val ks = store()
      val alias = aliasPrefix + journeyId
      // A duplicate fails: replacing a key would make that journey's saved rows unreadable.
      if (ks.containsAlias(alias)) throw PortFailure("key exists")
      val spec =
        KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
          .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
          .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
          .setKeySize(256)
          .setRandomizedEncryptionRequired(true)
          .build()
      KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
        init(spec)
        generateKey()
      }
    } catch (e: PortFailure) {
      throw e
    } catch (e: Exception) {
      throw PortFailure("key create failed")
    }
  }

  override fun destroyKey(journeyId: String) {
    try {
      val ks = store()
      val alias = aliasPrefix + journeyId
      if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    } catch (e: Exception) {
      throw PortFailure("key destroy failed")
    }
  }

  /**
   * The journey's key. Throws KEY_LOST when it is missing or can never work again, and
   * KEY_TEMPORARILY_UNAVAILABLE when the Keystore is failing for now.
   */
  internal fun key(journeyId: String): SecretKey {
    val key =
      try {
        store().getKey(aliasPrefix + journeyId, null)
      } catch (e: Exception) {
        throw LocationStoreException(LocationStore.classify(e))
      }
    return key as? SecretKey ?: throw LocationStoreException(LocationStoreException.Kind.KEY_LOST)
  }

  /** For tests and diagnostics: the key's Keystore parameters. */
  fun keyInfo(journeyId: String): KeyInfo {
    val k = key(journeyId)
    return SecretKeyFactory.getInstance(k.algorithm, "AndroidKeyStore").getKeySpec(k, KeyInfo::class.java) as KeyInfo
  }
}
