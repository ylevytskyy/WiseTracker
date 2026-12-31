package test.invalid.wisetracker

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import android.database.sqlite.SQLiteDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import wisetracker.core.ConfigNormalizer
import wisetracker.core.ConfigPlatform
import wisetracker.core.GeoBox
import wisetracker.core.GeofenceChange
import wisetracker.core.GeofenceDefinition
import wisetracker.core.GeofenceError
import wisetracker.core.GeofenceService
import wisetracker.core.InsertLocationResult
import wisetracker.core.InsertSource
import wisetracker.core.LocationRecordInput
import wisetracker.core.MonitoredGeofence
import wisetracker.core.MonitoredState
import wisetracker.core.GeofenceCommitResult
import wisetracker.core.GeofencePendingJson
import wisetracker.core.GeofenceTransitionCommit
import wisetracker.core.OdometerSnapshot
import wisetracker.core.PathEvidence
import wisetracker.core.TFix
import wisetracker.core.SortOrder

@RunWith(AndroidJUnit4::class)
class TrackingDatabaseTest {
  private lateinit var dir: File

  @Before
  fun setUp() {
    val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    dir = File(ctx.noBackupFilesDir, "wt-db-test-${UUID.randomUUID()}")
  }

  @After
  fun tearDown() {
    dir.deleteRecursively()
  }

  @Test
  fun twoSeparateDatabasesWalModeSchemaAndOdometerPersistence() {
    val tracking = TrackingDatabase(dir)
    val logs = LogsDatabase(dir)
    try {
      assertNotEquals(tracking.dbFile.absolutePath, logs.dbFile.absolutePath)
      assertEquals("wal", tracking.pragmaString("journal_mode").lowercase())
      assertTrue(tracking.pragmaLong("busy_timeout") >= 2500L)
      assertEquals("wal", logs.pragmaString("journal_mode").lowercase())
      assertTrue(logs.pragmaLong("busy_timeout") >= 2500L)

      val tables = tracking.tableNames()
      assertTrue(tables.contains("location"))
      assertTrue(tables.contains("geofence"))
      assertTrue(tables.contains("monitored_geofence"))
      assertTrue(tables.contains("odometer_state"))

      tracking.saveOdometerState("{\"distance\":123.4}", 1_700_000_000_000L)
      val logId = logs.append(1_700_000_000_000L, 2, "Test", "hello")
      assertTrue(logId > 0)
    } finally {
      tracking.close()
      logs.close()
    }

    TrackingDatabase(dir).use { tracking2 ->
      LogsDatabase(dir).use { logs2 ->
        assertEquals(OdometerSnapshot("{\"distance\":123.4}", 1_700_000_000_000L), tracking2.loadOdometerState())
        val entries = logs2.query(10)
        assertEquals(1, entries.size)
        assertEquals("hello", entries.first().message)

        logs2.prune(1_700_000_000_000L + 4 * TrackingDatabase.MS_PER_DAY, maxDays = 3)
        assertTrue(logs2.query(10).isEmpty())
      }
    }
  }

  @Test
  fun dualJsonPersistModeAndPruningByInsertedAtAndMaxRecords() {
    TrackingDatabase(dir).use { db ->
      val now = 1_700_000_000_000L
      val geoOnly =
        ConfigNormalizer.commit(
          current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
          incoming = mapOf("persistence" to mapOf("persistMode" to "Geofence", "maxDaysToPersist" to 2)),
          reset = true,
          platform = ConfigPlatform.ANDROID,
        ).current

      assertEquals(
        InsertLocationResult.Skipped,
        db.insertLocation(
          LocationRecordInput(
            uuid = "u-skip",
            source = InsertSource.TRACKING,
            occurredAtMs = now,
            insertedAtMs = now,
            recordJson = "{\"uuid\":\"u-skip\"}",
            payloadJson = "{\"p\":1}",
          ),
          enabled = true,
          config = geoOnly,
          nowMs = now,
        ),
      )

      val geoRes =
        db.insertLocation(
          LocationRecordInput(
            uuid = "u-geo",
            source = InsertSource.GEOFENCE,
            event = "geofence",
            occurredAtMs = now,
            insertedAtMs = now,
            recordJson = "{\"uuid\":\"u-geo\"}",
            payloadJson = "{\"g\":1}",
          ),
          enabled = true,
          config = geoOnly,
          nowMs = now,
        )
      assertTrue(geoRes is InsertLocationResult.Inserted)

      val zeroCap =
        ConfigNormalizer.commit(
          current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
          incoming = mapOf("persistence" to mapOf("maxRecordsToPersist" to 0)),
          reset = true,
          platform = ConfigPlatform.ANDROID,
        ).current
      assertEquals(
        InsertLocationResult.Skipped,
        db.insertLocation(
          LocationRecordInput(
            uuid = "u-zero",
            source = InsertSource.MANUAL_INSERT,
            occurredAtMs = now,
            insertedAtMs = now,
            recordJson = "{}",
            payloadJson = "{}",
          ),
          enabled = true,
          config = zeroCap,
          nowMs = now,
        ),
      )

      db.destroyLocations()
      val cap2 =
        ConfigNormalizer.commit(
          current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
          incoming = mapOf("persistence" to mapOf("maxRecordsToPersist" to 2, "maxDaysToPersist" to 5)),
          reset = true,
          platform = ConfigPlatform.ANDROID,
        ).current

      for (i in 1..4) {
        db.insertLocation(
          LocationRecordInput(
            uuid = "u-$i",
            source = InsertSource.TRACKING,
            occurredAtMs = now - 30 * TrackingDatabase.MS_PER_DAY,
            insertedAtMs = now + i * 1000L,
            recordJson = "{\"seq\":$i}",
            payloadJson = "{\"upload\":$i}",
          ),
          enabled = true,
          config = cap2,
          nowMs = now + i * 1000L,
        )
      }

      val remaining = db.getLocations(SortOrder.ASC)
      assertEquals(listOf("u-3", "u-4"), remaining.map { it.uuid })
      assertEquals("{\"seq\":3}", remaining.first().recordJson)
      assertEquals("{\"upload\":3}", remaining.first().payloadJson)

      db.prune(now + 6 * TrackingDatabase.MS_PER_DAY, maxDaysToPersist = 5, maxRecordsToPersist = -1)
      assertEquals(0, db.getCount())
    }
  }

  @Test
  fun destroyLocationsCountsEveryRowIncludingClaimedAndRenderFailedAndLeavesAnEmptyQueue() {
    val cfg = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)
    val now = 1_700_000_000_000L
    TrackingDatabase(dir).use { db ->
      assertEquals(0, db.destroyLocations())
      for (i in 1..3) {
        db.insertLocation(
          LocationRecordInput(
            uuid = "q-$i",
            source = InsertSource.TRACKING,
            occurredAtMs = now,
            insertedAtMs = now + i,
            recordJson = "{\"uuid\":\"q-$i\"}",
            payloadJson = "{\"seq\":$i}",
          ),
          enabled = true,
          config = cfg,
          nowMs = now + i,
        )
      }
      db.insertLocation(
        LocationRecordInput(
          uuid = "q-bad",
          source = InsertSource.TRACKING,
          occurredAtMs = now,
          insertedAtMs = now + 4,
          recordJson = "{\"uuid\":\"q-bad\"}",
          payloadJson = null,
          renderError = "Unknown tag",
        ),
        enabled = true,
        config = cfg,
        nowMs = now + 4,
      )
      // One row is claimed by an in-flight upload: it is deleted too.
      val claim = db.claim(limit = 1, order = SortOrder.ASC, sessionId = "session-A", nowMs = now + 10)
      assertEquals(listOf("q-1"), claim.records.map { it.uuid })

      assertEquals(4, db.destroyLocations())
      assertEquals(0, db.getCount())
      assertTrue(db.reloadClaim(claim.claimId, SortOrder.ASC, "session-A").records.isEmpty())
      assertEquals(0, db.destroyClaim(claim.claimId))
      assertEquals(0, db.destroyLocations())
    }
  }

  @Test
  fun claimDestroyUnlockRenderErrorExclusionAndCrashRecovery() {
    val cfg = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)
    val now = 1_700_000_000_000L

    TrackingDatabase(dir).use { db ->
      for (i in 1..3) {
        db.insertLocation(
          LocationRecordInput(
            uuid = "valid-$i",
            source = InsertSource.TRACKING,
            occurredAtMs = now,
            insertedAtMs = now + i,
            recordJson = "{\"uuid\":\"valid-$i\"}",
            payloadJson = "{\"seq\":$i}",
          ),
          enabled = true,
          config = cfg,
          nowMs = now + i,
        )
      }
      db.insertLocation(
        LocationRecordInput(
          uuid = "bad-template",
          source = InsertSource.TRACKING,
          occurredAtMs = now,
          insertedAtMs = now + 4,
          recordJson = "{\"uuid\":\"bad-template\"}",
          payloadJson = null,
          renderError = "Unknown tag",
        ),
        enabled = true,
        config = cfg,
        nowMs = now + 4,
      )

      assertEquals(4, db.getCount())

      val claim1 = db.claim(limit = 2, order = SortOrder.ASC, sessionId = "session-A", nowMs = now + 10)
      assertEquals(listOf("valid-1", "valid-2"), claim1.records.map { it.uuid })

      val claim2 = db.claim(limit = 5, order = SortOrder.ASC, sessionId = "session-A", nowMs = now + 11)
      assertEquals(listOf("valid-3"), claim2.records.map { it.uuid })

      assertEquals(2, db.destroyClaim(claim1.claimId))
      assertEquals(2, db.getCount())

      assertEquals(1, db.unlockClaim(claim2.claimId))

      val crashedClaim = db.claim(limit = 1, order = SortOrder.DESC, sessionId = "session-A", nowMs = now + 20)
      assertEquals(listOf("valid-3"), crashedClaim.records.map { it.uuid })
    }

    // Reopen as new process session-B
    TrackingDatabase(dir).use { reopened ->
      val emptyClaim = reopened.claim(limit = 5, order = SortOrder.ASC, sessionId = "session-B", nowMs = now + 30)
      assertTrue(emptyClaim.records.isEmpty())

      assertEquals(1, reopened.recoverStaleClaims("session-B"))

      val afterRecovery = reopened.claim(limit = 5, order = SortOrder.ASC, sessionId = "session-B", nowMs = now + 31)
      assertEquals(listOf("valid-3"), afterRecovery.records.map { it.uuid })
      assertEquals(0, reopened.recoverStaleClaims("session-B"))

      // Unlimited claim (limit = null) and zero claim (limit = 0)
      reopened.unlockClaim(afterRecovery.claimId)
      assertTrue(reopened.claim(limit = 0, order = SortOrder.ASC, sessionId = "session-B", nowMs = now + 32).records.isEmpty())
      assertEquals(
        listOf("valid-3"),
        reopened.claim(limit = null, order = SortOrder.ASC, sessionId = "session-B", nowMs = now + 33).records.map { it.uuid },
      )

      // Duplicate UUID wraps in TrackingDatabaseException
      var dupThrown = false
      try {
        reopened.insertLocation(
          LocationRecordInput(
            uuid = "valid-3",
            source = InsertSource.TRACKING,
            occurredAtMs = now,
            insertedAtMs = now + 35,
            recordJson = "{}",
            payloadJson = "{}",
          ),
          enabled = true,
          config = cfg,
          nowMs = now + 35,
        )
      } catch (_: TrackingDatabaseException) {
        dupThrown = true
      }
      assertTrue("duplicate uuid must throw TrackingDatabaseException", dupThrown)

      // maxDaysToPersist == 0 skips insert and purges existing records; huge maxDays does not overflow
      val zeroDays =
        ConfigNormalizer.commit(
          current = cfg,
          incoming = mapOf("persistence" to mapOf("maxDaysToPersist" to 0)),
          reset = false,
          platform = ConfigPlatform.ANDROID,
        ).current
      assertEquals(
        InsertLocationResult.Skipped,
        reopened.insertLocation(
          LocationRecordInput(
            uuid = "u-zero-days",
            source = InsertSource.TRACKING,
            occurredAtMs = now,
            insertedAtMs = now + 40,
            recordJson = "{}",
            payloadJson = "{}",
          ),
          enabled = true,
          config = zeroDays,
          nowMs = now + 40,
        ),
      )
      assertEquals(0, reopened.getCount())

      reopened.prune(nowMs = now + 50, maxDaysToPersist = Int.MAX_VALUE, maxRecordsToPersist = -1)
    }
  }

  // --- Geofences (slice 10.1b) ---

  private fun def(
    id: String,
    lat: Double = 10.0,
    lon: Double = 20.0,
    radius: Double = 100.0,
    extras: Map<String, Any?>? = null,
  ) = GeofenceDefinition(id, lat, lon, radius, true, false, true, 5_000L, extras)

  private fun input(id: String, lat: Double = 10.0, lon: Double = 20.0): Map<String, Any?> =
    mapOf("identifier" to id, "latitude" to lat, "longitude" to lon, "radius" to 100.0)

  /** A second connection for planting and reading raw state; WAL lets it coexist with the database under test. */
  private fun <T> raw(db: TrackingDatabase, block: (SQLiteDatabase) -> T): T {
    val conn = SQLiteDatabase.openDatabase(db.dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
    try {
      return block(conn)
    } finally {
      conn.close()
    }
  }

  private fun SQLiteDatabase.long(sql: String): Long = rawQuery(sql, null).use { it.moveToFirst(); it.getLong(0) }

  @Test
  fun resetStatesZeroesEveryEntryStateAndLeavesStateTimesAndHitsAlone() {
    TrackingDatabase(dir).use { db ->
      db.replace((1..7_000).map { def("g$it", lat = 10.0 + it * 0.0001) })
      raw(db) { it.execSQL("UPDATE geofence SET entry_state = id % 3, state_updated_at = 1000 + id, hits = 5") }
      assertTrue(raw(db) { it.long("SELECT COUNT(*) FROM geofence WHERE entry_state != 0") } > 4_000)

      db.resetStates()

      assertEquals(7_000, db.count())
      assertEquals(0L, raw(db) { it.long("SELECT COUNT(*) FROM geofence WHERE entry_state != 0") })
      assertEquals(7_000L, raw(db) { it.long("SELECT COUNT(*) FROM geofence WHERE state_updated_at = 1000 + id AND hits = 5") })
    }
  }

  @Test
  fun aBatchWithAnInvalidEntryStoresNothingThroughTheService() {
    TrackingDatabase(dir).use { db ->
      val service = GeofenceService(db) {}
      val e = assertThrows(GeofenceError::class.java) { service.addAll(listOf(input("a"), input("b"), input("c", lat = 95.0))) }
      assertEquals("geofences[2].latitude: must be a number from -90 to 90", e.message)
      assertEquals(0, db.count())
    }
  }

  @Test
  fun aConstraintFailureInTheMiddleOfAReplaceRollsBackTheWholeBatch() {
    TrackingDatabase(dir).use { db ->
      db.replace(listOf(def("keep", lat = 1.0)))
      val before = db.get("keep")!!
      // Latitude 95 passes no validator here: the table CHECK rejects it after "keep" was already deleted and "new" inserted.
      assertThrows(Exception::class.java) { db.replace(listOf(def("keep", lat = 2.0), def("new"), def("bad", lat = 95.0))) }
      assertEquals(listOf(before), db.all())
    }
  }

  @Test
  fun removeManyOfAnEmptyListDeletesNothingAndAPartialListReportsTheCounts() {
    TrackingDatabase(dir).use { db ->
      val changes = mutableListOf<GeofenceChange>()
      val service = GeofenceService(db) { changes.add(it) }
      service.addAll(listOf(input("a"), input("b")))
      changes.clear()
      service.removeMany(emptyList())
      assertEquals(2, db.count())
      assertTrue(changes.isEmpty())
      val e = assertThrows(GeofenceError::class.java) { service.removeMany(listOf("a", "zzz")) }
      assertEquals("NOT_FOUND", e.code)
      assertEquals("deleted 1 of 2 geofences", e.message)
      assertEquals(listOf("b"), db.all().map { it.definition.identifier })
      service.removeMany(null)
      assertEquals(0, db.count())
      assertEquals(GeofenceChange.REMOVED_ALL, changes.last())
    }
  }

  @Test
  fun aBoxAcrossTheAntimeridianFindsRowsOnBothSidesPlusRowsWithAnEntryState() {
    TrackingDatabase(dir).use { db ->
      db.replace(
        listOf(
          def("east", lat = 0.0, lon = 179.95),
          def("west", lat = 0.0, lon = -179.95),
          def("far", lat = 0.0, lon = 170.0),
          def("farInside", lat = 40.0, lon = -100.0),
          def("north", lat = 5.0, lon = 179.9),
        )
      )
      raw(db) { it.execSQL("UPDATE geofence SET entry_state = 2 WHERE identifier = 'farInside'") }
      val boxes = GeoBox.around(0.0, 179.9, 50_000.0)
      assertEquals(2, boxes.size)
      val found = db.candidates(boxes).map { it.definition.identifier }
      assertEquals(listOf("east", "west", "farInside"), found)
    }
  }

  @Test
  fun candidatesWithNoBoxesReturnOnlyRowsWithAnEntryState() {
    TrackingDatabase(dir).use { db ->
      db.replace(listOf(def("a"), def("b")))
      raw(db) { it.execSQL("UPDATE geofence SET entry_state = 1 WHERE identifier = 'b'") }
      assertEquals(listOf("b"), db.candidates(emptyList()).map { it.definition.identifier })
    }
  }

  @Test
  fun extrasRoundTripAsTheSameNestedMap() {
    TrackingDatabase(dir).use { db ->
      val extras =
        mapOf(
          "n" to 1,
          "d" to 2.5,
          "s" to "text \"quoted\" \u00e9",
          "b" to true,
          "nil" to null,
          "list" to listOf(1, 2.5, "x", null, mapOf("k" to false)),
          "obj" to mapOf("deep" to mapOf("v" to -3)),
        )
      db.replace(listOf(def("a", extras = extras), def("none")))
      assertEquals(extras, db.get("a")!!.definition.extras)
      assertNull(db.get("none")!!.definition.extras)
      assertNull(raw(db) { c -> c.rawQuery("SELECT vertices_json FROM geofence WHERE identifier = 'a'", null).use { it.moveToFirst(); if (it.isNull(0)) null else it.getString(0) } })
    }
  }

  @Test
  fun corruptExtrasJsonReadsAsNoExtrasInsteadOfFailingEveryRead() {
    TrackingDatabase(dir).use { db ->
      db.replace(listOf(def("a", extras = mapOf("k" to 1)), def("b")))
      raw(db) { c -> c.execSQL("UPDATE geofence SET extras_json = '{bad' WHERE identifier = 'a'") }
      assertEquals(listOf("a", "b"), db.all().map { it.definition.identifier })
      assertNull(db.get("a")!!.definition.extras)
    }
  }

  @Test
  fun replaceGivesANewIdAndResetsStateAndIdentifiersAreBoundNotInterpolated() {
    TrackingDatabase(dir).use { db ->
      val hostile = "a'; DROP TABLE geofence; --"
      db.replace(listOf(def(hostile)))
      val first = db.get(hostile)!!
      raw(db) { it.execSQL("UPDATE geofence SET entry_state = 2, hits = 4, state_updated_at = 77") }
      assertEquals(2, db.get(hostile)!!.entryState)
      db.replace(listOf(def(hostile, lat = 11.0)))
      val second = db.get(hostile)!!
      assertTrue(second.id > first.id)
      assertEquals(0, second.entryState)
      assertEquals(0, second.hits)
      assertNull(second.stateUpdatedAt)
      assertEquals(1, db.count())
      assertTrue(db.exists(hostile))
      assertFalse(db.exists("other"))
    }
  }

  @Test
  fun countMaxRadiusAndOrderOnAnEmptyAndAFilledTable() {
    TrackingDatabase(dir).use { db ->
      assertEquals(0, db.count())
      assertEquals(0.0, db.maxRadius(), 0.0)
      db.replace(listOf(def("z", radius = 50.0), def("a", radius = 900.0), def("m", radius = 10.0)))
      assertEquals(3, db.count())
      assertEquals(900.0, db.maxRadius(), 0.0)
      assertEquals(listOf("z", "a", "m"), db.all().map { it.definition.identifier })
      assertEquals(1, db.remove(listOf("a", "nope")))
      assertEquals(2, db.removeAll())
    }
  }

  @Test
  fun anOldMonitoredGeofenceTableGainsTheIdentifierColumnAndKeepsItsRows() {
    dir.mkdirs()
    val old = SQLiteDatabase.openOrCreateDatabase(File(dir, "tracking.db"), null)
    old.execSQL(
      "CREATE TABLE monitored_geofence (geofence_id INTEGER PRIMARY KEY, request_id TEXT NOT NULL UNIQUE, boot_id TEXT NOT NULL, " +
        "state TEXT NOT NULL CHECK (state IN ('adding', 'active', 'removing')), updated_at INTEGER NOT NULL)"
    )
    old.execSQL("INSERT INTO monitored_geofence VALUES (4, 'wisetracker.geofence.4', 'boot-0', 'active', 1)")
    old.close()

    TrackingDatabase(dir).use { db ->
      assertTrue(db.columnNames("monitored_geofence").contains("identifier"))
      assertEquals(listOf(MonitoredGeofence(4, "wisetracker.geofence.4", "", "boot-0", MonitoredState.ACTIVE)), db.load())
    }
    TrackingDatabase(dir).use { db -> assertEquals(1, db.load().size) }
  }

  @Test
  fun registryOperationsRoundTrip() {
    TrackingDatabase(dir).use { db ->
      assertTrue(db.load().isEmpty())
      db.saveAdding(
        listOf(
          MonitoredGeofence(1, "wisetracker.geofence.1", "one", "boot-1", MonitoredState.ACTIVE),
          MonitoredGeofence(2, "wisetracker.geofence.2", "two", "boot-1", MonitoredState.ACTIVE),
        )
      )
      // saveAdding always writes state adding, whatever the row says.
      assertEquals(listOf(MonitoredState.ADDING, MonitoredState.ADDING), db.load().map { it.state })
      db.markActive(listOf(1))
      db.markRemoving(listOf(2))
      assertEquals(
        listOf(
          MonitoredGeofence(1, "wisetracker.geofence.1", "one", "boot-1", MonitoredState.ACTIVE),
          MonitoredGeofence(2, "wisetracker.geofence.2", "two", "boot-1", MonitoredState.REMOVING),
        ),
        db.load(),
      )
      db.saveAdding(listOf(MonitoredGeofence(1, "wisetracker.geofence.1", "one", "boot-2", MonitoredState.ACTIVE)))
      assertEquals(MonitoredGeofence(1, "wisetracker.geofence.1", "one", "boot-2", MonitoredState.ADDING), db.load().first())
      db.delete(listOf(1))
      assertEquals(listOf(2L), db.load().map { it.geofenceId })
      db.markActive(emptyList())
      db.delete(emptyList())
      assertEquals(1, db.load().size)
    }
  }

  // --- Slice 10.2b: transition columns, the commit and the path journal ---

  private val cfg = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)

  private fun rec(uuid: String) =
    LocationRecordInput(
      uuid = uuid, source = InsertSource.GEOFENCE, event = "geofence", occurredAtMs = 1_000, insertedAtMs = 2_000,
      recordJson = "{\"uuid\":\"$uuid\"}", payloadJson = "{\"p\":1}",
    )

  private fun commit(id: Long, state: Int = 1, hits: Int = 0, records: List<LocationRecordInput> = emptyList(), pendingAt: Long? = null, pendingFix: TFix? = null, dwell: Long? = null, since: Long? = 77, clear: Boolean = true) =
    GeofenceTransitionCommit(id, state, since, pendingAt, pendingFix?.let(GeofencePendingJson::write), dwell, hits, clear, records)

  @Test
  fun anOldGeofenceTableGainsTheTransitionColumnsAndKeepsItsRows() {
    dir.mkdirs()
    val old = SQLiteDatabase.openOrCreateDatabase(File(dir, "tracking.db"), null)
    old.execSQL(
      "CREATE TABLE geofence (id INTEGER PRIMARY KEY AUTOINCREMENT, identifier TEXT NOT NULL UNIQUE, latitude REAL NOT NULL, longitude REAL NOT NULL, " +
        "radius REAL NOT NULL, notify_on_entry INTEGER NOT NULL DEFAULT 0, notify_on_exit INTEGER NOT NULL DEFAULT 0, notify_on_dwell INTEGER NOT NULL DEFAULT 0, " +
        "loitering_delay INTEGER NOT NULL DEFAULT 0, extras_json TEXT, vertices_json TEXT, entry_state INTEGER NOT NULL DEFAULT 0, hits INTEGER NOT NULL DEFAULT 0, state_updated_at INTEGER)"
    )
    old.execSQL("INSERT INTO geofence(identifier, latitude, longitude, radius, entry_state) VALUES ('kept', 1, 2, 50, 1)")
    old.close()
    TrackingDatabase(dir).use { db ->
      val cols = db.columnNames("geofence")
      assertTrue(cols.containsAll(listOf("pending_exit_at", "pending_exit_json", "dwell_due_at", "initial_check_pending")))
      assertTrue(db.tableNames().contains("geofence_path"))
      assertEquals(listOf("kept"), db.all().map { it.definition.identifier })
      assertTrue(db.transitionRows(listOf(1)).single().initialCheckPending)
    }
    TrackingDatabase(dir).use { db -> assertEquals(1, db.count()) }
  }

  @Test
  fun aCommitWritesStatePendingDwellHitsAndRecordsTogether() {
    TrackingDatabase(dir).use { db ->
      db.replace(listOf(def("a")))
      val fix = TFix(1.0, 2.0, 3.0, 4_000)
      val r = db.commitTransition(commit(1, state = 2, hits = 2, records = listOf(rec("u1"), rec("u2")), pendingAt = 9_000, pendingFix = fix, dwell = 12_000), cfg, true, 5_000)
      assertEquals(GeofenceCommitResult(true, 2), r)
      val row = db.transitionRows(listOf(1)).single()
      assertEquals(2, row.stored.entryState)
      assertEquals(2, row.stored.hits)
      assertEquals(77L, row.stored.stateUpdatedAt)
      assertEquals(9_000L, row.pendingExitAtMs)
      assertEquals(fix, row.pendingExitFix)
      assertEquals(12_000L, row.dwellDueAtMs)
      assertFalse(row.initialCheckPending)
      assertEquals(listOf("u1", "u2"), db.getLocations().map { it.uuid })
      // A null state time keeps the old one; hits add up.
      db.commitTransition(commit(1, state = 1, hits = 1, since = null, clear = false), cfg, true, 6_000)
      val again = db.transitionRows(listOf(1)).single()
      assertEquals(77L, again.stored.stateUpdatedAt)
      assertEquals(3, again.stored.hits)
      assertNull(again.pendingExitAtMs)
      assertNull(again.pendingExitFix)
      assertNull(again.dwellDueAtMs)
    }
  }

  @Test
  fun aRecordThatFailsRollsBackTheStateChange() {
    TrackingDatabase(dir).use { db ->
      db.replace(listOf(def("a")))
      assertThrows(TrackingDatabaseException::class.java) {
        db.commitTransition(commit(1, hits = 2, records = listOf(rec("dup"), rec("dup"))), cfg, true, 5_000)
      }
      val row = db.transitionRows(listOf(1)).single()
      assertEquals(0, row.stored.entryState)
      assertEquals(0, row.stored.hits)
      assertTrue(row.initialCheckPending)
      assertEquals(0, db.getCount())
    }
  }

  @Test
  fun aMissingRowRollsBackWithNoRecord() {
    TrackingDatabase(dir).use { db ->
      assertEquals(GeofenceCommitResult(false, 0), db.commitTransition(commit(5, hits = 1, records = listOf(rec("u"))), cfg, true, 5_000))
      assertEquals(0, db.getCount())
    }
  }

  @Test
  fun theRecordCapStillPrunesAfterACommit() {
    TrackingDatabase(dir).use { db ->
      db.replace(listOf(def("a")))
      val one = ConfigNormalizer.commit(cfg, mapOf("persistence" to mapOf("maxRecordsToPersist" to 1)), true, ConfigPlatform.ANDROID).current
      db.commitTransition(commit(1, hits = 2, records = listOf(rec("u1"), rec("u2"))), one, true, 5_000)
      assertEquals(listOf("u2"), db.getLocations().map { it.uuid })
    }
  }

  @Test
  fun theActiveRowsAreOnlyPendingOrDwellRows() {
    TrackingDatabase(dir).use { db ->
      db.replace(listOf(def("a"), def("b"), def("c"), def("d")))
      raw(db) {
        it.execSQL("UPDATE geofence SET entry_state = 2, pending_exit_at = 1, pending_exit_json = 'x' WHERE identifier = 'b'")
        it.execSQL("UPDATE geofence SET entry_state = 1, dwell_due_at = 5 WHERE identifier = 'c'")
        it.execSQL("UPDATE geofence SET entry_state = 1 WHERE identifier = 'd'")
      }
      assertEquals(listOf("b", "c"), db.activeTransitionRows().map { it.stored.definition.identifier })
      assertNull(db.transitionRows(listOf(2)).single().pendingExitFix) // bad JSON reads as none
      assertTrue(db.transitionRows(listOf(99)).isEmpty())
    }
  }

  @Test
  fun theJournalKeepsFiveHundredPointsTheWindowAndDropsTheFuture() {
    TrackingDatabase(dir).use { db ->
      val now = 10_000_000L
      for (i in 0 until 520) db.appendPath(TFix(1.0, 2.0, 5.0, now - 600_000 + i), i.toLong(), now)
      assertEquals(500L, raw(db) { it.long("SELECT COUNT(*) FROM geofence_path") })
      assertEquals(now - 600_000 + 20, db.pathPoints().first().timeMs)
      db.appendPath(TFix(1.0, 2.0, 5.0, now - PathEvidence.WINDOW_MS - 1), 0, now)
      db.appendPath(TFix(1.0, 2.0, 5.0, now + 1), 0, now)
      assertEquals(500, db.pathPoints().size)
      assertEquals(now - 600_000 + 519, db.pathPoints().last().timeMs)
      // Later, the old points leave the window.
      db.appendPath(TFix(1.0, 2.0, 5.0, now + PathEvidence.WINDOW_MS), 0, now + PathEvidence.WINDOW_MS)
      assertEquals(1, db.pathPoints().size)
    }
  }

  @Test
  fun resetStatesClearsEveryTransitionColumnAndTheJournalInOneStep() {
    TrackingDatabase(dir).use { db ->
      db.replace(listOf(def("a")))
      db.commitTransition(commit(1, state = 2, hits = 1, pendingAt = 1, pendingFix = TFix(1.0, 2.0, 3.0, 4), dwell = 9), cfg, true, 5)
      db.appendPath(TFix(1.0, 2.0, 3.0, 4), 0, 5)
      db.resetStates()
      val row = db.transitionRows(listOf(1)).single()
      assertEquals(0, row.stored.entryState)
      assertNull(row.pendingExitAtMs)
      assertNull(row.pendingExitFix)
      assertNull(row.dwellDueAtMs)
      assertTrue(row.initialCheckPending)
      assertEquals(1, row.stored.hits)
      assertEquals(77L, row.stored.stateUpdatedAt)
      assertTrue(db.pathPoints().isEmpty())
    }
  }
}
