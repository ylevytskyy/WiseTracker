package test.invalid.wisetracker

import android.database.sqlite.SQLiteDatabase
import java.io.File
import wisetracker.core.LogStore
import wisetracker.core.StoredLogEntry

/**
 * Separate SQLite database (`logs.db`) for diagnostic logging so heavy logging never blocks
 * `tracking.db` location writes. WAL mode, 5 s busy timeout, inside `noBackupFilesDir`.
 */
class LogsDatabase(val directory: File) : AutoCloseable, LogStore {
  val dbFile: File
  private val db: SQLiteDatabase
  private val lock = Any()

  init {
    if (!directory.isDirectory && !directory.mkdirs()) {
      throw TrackingDatabaseException("could not create logs db directory")
    }
    dbFile = File(directory, "logs.db")
    db =
      try {
        val params =
          SQLiteDatabase.OpenParams.Builder()
            .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
            .setSynchronousMode("NORMAL")
            .build()
        SQLiteDatabase.openDatabase(dbFile, params)
      } catch (e: Exception) {
        throw TrackingDatabaseException("open logs.db failed", e)
      }

    try {
      db.beginTransactionNonExclusive()
      try {
        db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
        db.setTransactionSuccessful()
      } finally {
        db.endTransaction()
      }
      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS log (
          id          INTEGER PRIMARY KEY AUTOINCREMENT,
          created_at  INTEGER NOT NULL,
          level       INTEGER NOT NULL,
          tag         TEXT,
          message     TEXT NOT NULL
        )
        """.trimIndent()
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS log_time ON log (created_at, id)")
      db.execSQL("CREATE INDEX IF NOT EXISTS log_level ON log (level, created_at)")
    } catch (e: Exception) {
      db.close()
      throw TrackingDatabaseException("logs.db schema init failed", e)
    }
  }

  override fun append(createdAtMs: Long, level: Int, tag: String?, message: String): Long =
    synchronized(lock) {
      val stmt = db.compileStatement("INSERT INTO log(created_at, level, tag, message) VALUES(?,?,?,?)")
      stmt.use {
        it.bindLong(1, createdAtMs)
        it.bindLong(2, level.toLong())
        if (tag != null) it.bindString(3, tag) else it.bindNull(3)
        it.bindString(4, message)
        it.executeInsert()
      }
    }

  fun query(limit: Int = 500): List<StoredLogEntry> =
    synchronized(lock) {
      val out = mutableListOf<StoredLogEntry>()
      db.rawQuery(
        "SELECT id, created_at, level, tag, message FROM log ORDER BY created_at ASC, id ASC LIMIT ?",
        arrayOf(limit.toString()),
      ).use { c ->
        while (c.moveToNext()) {
          out.add(
            StoredLogEntry(
              id = c.getLong(0),
              createdAtMs = c.getLong(1),
              level = c.getInt(2),
              tag = if (c.isNull(3)) null else c.getString(3),
              message = c.getString(4),
            )
          )
        }
      }
      out
    }

  override fun prune(nowMs: Long, maxDays: Int) {
    if (maxDays < 0) return
    synchronized(lock) {
      val cutoff = TrackingDatabase.cutoffMs(nowMs, maxDays)
      db.execSQL("DELETE FROM log WHERE created_at <= ?", arrayOf<Any>(cutoff))
    }
  }

  fun destroyAll() {
    synchronized(lock) { db.execSQL("DELETE FROM log") }
  }

  internal fun pragmaString(name: String): String =
    synchronized(lock) {
      db.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getString(0) else "" }
    }

  internal fun pragmaLong(name: String): Long =
    synchronized(lock) {
      db.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getLong(0) else -1L }
    }

  override fun close() {
    synchronized(lock) {
      if (db.isOpen) db.close()
    }
  }
}
