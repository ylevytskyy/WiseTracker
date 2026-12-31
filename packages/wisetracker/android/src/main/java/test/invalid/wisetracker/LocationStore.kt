package test.invalid.wisetracker

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The location details that are encrypted. Times are milliseconds. */
data class LocationDetails(
  val latitude: Double,
  val longitude: Double,
  val accuracyM: Double,
  /** Recorded time on the protected clock. */
  val recordedAtMs: Long,
  /** Recorded time on the phone's wall clock. */
  val wallTimeMs: Long,
)

data class StoredLocation(
  val id: String,
  val owner: String,
  val journeyId: String,
  val savedAtMs: Long,
  val uploadStatus: String,
  val details: LocationDetails,
)

class LocationStoreException(val kind: Kind) : Exception(kind.name) {
  enum class Kind {
    /** The journey's key is missing or unreadable. Nothing was saved. The core turns this into a gap. */
    KEY_TEMPORARILY_UNAVAILABLE,
    KEY_LOST,
    STORAGE,
    /** A saved row failed authentication or decoding. */
    UNREADABLE,
  }
}

/**
 * Encrypted location store: SQLite (WAL, synchronous FULL) in a folder the app keeps out of backups
 * (noBackupFilesDir). Only the location details are encrypted (AES-GCM, per-journey key, bound to
 * the row's ids).
 */
class LocationStore(val directory: File, private val keyFor: (String) -> SecretKey) {
  constructor(directory: File, keys: JourneyKeys) : this(directory, { keys.key(it) })

  private val db: SQLiteDatabase
  private val dbFile: File

  init {
    if (!directory.isDirectory && !directory.mkdirs()) throw LocationStoreException(LocationStoreException.Kind.STORAGE)
    dbFile = File(directory, "locations.sqlite")
    db =
      try {
        val params =
          SQLiteDatabase.OpenParams.Builder()
            .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
            .setSynchronousMode("FULL")
            .build()
        SQLiteDatabase.openDatabase(dbFile, params)
      } catch (e: Exception) {
        throw LocationStoreException(LocationStoreException.Kind.STORAGE)
      }
    try {
      db.execSQL(
        "CREATE TABLE IF NOT EXISTS locations(" +
          "seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT NOT NULL UNIQUE, owner TEXT NOT NULL, journey_id TEXT NOT NULL, " +
          "saved_at_ms INTEGER NOT NULL, upload_status TEXT NOT NULL DEFAULT 'pending', details BLOB NOT NULL)"
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS locations_owner_journey ON locations(owner, journey_id, seq)")
    } catch (e: Exception) {
      db.close()
      throw LocationStoreException(LocationStoreException.Kind.STORAGE)
    }
  }

  /** The database file and SQLite's extra files that exist now. */
  val databaseFiles: List<File>
    get() = listOf("", "-wal", "-shm").map { File(dbFile.path + it) }.filter { it.exists() }

  /** Encrypts and saves one location. It is durable (committed, synced) when this returns. */
  fun save(owner: String, journeyId: String, details: LocationDetails, savedAtMs: Long): String {
    val key = keyFor(journeyId)
    val id = UUID.randomUUID().toString()
    val sealed =
      try {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)
        c.updateAAD(aad(id, owner, journeyId))
        c.iv + c.doFinal(encode(details))
      } catch (e: Exception) {
        throw LocationStoreException(classify(e))
      }
    try {
      db.execSQL(
        "INSERT INTO locations(id, owner, journey_id, saved_at_ms, details) VALUES(?,?,?,?,?)",
        arrayOf<Any>(id, owner, journeyId, savedAtMs, sealed),
      )
    } catch (e: Exception) {
      throw LocationStoreException(LocationStoreException.Kind.STORAGE)
    }
    return id
  }

  /** The journey's locations in the order saved. Fails as a whole if the key is gone. */
  fun read(owner: String, journeyId: String): List<StoredLocation> {
    val key = keyFor(journeyId)
    val out = mutableListOf<StoredLocation>()
    try {
      db.rawQuery(
        "SELECT id, saved_at_ms, upload_status, details FROM locations WHERE owner=? AND journey_id=? ORDER BY seq",
        arrayOf(owner, journeyId),
      ).use { c ->
        while (c.moveToNext()) {
          val id = c.getString(0)
          val blob = c.getBlob(3)
          val plain =
            try {
              if (blob.size < 12 + 16) throw IllegalStateException()
              val cipher = Cipher.getInstance("AES/GCM/NoPadding")
              cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12))
              cipher.updateAAD(aad(id, owner, journeyId))
              cipher.doFinal(blob, 12, blob.size - 12)
            } catch (e: Exception) {
              throw LocationStoreException(LocationStoreException.Kind.UNREADABLE)
            }
          out.add(StoredLocation(id, owner, journeyId, c.getLong(1), c.getString(2), decode(plain)))
        }
      }
    } catch (e: LocationStoreException) {
      throw e
    } catch (e: Exception) {
      throw LocationStoreException(LocationStoreException.Kind.STORAGE)
    }
    return out
  }

  /** How many locations this journey has saved (0 if it can't be told). */
  fun count(owner: String, journeyId: String): Int =
    try {
      db.rawQuery("SELECT COUNT(*) FROM locations WHERE owner=? AND journey_id=?", arrayOf(owner, journeyId)).use {
        if (it.moveToFirst()) it.getInt(0) else 0
      }
    } catch (e: Exception) {
      0
    }

  internal fun pragmaLong(name: String): Long =
    db.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getLong(0) else -1 }

  internal fun pragmaString(name: String): String =
    db.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getString(0) else "" }

  fun close() {
    if (db.isOpen) db.close()
  }

  /** Binds each encrypted row to its owner, journey and ID, so a moved or relabelled row fails authentication. */
  private fun aad(id: String, owner: String, journeyId: String) = "$owner|$journeyId|$id".toByteArray()

  /** 40 bytes: latitude, longitude, accuracy (IEEE bits), recorded and wall times, big endian. */
  private fun encode(d: LocationDetails): ByteArray =
    ByteBuffer.allocate(40)
      .putLong(d.latitude.toRawBits())
      .putLong(d.longitude.toRawBits())
      .putLong(d.accuracyM.toRawBits())
      .putLong(d.recordedAtMs)
      .putLong(d.wallTimeMs)
      .array()

  private fun decode(b: ByteArray): LocationDetails {
    if (b.size != 40) throw LocationStoreException(LocationStoreException.Kind.UNREADABLE)
    val buf = ByteBuffer.wrap(b)
    return LocationDetails(
      Double.fromBits(buf.long), Double.fromBits(buf.long), Double.fromBits(buf.long), buf.long, buf.long,
    )
  }

  companion object {
    /** noBackupFilesDir/wisetracker: Android never backs up or transfers this folder. */
    /** Maps a Keystore failure to a store error kind. */
    internal fun classify(e: Throwable): LocationStoreException.Kind {
      var t: Throwable? = e
      while (t != null) {
        // A key invalidated or that cannot be recovered will never work again.
        if (t is android.security.keystore.KeyPermanentlyInvalidatedException || t is java.security.UnrecoverableKeyException) {
          return LocationStoreException.Kind.KEY_LOST
        }
        t = t.cause
      }
      // Any other Keystore trouble (service busy or restarting, auth state) may pass: retry later.
      return LocationStoreException.Kind.KEY_TEMPORARILY_UNAVAILABLE
    }

    fun defaultDirectory(context: Context): File = File(context.noBackupFilesDir, "wisetracker")
  }
}
