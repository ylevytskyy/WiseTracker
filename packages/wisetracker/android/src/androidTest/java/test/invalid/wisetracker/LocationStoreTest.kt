package test.invalid.wisetracker

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class LocationStoreTest {
  private lateinit var context: Context
  private lateinit var dir: File
  private lateinit var prefix: String
  private lateinit var keys: JourneyKeys
  private val opened = mutableListOf<LocationStore>()

  // Distinctive values so a byte search cannot match by accident.
  private val lat = 37.774929471
  private val lon = -122.419418256
  private val acc = 4.3125
  private val rec = 1_732_000_123_456L
  private val wall = 1_732_999_888_777L
  private val details = LocationDetails(lat, lon, acc, rec, wall)

  @Before
  fun setUp() {
    context = InstrumentationRegistry.getInstrumentation().targetContext
    prefix = "wisetracker.test." + UUID.randomUUID() + "."
    keys = JourneyKeys(prefix)
    dir = File(context.cacheDir, "store-" + UUID.randomUUID())
  }

  @After
  fun tearDown() {
    opened.forEach { it.close() }
    for (id in listOf("j1", "j2")) runCatching { keys.destroyKey(id) }
    dir.deleteRecursively()
  }

  private fun open(k: JourneyKeys = keys, d: File = dir) = LocationStore(d, k).also { opened.add(it) }

  private fun allBytes(store: LocationStore): ByteArray =
    store.databaseFiles.fold(ByteArray(0)) { acc, f -> acc + f.readBytes() }

  private fun contains(hay: ByteArray, needle: ByteArray): Boolean {
    outer@ for (i in 0..hay.size - needle.size) {
      for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
      return true
    }
    return false
  }

  private fun bytes(v: Long, order: ByteOrder) =
    ByteBuffer.allocate(8).order(order).putLong(v).array()

  @Test
  fun savedLocationReadsBackWithTheSameValues() {
    keys.createKey("j1")
    val store = open()
    val id = store.save("u1", "j1", details, 55)
    val got = store.read("u1", "j1")
    assertEquals(1, got.size)
    assertEquals(StoredLocation(id, "u1", "j1", 55, "pending", details), got[0])
  }

  @Test
  fun eachSaveReturnsADifferentId() {
    keys.createKey("j1")
    val store = open()
    val a = store.save("u1", "j1", details, 1)
    val b = store.save("u1", "j1", details, 2)
    assertNotEquals(a, b)
    assertEquals(listOf(a, b), store.read("u1", "j1").map { it.id })
  }

  @Test
  fun databaseFilesDoNotContainTheLocationInReadableForm() {
    keys.createKey("j1")
    val store = open()
    store.save("u1", "j1", details, 55)
    val raw = allBytes(store)
    assertTrue("files must exist and hold the row", raw.size > 4096)
    assertTrue("unencrypted journey id is expected", contains(raw, "j1".toByteArray()))
    for (t in listOf("37.774929", "122.419418", "4.3125", "1732000123456", "1732999888777")) {
      assertFalse(t, contains(raw, t.toByteArray()))
    }
    for (d in listOf(lat, lon, acc)) {
      for (o in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
        assertFalse(contains(raw, bytes(d.toRawBits(), o)))
      }
    }
    for (n in listOf(rec, wall)) {
      for (o in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) assertFalse(contains(raw, bytes(n, o)))
    }
  }

  @Test
  fun byteSearchFindsPlaintextThatIsThere() {
    val hay = "xx37.774929471yy".toByteArray() + bytes(lat.toRawBits(), ByteOrder.BIG_ENDIAN) +
      bytes(rec, ByteOrder.LITTLE_ENDIAN)
    assertTrue(contains(hay, "37.774929".toByteArray()))
    assertTrue(contains(hay, bytes(lat.toRawBits(), ByteOrder.BIG_ENDIAN)))
    assertTrue(contains(hay, bytes(rec, ByteOrder.LITTLE_ENDIAN)))
  }

  @Test
  fun saveWithoutAKeyFailsAndStoresNothing() {
    val store = open()
    try {
      store.save("u1", "j1", details, 1)
      fail("expected an error")
    } catch (e: LocationStoreException) {
      assertEquals(LocationStoreException.Kind.KEY_LOST, e.kind)
    }
    keys.createKey("j1")
    assertEquals(0, store.read("u1", "j1").size)
    assertFalse(contains(allBytes(store), bytes(lat.toRawBits(), ByteOrder.BIG_ENDIAN)))
  }

  @Test
  fun readAfterTheKeyIsDestroyedFails() {
    keys.createKey("j1")
    val store = open()
    store.save("u1", "j1", details, 1)
    keys.destroyKey("j1")
    try {
      store.read("u1", "j1")
      fail("expected an error")
    } catch (e: LocationStoreException) {
      assertEquals(LocationStoreException.Kind.KEY_LOST, e.kind)
    }
  }

  @Test
  fun eachJourneyUsesItsOwnKey() {
    keys.createKey("j1")
    keys.createKey("j2")
    val store = open()
    store.save("u1", "j1", details, 1)
    store.save("u1", "j2", details, 2)
    keys.destroyKey("j1")
    assertEquals(1, store.read("u1", "j2").size)
  }

  @Test
  fun aNewInstanceOverTheSameFolderReturnsTheSameData() {
    keys.createKey("j1")
    val first = open()
    val id = first.save("u1", "j1", details, 9)
    // Saved before returning: a second connection sees it while the first is still open.
    val second = open(JourneyKeys(prefix))
    assertEquals(listOf(id), second.read("u1", "j1").map { it.id })
    first.close()
    val third = open(JourneyKeys(prefix))
    val got = third.read("u1", "j1")
    assertEquals(listOf(id), got.map { it.id })
    assertEquals(details, got[0].details)
  }

  @Test
  fun defaultFolderIsInsideTheAppsNoBackupFiles() {
    val d = LocationStore.defaultDirectory(context)
    assertTrue(d.path.startsWith(context.noBackupFilesDir.path))
  }

  @Test
  fun keyIsAnAes256GcmKeystoreKeyWithoutUserAuthentication() {
    keys.createKey("j1")
    val info = keys.keyInfo("j1")
    assertEquals(256, info.keySize)
    assertEquals(false, info.isUserAuthenticationRequired)
    assertEquals(listOf("GCM"), info.blockModes.toList())
    assertEquals(listOf("NoPadding"), info.encryptionPaddings.toList())
  }

  @Test
  fun destroyingAKeyTwiceIsFine() {
    keys.createKey("j1")
    keys.destroyKey("j1")
    keys.destroyKey("j1")
  }
  // Owner, binding, error classes, pragmas

  /** Changes a stored row directly in the database, as an attacker or a bug could. */
  private fun tamper(sql: String) {
    val db = android.database.sqlite.SQLiteDatabase.openDatabase(
      File(dir, "locations.sqlite").path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE)
    try { db.execSQL(sql) } finally { db.close() }
  }

  private fun assertUnreadable(store: LocationStore, owner: String, journey: String) {
    try {
      store.read(owner, journey)
      fail("expected UNREADABLE")
    } catch (e: LocationStoreException) {
      assertEquals(LocationStoreException.Kind.UNREADABLE, e.kind)
    }
  }

  private fun softKey() = javax.crypto.spec.SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

  @Test
  fun anotherOwnerReadsNothing() {
    keys.createKey("j1")
    val store = open()
    store.save("u1", "j1", details, 1)
    assertEquals(0, store.read("u2", "j1").size)
    assertEquals(1, store.read("u1", "j1").size)
  }

  @Test
  fun rowMovedToAnotherJourneyWithTheSameKeyIsUnreadable() {
    val k = softKey()
    val store = LocationStore(dir) { k }.also { opened.add(it) }
    store.save("u1", "j1", details, 1)
    tamper("UPDATE locations SET journey_id='j2'")
    assertUnreadable(store, "u1", "j2")
  }

  @Test
  fun rowMovedToAnotherJourneyIsUnreadableWithThatJourneysKey() {
    keys.createKey("j1")
    keys.createKey("j2")
    val store = open()
    store.save("u1", "j1", details, 1)
    tamper("UPDATE locations SET journey_id='j2'")
    assertUnreadable(store, "u1", "j2")
  }

  @Test
  fun rowWithASwappedIdIsUnreadable() {
    keys.createKey("j1")
    val store = open()
    store.save("u1", "j1", details, 1)
    tamper("UPDATE locations SET id='00000000-0000-0000-0000-000000000000'")
    assertUnreadable(store, "u1", "j1")
  }

  @Test
  fun rowWithASwappedOwnerIsUnreadable() {
    keys.createKey("j1")
    val store = open()
    store.save("u1", "j1", details, 1)
    tamper("UPDATE locations SET owner='u2'")
    assertUnreadable(store, "u2", "j1")
  }

  @Test
  fun corruptedCiphertextFailsTheTagAndIsUnreadable() {
    keys.createKey("j1")
    val store = open()
    store.save("u1", "j1", details, 1)
    tamper("UPDATE locations SET details = zeroblob(length(details))")
    assertUnreadable(store, "u1", "j1")
  }

  @Test
  fun keystoreFailuresAreClassified() {
    val k = LocationStoreException.Kind.KEY_LOST
    val t = LocationStoreException.Kind.KEY_TEMPORARILY_UNAVAILABLE
    assertEquals(k, LocationStore.classify(android.security.keystore.KeyPermanentlyInvalidatedException()))
    assertEquals(k, LocationStore.classify(java.security.UnrecoverableKeyException()))
    assertEquals(t, LocationStore.classify(java.security.KeyStoreException()))
    assertEquals(t, LocationStore.classify(java.security.ProviderException()))
    assertEquals(t, LocationStore.classify(android.security.keystore.UserNotAuthenticatedException()))
    assertEquals(t, LocationStore.classify(RuntimeException()))
  }

  @Test
  fun missingKeyIsLostNotTemporary() {
    val store = open()
    try {
      store.read("u1", "none")
      fail("expected an error")
    } catch (e: LocationStoreException) {
      assertEquals(LocationStoreException.Kind.KEY_LOST, e.kind)
    }
  }

  @Test
  fun databaseSyncsFullyToDisk() {
    val store = open()
    assertEquals(2L, store.pragmaLong("synchronous"))
    assertEquals("wal", store.pragmaString("journal_mode"))
  }
}
