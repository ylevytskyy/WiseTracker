package test.invalid.wisetracker

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import wisetracker.core.ClaimedLocation
import wisetracker.core.GeofenceCommitResult
import wisetracker.core.GeofenceDefinition
import wisetracker.core.GeofencePendingJson
import wisetracker.core.GeofenceRegistry
import wisetracker.core.GeofenceTransitionCommit
import wisetracker.core.GeofenceTransitionRow
import wisetracker.core.GeofenceTransitionStore
import wisetracker.core.GeofenceWriteStore
import wisetracker.core.InsertLocationResult
import wisetracker.core.LatLonRange
import wisetracker.core.LocationRecordInput
import wisetracker.core.MonitoredGeofence
import wisetracker.core.MonitoredState
import wisetracker.core.NormalizedConfig
import wisetracker.core.OdometerSnapshot
import wisetracker.core.PathEvidence
import wisetracker.core.PersistencePolicy
import wisetracker.core.SortOrder
import wisetracker.core.StoredGeofence
import wisetracker.core.StoredTrackingLocation
import wisetracker.core.TFix
import wisetracker.core.TrackingLocationStorePort
import wisetracker.core.UploadClaim

class TrackingDatabaseException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Crash-safe SQLite database (`tracking.db`) for Milestone 2:
 * - Tables: `location`, `geofence`, `monitored_geofence`, `odometer_state`
 * - WAL mode, 5 s busy timeout, synchronous FULL, inside `noBackupFilesDir`.
 * - Dual JSON storage (`record_json` + `payload_json` + `render_error`), `persistMode` /
 *   `maxDaysToPersist` / `maxRecordsToPersist` pruning, and `BEGIN IMMEDIATE` claim locking.
 */
class TrackingDatabase(val directory: File) : AutoCloseable, TrackingLocationStorePort, GeofenceWriteStore, GeofenceRegistry, GeofenceTransitionStore {
  val dbFile: File
  private val db: SQLiteDatabase
  private val lock = Any()

  init {
    if (!directory.isDirectory && !directory.mkdirs()) {
      throw TrackingDatabaseException("could not create tracking db directory")
    }
    dbFile = File(directory, "tracking.db")
    db =
      try {
        val params =
          SQLiteDatabase.OpenParams.Builder()
            .addOpenFlags(SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
            .setSynchronousMode("FULL")
            .build()
        SQLiteDatabase.openDatabase(dbFile, params)
      } catch (e: Exception) {
        throw TrackingDatabaseException("open tracking.db failed", e)
      }

    try {
      // Configure busy_timeout on the primary write connection (Android WAL pooled read
      // connections already default to 2500 ms in SQLiteConnection).
      immediateTransactionLocked {
        db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
      }
      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS location (
          id             INTEGER PRIMARY KEY AUTOINCREMENT,
          uuid           TEXT NOT NULL UNIQUE,
          bucket         TEXT NOT NULL CHECK (bucket IN ('location', 'geofence')),
          event          TEXT,
          occurred_at    INTEGER NOT NULL,
          inserted_at    INTEGER NOT NULL,
          record_json    TEXT NOT NULL,
          payload_json   TEXT,
          render_error   TEXT,
          claim_id       TEXT,
          claim_session  TEXT,
          claimed_at     INTEGER,
          CHECK ((claim_id IS NULL) = (claim_session IS NULL)),
          CHECK (payload_json IS NOT NULL OR render_error IS NOT NULL)
        )
        """.trimIndent()
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS location_queue ON location (claim_id, id)")
      db.execSQL("CREATE INDEX IF NOT EXISTS location_expiry ON location (inserted_at)")

      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS geofence (
          id                INTEGER PRIMARY KEY AUTOINCREMENT,
          identifier        TEXT NOT NULL UNIQUE,
          latitude          REAL NOT NULL CHECK (latitude BETWEEN -90 AND 90),
          longitude         REAL NOT NULL CHECK (longitude BETWEEN -180 AND 180),
          radius            REAL NOT NULL CHECK (radius > 0),
          notify_on_entry   INTEGER NOT NULL DEFAULT 0,
          notify_on_exit    INTEGER NOT NULL DEFAULT 0,
          notify_on_dwell   INTEGER NOT NULL DEFAULT 0,
          loitering_delay   INTEGER NOT NULL DEFAULT 0,
          extras_json       TEXT,
          vertices_json     TEXT,
          entry_state       INTEGER NOT NULL DEFAULT 0,
          hits              INTEGER NOT NULL DEFAULT 0,
          state_updated_at  INTEGER,
          pending_exit_at   INTEGER,
          pending_exit_json TEXT,
          dwell_due_at      INTEGER,
          initial_check_pending INTEGER NOT NULL DEFAULT 1
        )
        """.trimIndent()
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS geofence_position ON geofence (latitude, longitude)")
      // Dev installs made before slice 10.2b (the library is unreleased, so there is no schema version): add each missing column on its own.
      val geofenceColumns = columnNames("geofence")
      for ((column, type) in
        listOf(
          "pending_exit_at" to "INTEGER",
          "pending_exit_json" to "TEXT",
          "dwell_due_at" to "INTEGER",
          "initial_check_pending" to "INTEGER NOT NULL DEFAULT 1",
        )) {
        if (!geofenceColumns.contains(column)) db.execSQL("ALTER TABLE geofence ADD COLUMN $column $type")
      }
      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS geofence_path (
          id           INTEGER PRIMARY KEY AUTOINCREMENT,
          latitude     REAL NOT NULL,
          longitude    REAL NOT NULL,
          accuracy     REAL NOT NULL,
          recorded_at  INTEGER NOT NULL,
          monotonic_ms INTEGER NOT NULL
        )
        """.trimIndent()
      )
      db.execSQL("CREATE INDEX IF NOT EXISTS geofence_path_time ON geofence_path (recorded_at)")

      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS monitored_geofence (
          geofence_id  INTEGER PRIMARY KEY,
          request_id   TEXT NOT NULL UNIQUE,
          identifier   TEXT NOT NULL DEFAULT '',
          boot_id      TEXT NOT NULL,
          state        TEXT NOT NULL CHECK (state IN ('adding', 'active', 'removing')),
          updated_at   INTEGER NOT NULL
        )
        """.trimIndent()
      )

      // Dev installs made before `identifier` existed (the library is unreleased, so there is no schema version).
      if (!columnNames("monitored_geofence").contains("identifier")) {
        db.execSQL("ALTER TABLE monitored_geofence ADD COLUMN identifier TEXT NOT NULL DEFAULT ''")
      }

      db.execSQL(
        """
        CREATE TABLE IF NOT EXISTS odometer_state (
          singleton   INTEGER PRIMARY KEY CHECK (singleton = 1),
          state_json  TEXT NOT NULL,
          updated_at  INTEGER NOT NULL
        )
        """.trimIndent()
      )
    } catch (e: Exception) {
      db.close()
      throw TrackingDatabaseException("schema init failed", e)
    }
  }

  val databaseFiles: List<File>
    get() = listOf("", "-wal", "-shm").map { File(dbFile.path + it) }.filter { it.exists() }

  // --- Locations & Pruning (Slice 2.2) ---

  override fun insertLocation(
    input: LocationRecordInput,
    enabled: Boolean,
    config: NormalizedConfig,
    nowMs: Long,
  ): InsertLocationResult =
    insertLocationWithOdometerState(
      input = input,
      odometerStateJson = null,
      enabled = enabled,
      config = config,
      nowMs = nowMs,
    )

  override fun insertLocationWithOdometerState(
    input: LocationRecordInput,
    odometerStateJson: String?,
    enabled: Boolean,
    config: NormalizedConfig,
    nowMs: Long,
  ): InsertLocationResult {
    val shouldPersistLoc =
      PersistencePolicy.shouldPersist(
        source = input.source,
        sample = input.sample,
        requestedPersist = input.requestedPersist,
        enabled = enabled,
        config = config,
      )
    if (!shouldPersistLoc) {
      if (odometerStateJson != null) {
        saveOdometerState(odometerStateJson, nowMs)
      }
      return InsertLocationResult.Skipped
    }
    if (config.maxDaysToPersist == 0) {
      synchronized(lock) {
        immediateTransactionLocked {
          if (odometerStateJson != null) {
            db.execSQL(
              "INSERT OR REPLACE INTO odometer_state(singleton, state_json, updated_at) VALUES(1, ?, ?)",
              arrayOf<Any>(odometerStateJson, nowMs),
            )
          }
          pruneLocked(nowMs, maxDaysToPersist = 0, maxRecordsToPersist = config.maxRecordsToPersist)
        }
      }
      return InsertLocationResult.Skipped
    }
    if (input.payloadJson == null && input.renderError == null) {
      throw TrackingDatabaseException("payload_json or render_error must be non-null")
    }

    return synchronized(lock) {
      try {
        immediateTransactionLocked {
          if (odometerStateJson != null) {
            db.execSQL(
              "INSERT OR REPLACE INTO odometer_state(singleton, state_json, updated_at) VALUES(1, ?, ?)",
              arrayOf<Any>(odometerStateJson, nowMs),
            )
          }
          insertRecordLocked(input, config, nowMs)
        }
      } catch (e: TrackingDatabaseException) {
        throw e
      } catch (e: Exception) {
        throw TrackingDatabaseException("insertLocation failed: ${e.message}", e)
      }
    }
  }

  /** Inserts one rendered record and prunes. The caller holds [lock], is inside a transaction and has applied the persistence policy. */
  private fun insertRecordLocked(input: LocationRecordInput, config: NormalizedConfig, nowMs: Long): InsertLocationResult.Inserted {
    val stmt =
      db.compileStatement(
        "INSERT INTO location(uuid, bucket, event, occurred_at, inserted_at, record_json, payload_json, render_error) VALUES(?,?,?,?,?,?,?,?)"
      )
    return stmt.use {
      it.bindString(1, input.uuid)
      it.bindString(2, input.source.bucket)
      if (input.event != null) it.bindString(3, input.event) else it.bindNull(3)
      it.bindLong(4, input.occurredAtMs)
      it.bindLong(5, input.insertedAtMs)
      it.bindString(6, input.recordJson)
      if (input.payloadJson != null) it.bindString(7, input.payloadJson) else it.bindNull(7)
      if (input.renderError != null) it.bindString(8, input.renderError) else it.bindNull(8)
      val rowId = it.executeInsert()
      if (rowId < 0) throw TrackingDatabaseException("insertLocation failed")
      pruneLocked(nowMs, config.maxDaysToPersist, config.maxRecordsToPersist)
      InsertLocationResult.Inserted(rowId, input.uuid)
    }
  }

  fun prune(nowMs: Long, maxDaysToPersist: Int, maxRecordsToPersist: Int) {
    synchronized(lock) {
      immediateTransactionLocked { pruneLocked(nowMs, maxDaysToPersist, maxRecordsToPersist) }
    }
  }

  fun getCount(): Int =
    synchronized(lock) {
      db.rawQuery("SELECT COUNT(*) FROM location", null).use { c ->
        if (c.moveToFirst()) c.getInt(0) else 0
      }
    }

  fun getLocations(order: SortOrder = SortOrder.ASC): List<StoredTrackingLocation> =
    synchronized(lock) {
      val dir = if (order == SortOrder.ASC) "ASC" else "DESC"
      val out = mutableListOf<StoredTrackingLocation>()
      db.rawQuery(
        "SELECT id, uuid, bucket, event, occurred_at, inserted_at, record_json, payload_json, render_error, claim_id, claim_session, claimed_at FROM location ORDER BY id $dir",
        null,
      ).use { c ->
        while (c.moveToNext()) {
          out.add(
            StoredTrackingLocation(
              id = c.getLong(0),
              uuid = c.getString(1),
              bucket = c.getString(2),
              event = if (c.isNull(3)) null else c.getString(3),
              occurredAtMs = c.getLong(4),
              insertedAtMs = c.getLong(5),
              recordJson = c.getString(6),
              payloadJson = if (c.isNull(7)) null else c.getString(7),
              renderError = if (c.isNull(8)) null else c.getString(8),
              claimId = if (c.isNull(9)) null else c.getString(9),
              claimSession = if (c.isNull(10)) null else c.getString(10),
              claimedAtMs = if (c.isNull(11)) null else c.getLong(11),
            )
          )
        }
      }
      out
    }

  fun destroyLocation(uuid: String): Boolean =
    synchronized(lock) { db.delete("location", "uuid = ?", arrayOf(uuid)) > 0 }

  /** Deletes every location row, claimed by an upload or not, and returns how many were deleted. */
  fun destroyLocations(): Int = synchronized(lock) { db.delete("location", null, null) }

  // --- Odometer State ---

  override fun saveOdometerState(stateJson: String, updatedAtMs: Long) {
    synchronized(lock) {
      db.execSQL(
        "INSERT OR REPLACE INTO odometer_state(singleton, state_json, updated_at) VALUES(1, ?, ?)",
        arrayOf<Any>(stateJson, updatedAtMs),
      )
    }
  }

  override fun loadOdometerState(): OdometerSnapshot? =
    synchronized(lock) {
      db.rawQuery("SELECT state_json, updated_at FROM odometer_state WHERE singleton = 1", null).use { c ->
        if (c.moveToFirst()) OdometerSnapshot(c.getString(0), c.getLong(1)) else null
      }
    }

  // --- Geofences (slice 10.1b). Bound parameters only; no identifier, coordinate or extras is ever logged. ---

  override fun count(): Int =
    synchronized(lock) { db.rawQuery("SELECT COUNT(*) FROM geofence", null).use { if (it.moveToFirst()) it.getInt(0) else 0 } }

  override fun all(): List<StoredGeofence> =
    synchronized(lock) { db.rawQuery("SELECT $GEOFENCE_COLUMNS FROM geofence ORDER BY id", null).use(::readGeofences) }

  override fun maxRadius(): Double =
    synchronized(lock) {
      db.rawQuery("SELECT COALESCE(MAX(radius), 0) FROM geofence", null).use { if (it.moveToFirst()) it.getDouble(0) else 0.0 }
    }

  override fun candidates(boxes: List<LatLonRange>): List<StoredGeofence> =
    synchronized(lock) {
      val args = mutableListOf<String>()
      val clauses = mutableListOf<String>()
      for (b in boxes) {
        clauses.add("(latitude BETWEEN ? AND ? AND longitude BETWEEN ? AND ?)")
        args.addAll(listOf(b.minLat.toString(), b.maxLat.toString(), b.minLon.toString(), b.maxLon.toString()))
      }
      clauses.add("entry_state != 0")
      db.rawQuery("SELECT $GEOFENCE_COLUMNS FROM geofence WHERE ${clauses.joinToString(" OR ")} ORDER BY id", args.toTypedArray())
        .use(::readGeofences)
    }

  override fun get(identifier: String): StoredGeofence? =
    synchronized(lock) {
      db.rawQuery("SELECT $GEOFENCE_COLUMNS FROM geofence WHERE identifier = ?", arrayOf(identifier)).use(::readGeofences).firstOrNull()
    }

  override fun exists(identifier: String): Boolean =
    synchronized(lock) { db.rawQuery("SELECT 1 FROM geofence WHERE identifier = ?", arrayOf(identifier)).use { it.moveToFirst() } }

  /** One transaction: per definition delete the same identifier, then insert a fresh row (new id, state 0, hits 0, no state time). */
  override fun replace(defs: List<GeofenceDefinition>) {
    // Serialise before the transaction opens, so an unserialisable extras value changes nothing.
    val extras = defs.map { d -> d.extras?.let { toJson(it).toString() } }
    synchronized(lock) {
      immediateTransactionLocked {
        db.compileStatement("DELETE FROM geofence WHERE identifier = ?").use { delete ->
          db.compileStatement(
            "INSERT INTO geofence(identifier, latitude, longitude, radius, notify_on_entry, notify_on_exit, notify_on_dwell, loitering_delay, extras_json) VALUES(?,?,?,?,?,?,?,?,?)"
          ).use { insert ->
            defs.forEachIndexed { i, d ->
              delete.clearBindings()
              delete.bindString(1, d.identifier)
              delete.executeUpdateDelete()
              insert.clearBindings()
              insert.bindString(1, d.identifier)
              insert.bindDouble(2, d.latitude)
              insert.bindDouble(3, d.longitude)
              insert.bindDouble(4, d.radius)
              insert.bindLong(5, if (d.notifyOnEntry) 1 else 0)
              insert.bindLong(6, if (d.notifyOnExit) 1 else 0)
              insert.bindLong(7, if (d.notifyOnDwell) 1 else 0)
              insert.bindLong(8, d.loiteringDelayMs)
              extras[i]?.let { insert.bindString(9, it) }
              insert.executeInsert()
            }
          }
        }
      }
    }
  }

  /** One transaction; returns the rows deleted. */
  override fun remove(identifiers: List<String>): Int =
    synchronized(lock) {
      immediateTransactionLocked {
        var deleted = 0
        db.compileStatement("DELETE FROM geofence WHERE identifier = ?").use { st ->
          for (id in identifiers) {
            st.clearBindings()
            st.bindString(1, id)
            deleted += st.executeUpdateDelete()
          }
        }
        deleted
      }
    }

  override fun removeAll(): Int =
    synchronized(lock) { db.compileStatement("DELETE FROM geofence").use { it.executeUpdateDelete() } }

  /** One transaction, so states and journal never disagree after a crash; `hits` and `state_updated_at` are left alone. */
  override fun resetStates() {
    synchronized(lock) {
      immediateTransactionLocked {
        db.execSQL(
          "UPDATE geofence SET entry_state = 0, pending_exit_at = NULL, pending_exit_json = NULL, dwell_due_at = NULL, initial_check_pending = 1"
        )
        db.execSQL("DELETE FROM geofence_path")
      }
    }
  }

  // --- Transitions (slice 10.2b) ---

  private class RowGone : Exception()

  override fun transitionRows(ids: List<Long>): List<GeofenceTransitionRow> {
    if (ids.isEmpty()) return emptyList()
    return synchronized(lock) {
      db.rawQuery(
        "SELECT $GEOFENCE_COLUMNS, $TRANSITION_COLUMNS FROM geofence WHERE id IN (${ids.joinToString(",") { "?" }}) ORDER BY id",
        ids.map { it.toString() }.toTypedArray(),
      ).use(::readTransitionRows)
    }
  }

  override fun activeTransitionRows(): List<GeofenceTransitionRow> =
    synchronized(lock) {
      db.rawQuery("SELECT $GEOFENCE_COLUMNS, $TRANSITION_COLUMNS FROM geofence WHERE entry_state = 2 OR dwell_due_at IS NOT NULL ORDER BY id", null)
        .use(::readTransitionRows)
    }

  private fun readTransitionRows(c: android.database.Cursor): List<GeofenceTransitionRow> {
    val out = mutableListOf<GeofenceTransitionRow>()
    while (c.moveToNext()) {
      out.add(
        GeofenceTransitionRow(
          stored = readGeofence(c),
          pendingExitAtMs = if (c.isNull(13)) null else c.getLong(13),
          pendingExitFix = GeofencePendingJson.read(if (c.isNull(14)) null else c.getString(14)),
          dwellDueAtMs = if (c.isNull(15)) null else c.getLong(15),
          initialCheckPending = c.getInt(16) != 0,
        )
      )
    }
    return out
  }

  /** One transaction: the row update, then each record in order (policy, insert, prune). A missing row or a failing record rolls everything back. */
  override fun commitTransition(c: GeofenceTransitionCommit, config: NormalizedConfig, enabled: Boolean, nowMs: Long): GeofenceCommitResult =
    synchronized(lock) {
      try {
        immediateTransactionLocked {
          val changed =
            db.compileStatement(
              "UPDATE geofence SET entry_state = ?, state_updated_at = COALESCE(?, state_updated_at), pending_exit_at = ?, pending_exit_json = ?, " +
                "dwell_due_at = ?, hits = hits + ?, initial_check_pending = CASE WHEN ? THEN 0 ELSE initial_check_pending END WHERE id = ?"
            ).use { st ->
              st.bindLong(1, c.entryState.toLong())
              if (c.stateUpdatedAtSec != null) st.bindLong(2, c.stateUpdatedAtSec) else st.bindNull(2)
              if (c.pendingExitAtMs != null) st.bindLong(3, c.pendingExitAtMs) else st.bindNull(3)
              if (c.pendingExitJson != null) st.bindString(4, c.pendingExitJson) else st.bindNull(4)
              if (c.dwellDueAtMs != null) st.bindLong(5, c.dwellDueAtMs) else st.bindNull(5)
              st.bindLong(6, c.hitsDelta.toLong())
              st.bindLong(7, if (c.clearInitialCheck) 1 else 0)
              st.bindLong(8, c.id)
              st.executeUpdateDelete()
            }
          if (changed == 0) throw RowGone()
          var inserted = 0
          for (r in c.records) {
            val persist = PersistencePolicy.shouldPersist(r.source, r.sample, r.requestedPersist, enabled, config)
            if (!persist || config.maxDaysToPersist == 0) continue
            if (r.payloadJson == null && r.renderError == null) throw TrackingDatabaseException("payload_json or render_error must be non-null")
            insertRecordLocked(r, config, nowMs)
            inserted++
          }
          GeofenceCommitResult(true, inserted)
        }
      } catch (_: RowGone) {
        GeofenceCommitResult(false, 0)
      } catch (e: TrackingDatabaseException) {
        throw e
      } catch (e: Exception) {
        throw TrackingDatabaseException("commitTransition failed: ${e.message}", e)
      }
    }

  /** Insert, then drop points outside the window or in the future and keep the newest [PATH_MAX_POINTS]; one transaction. */
  override fun appendPath(fix: TFix, monotonicMs: Long, nowMs: Long) {
    synchronized(lock) {
      immediateTransactionLocked {
        db.execSQL(
          "INSERT INTO geofence_path(latitude, longitude, accuracy, recorded_at, monotonic_ms) VALUES(?,?,?,?,?)",
          arrayOf<Any>(fix.lat, fix.lon, fix.accuracy, fix.timeMs, monotonicMs),
        )
        db.execSQL("DELETE FROM geofence_path WHERE recorded_at < ? OR recorded_at > ?", arrayOf<Any>(nowMs - PathEvidence.WINDOW_MS, nowMs))
        db.execSQL(
          "DELETE FROM geofence_path WHERE id NOT IN (SELECT id FROM geofence_path ORDER BY recorded_at DESC, id DESC LIMIT ${PathEvidence.MAX_POINTS})"
        )
      }
    }
  }

  override fun pathPoints(): List<TFix> =
    synchronized(lock) {
      val out = mutableListOf<TFix>()
      db.rawQuery("SELECT latitude, longitude, accuracy, recorded_at FROM geofence_path ORDER BY recorded_at, id", null).use { c ->
        while (c.moveToNext()) out.add(TFix(c.getDouble(0), c.getDouble(1), c.getDouble(2), c.getLong(3)))
      }
      out
    }

  private fun readGeofences(c: android.database.Cursor): List<StoredGeofence> {
    val out = mutableListOf<StoredGeofence>()
    while (c.moveToNext()) out.add(readGeofence(c))
    return out
  }

  @Suppress("UNCHECKED_CAST")
  private fun readGeofence(c: android.database.Cursor): StoredGeofence {
    // A corrupt extras_json reads as no extras (as on iOS), so one bad row can't break every read.
    val extras = if (c.isNull(9)) null else runCatching { fromJson(JSONObject(c.getString(9))) as Map<String, Any?> }.getOrNull()
    return StoredGeofence(
      id = c.getLong(0),
      definition =
        GeofenceDefinition(
          identifier = c.getString(1),
          latitude = c.getDouble(2),
          longitude = c.getDouble(3),
          radius = c.getDouble(4),
          notifyOnEntry = c.getInt(5) != 0,
          notifyOnExit = c.getInt(6) != 0,
          notifyOnDwell = c.getInt(7) != 0,
          loiteringDelayMs = c.getLong(8),
          extras = extras,
        ),
      entryState = c.getInt(10),
      hits = c.getInt(11),
      stateUpdatedAt = if (c.isNull(12)) null else c.getLong(12),
    )
  }

  // --- Monitored geofences: what the OS is asked to watch (the 10.1a registry port). `boot_id` holds the epoch. ---

  override fun load(): List<MonitoredGeofence> =
    synchronized(lock) {
      val out = mutableListOf<MonitoredGeofence>()
      db.rawQuery("SELECT geofence_id, request_id, identifier, boot_id, state FROM monitored_geofence ORDER BY geofence_id", null).use { c ->
        while (c.moveToNext()) {
          out.add(
            MonitoredGeofence(
              c.getLong(0),
              c.getString(1),
              c.getString(2),
              c.getString(3),
              MonitoredState.valueOf(c.getString(4).uppercase()),
            )
          )
        }
      }
      out
    }

  override fun saveAdding(rows: List<MonitoredGeofence>) {
    if (rows.isEmpty()) return
    val now = System.currentTimeMillis()
    synchronized(lock) {
      immediateTransactionLocked {
        db.compileStatement(
          "INSERT OR REPLACE INTO monitored_geofence(geofence_id, request_id, identifier, boot_id, state, updated_at) VALUES(?,?,?,?,'adding',?)"
        ).use { st ->
          for (r in rows) {
            st.clearBindings()
            st.bindLong(1, r.geofenceId)
            st.bindString(2, r.requestId)
            st.bindString(3, r.identifier)
            st.bindString(4, r.epoch)
            st.bindLong(5, now)
            st.executeInsert()
          }
        }
      }
    }
  }

  override fun markRemoving(geofenceIds: List<Long>) = setMonitoredState(geofenceIds, "removing")

  override fun markActive(geofenceIds: List<Long>) = setMonitoredState(geofenceIds, "active")

  override fun delete(geofenceIds: List<Long>) {
    if (geofenceIds.isEmpty()) return
    synchronized(lock) {
      immediateTransactionLocked {
        db.compileStatement("DELETE FROM monitored_geofence WHERE geofence_id = ?").use { st ->
          for (id in geofenceIds) {
            st.clearBindings()
            st.bindLong(1, id)
            st.executeUpdateDelete()
          }
        }
      }
    }
  }

  private fun setMonitoredState(geofenceIds: List<Long>, state: String) {
    if (geofenceIds.isEmpty()) return
    val now = System.currentTimeMillis()
    synchronized(lock) {
      immediateTransactionLocked {
        db.compileStatement("UPDATE monitored_geofence SET state = ?, updated_at = ? WHERE geofence_id = ?").use { st ->
          for (id in geofenceIds) {
            st.clearBindings()
            st.bindString(1, state)
            st.bindLong(2, now)
            st.bindLong(3, id)
            st.executeUpdateDelete()
          }
        }
      }
    }
  }

  // --- Claim-Based Upload Locking (Slice 2.3) ---

  /**
   * Stamps `claim_id`, `claim_session`, and `claimed_at` on unlocked, render-valid rows in a
   * `BEGIN IMMEDIATE` transaction and commits before returning so no transaction is held over network I/O.
   */
  fun claim(limit: Int?, order: SortOrder, sessionId: String, nowMs: Long): UploadClaim =
    synchronized(lock) {
      val claimId = UUID.randomUUID().toString()
      val sqlLimit = limit ?: -1
      val dir = if (order == SortOrder.ASC) "ASC" else "DESC"

      val records =
        immediateTransactionLocked {
          db.execSQL(
            """
            UPDATE location
            SET claim_id = ?, claim_session = ?, claimed_at = ?
            WHERE id IN (
              SELECT id FROM location
              WHERE claim_id IS NULL AND payload_json IS NOT NULL
              ORDER BY id $dir
              LIMIT ?
            )
            """.trimIndent(),
            arrayOf<Any>(claimId, sessionId, nowMs, sqlLimit),
          )
          val claimed = mutableListOf<ClaimedLocation>()
          db.rawQuery(
            "SELECT id, uuid, record_json, payload_json FROM location WHERE claim_id = ? ORDER BY id $dir",
            arrayOf(claimId),
          ).use { c ->
            while (c.moveToNext()) {
              claimed.add(
                ClaimedLocation(
                  id = c.getLong(0),
                  uuid = c.getString(1),
                  recordJson = c.getString(2),
                  payloadJson = c.getString(3),
                )
              )
            }
          }
          claimed
        }
      UploadClaim(claimId = claimId, sessionId = sessionId, records = records)
    }

  /**
   * The rows `claimId` still holds, in [order] (the order the claim was taken in): rows deleted since the claim was
   * taken are gone, rows of other claims or of no claim are never returned. Empty when the claim holds nothing.
   */
  fun reloadClaim(claimId: String, order: SortOrder, sessionId: String): UploadClaim =
    synchronized(lock) {
      val dir = if (order == SortOrder.ASC) "ASC" else "DESC"
      val held = mutableListOf<ClaimedLocation>()
      db.rawQuery(
        "SELECT id, uuid, record_json, payload_json FROM location WHERE claim_id = ? ORDER BY id $dir",
        arrayOf(claimId),
      ).use { c ->
        while (c.moveToNext()) {
          held.add(
            ClaimedLocation(
              id = c.getLong(0),
              uuid = c.getString(1),
              recordJson = c.getString(2),
              payloadJson = c.getString(3),
            )
          )
        }
      }
      UploadClaim(claimId = claimId, sessionId = sessionId, records = held)
    }

  /** Rows a claim could take now: unlocked and rendered. This is what the auto-sync threshold counts. */
  fun uploadableCount(): Int =
    synchronized(lock) {
      db.rawQuery("SELECT COUNT(*) FROM location WHERE claim_id IS NULL AND payload_json IS NOT NULL", null).use { c ->
        if (c.moveToFirst()) c.getInt(0) else 0
      }
    }

  /** Deletes all rows belonging to a confirmed upload claim. */
  fun destroyClaim(claimId: String): Int =
    synchronized(lock) { db.delete("location", "claim_id = ?", arrayOf(claimId)) }

  /** Unlocks rows belonging to a failed or cancelled upload claim so they can be retried later. */
  fun unlockClaim(claimId: String): Int =
    synchronized(lock) {
      val stmt =
        db.compileStatement(
          "UPDATE location SET claim_id = NULL, claim_session = NULL, claimed_at = NULL WHERE claim_id = ?"
        )
      stmt.use {
        it.bindString(1, claimId)
        it.executeUpdateDelete()
      }
    }

  /** Clears stale upload locks left behind by earlier process sessions before startup uploads begin. */
  fun recoverStaleClaims(currentSessionId: String): Int =
    synchronized(lock) {
      val stmt =
        db.compileStatement(
          "UPDATE location SET claim_id = NULL, claim_session = NULL, claimed_at = NULL WHERE claim_id IS NOT NULL AND claim_session <> ?"
        )
      stmt.use {
        it.bindString(1, currentSessionId)
        it.executeUpdateDelete()
      }
    }

  // --- Diagnostics / Tests ---

  internal fun pragmaString(name: String): String =
    synchronized(lock) {
      db.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getString(0) else "" }
    }

  internal fun pragmaLong(name: String): Long =
    synchronized(lock) {
      db.rawQuery("PRAGMA $name", null).use { if (it.moveToFirst()) it.getLong(0) else -1L }
    }

  internal fun columnNames(table: String): Set<String> =
    synchronized(lock) {
      val names = mutableSetOf<String>()
      db.rawQuery("PRAGMA table_info($table)", null).use { c ->
        while (c.moveToNext()) names.add(c.getString(c.getColumnIndexOrThrow("name")))
      }
      names
    }

  internal fun tableNames(): Set<String> =
    synchronized(lock) {
      val names = mutableSetOf<String>()
      db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
        while (c.moveToNext()) names.add(c.getString(0))
      }
      names
    }

  override fun close() {
    synchronized(lock) {
      if (db.isOpen) db.close()
    }
  }

  private fun pruneLocked(nowMs: Long, maxDaysToPersist: Int, maxRecordsToPersist: Int) {
    if (maxDaysToPersist >= 0) {
      val cutoff = cutoffMs(nowMs, maxDaysToPersist)
      db.execSQL("DELETE FROM location WHERE inserted_at <= ?", arrayOf<Any>(cutoff))
    }
    if (maxRecordsToPersist >= 0) {
      db.execSQL(
        """
        DELETE FROM location
        WHERE id IN (
          SELECT id FROM location
          ORDER BY id ASC
          LIMIT max(0, (SELECT COUNT(*) FROM location) - ?)
        )
        """.trimIndent(),
        arrayOf<Any>(maxRecordsToPersist),
      )
    }
  }

  private fun <T> immediateTransactionLocked(body: () -> T): T {
    db.beginTransactionNonExclusive()
    return try {
      val result = body()
      db.setTransactionSuccessful()
      result
    } finally {
      db.endTransaction()
    }
  }

  companion object {
    private const val TRANSITION_COLUMNS = "pending_exit_at, pending_exit_json, dwell_due_at, initial_check_pending"

    private const val GEOFENCE_COLUMNS =
      "id, identifier, latitude, longitude, radius, notify_on_entry, notify_on_exit, notify_on_dwell, loitering_delay, extras_json, entry_state, hits, state_updated_at"

    /** Writes nested maps, lists, numbers, strings, booleans and nulls; null stays JSON null (org.json's own map constructor can drop it). */
    internal fun toJson(value: Any?): Any =
      when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> JSONObject().also { o -> value.forEach { (k, v) -> o.put(k.toString(), toJson(v)) } }
        is Iterable<*> -> JSONArray().also { a -> value.forEach { a.put(toJson(it)) } }
        is Number, is Boolean, is String -> value
        else -> value.toString()
      }

    internal fun fromJson(value: Any?): Any? =
      when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> LinkedHashMap<String, Any?>().also { out -> value.keys().forEach { out[it] = fromJson(value.get(it)) } }
        is JSONArray -> (0 until value.length()).map { fromJson(value.get(it)) }
        else -> value
      }

    const val MS_PER_DAY: Long = 86_400_000L

    internal fun cutoffMs(nowMs: Long, maxDays: Int): Long {
      if (maxDays.toLong() > Long.MAX_VALUE / MS_PER_DAY) return Long.MIN_VALUE
      val delta = maxDays.toLong() * MS_PER_DAY
      return if (nowMs < Long.MIN_VALUE + delta) Long.MIN_VALUE else nowMs - delta
    }
  }
}
