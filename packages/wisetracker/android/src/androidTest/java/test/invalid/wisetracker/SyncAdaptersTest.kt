package test.invalid.wisetracker

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import wisetracker.core.ConfigNormalizer
import wisetracker.core.ConfigPlatform
import wisetracker.core.InsertLocationResult
import wisetracker.core.InsertSource
import wisetracker.core.LocationRecordInput
import wisetracker.core.NetworkState
import wisetracker.core.SortOrder

/** The Android adapters of slice 8.2b: store, insert hook, transport, network state, config and JSON mapping. */
@RunWith(AndroidJUnit4::class)
class SyncAdaptersTest {
  private lateinit var dir: File
  private val cfg = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)
  private val now = 1_700_000_000_000L

  @Before
  fun setUp() {
    val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    dir = File(ctx.noBackupFilesDir, "wt-sync-test-${UUID.randomUUID()}")
  }

  @After
  fun tearDown() {
    dir.deleteRecursively()
  }

  private fun insert(db: TrackingDatabase, uuid: String, payload: String? = "{\"p\":1}", at: Long = now) =
    db.insertLocation(
      LocationRecordInput(
        uuid = uuid,
        source = InsertSource.TRACKING,
        occurredAtMs = at,
        insertedAtMs = at,
        recordJson = "{\"uuid\":\"$uuid\"}",
        payloadJson = payload,
        renderError = if (payload == null) "bad" else null,
      ),
      enabled = true,
      config = cfg,
      nowMs = at,
    )

  // --- store adapter ---

  @Test
  fun uploadableCountSkipsClaimedRowsAndRowsWithoutPayload() {
    TrackingDatabase(dir).use { db ->
      insert(db, "a"); insert(db, "b"); insert(db, "c"); insert(db, "bad", payload = null)
      assertEquals(3, db.uploadableCount())
      db.claim(limit = 2, order = SortOrder.ASC, sessionId = "s", nowMs = now)
      assertEquals(1, db.uploadableCount())
    }
  }

  @Test
  fun openingTheAdapterFreesRowsClaimedByADeadSession() {
    TrackingDatabase(dir).use { db ->
      insert(db, "a"); insert(db, "b")
      db.claim(limit = null, order = SortOrder.ASC, sessionId = "dead-session", nowMs = now)
      assertEquals(0, db.uploadableCount())
      val store = TrackingDatabaseUploadStore(db, "live-session", { Pair(1, 1000) }, { now })
      assertEquals(2, store.uploadableCount())
      assertEquals(listOf("a", "b"), store.claim(null, SortOrder.ASC, "live-session", now).records.map { it.uuid })
    }
  }

  @Test
  fun openingTheAdapterKeepsRowsClaimedByTheSameSession() {
    TrackingDatabase(dir).use { db ->
      insert(db, "a")
      db.claim(limit = null, order = SortOrder.ASC, sessionId = "live-session", nowMs = now)
      val store = TrackingDatabaseUploadStore(db, "live-session", { Pair(1, 1000) }, { now })
      assertEquals(0, store.uploadableCount())
    }
  }

  @Test
  fun destroyAndUnlockActOnTheClaim() {
    TrackingDatabase(dir).use { db ->
      insert(db, "a"); insert(db, "b")
      val store = TrackingDatabaseUploadStore(db, "s", { Pair(1, 1000) }, { now })
      val first = store.claim(1, SortOrder.ASC, "s", now)
      assertEquals(1, store.destroyClaim(first.claimId))
      val second = store.claim(1, SortOrder.ASC, "s", now)
      assertEquals(listOf("b"), second.records.map { it.uuid })
      assertEquals(1, store.unlockClaim(second.claimId))
      assertEquals(1, store.uploadableCount())
      assertEquals(1, db.getCount())
    }
  }

  @Test
  fun reloadClaimReturnsOnlyTheRowsStillHeldByThatClaimInTheClaimsOrder() {
    TrackingDatabase(dir).use { db ->
      insert(db, "a", at = now); insert(db, "b", at = now + 1); insert(db, "c", at = now + 2); insert(db, "d", at = now + 3)
      val store = TrackingDatabaseUploadStore(db, "s", { Pair(1, 1000) }, { now })
      val first = store.claim(2, SortOrder.ASC, "s", now)
      val second = store.claim(2, SortOrder.DESC, "s", now)
      assertEquals(listOf("a", "b"), first.records.map { it.uuid })
      assertEquals(listOf("d", "c"), second.records.map { it.uuid })
      db.destroyLocation("a")
      val firstAgain = store.reloadClaim(first.claimId)
      assertEquals(first.claimId, firstAgain.claimId)
      assertEquals(listOf("b"), firstAgain.records.map { it.uuid })
      assertEquals(listOf("d", "c"), store.reloadClaim(second.claimId).records.map { it.uuid })
      assertEquals(first.records[1].payloadJson, firstAgain.records.single().payloadJson)
    }
  }

  @Test
  fun anEmptyOrClosedClaimLeavesNoRememberedOrder() {
    TrackingDatabase(dir).use { db ->
      insert(db, "a"); insert(db, "b")
      val store = TrackingDatabaseUploadStore(db, "s", { Pair(1, 1000) }, { now })
      val first = store.claim(1, SortOrder.ASC, "s", now)
      val second = store.claim(1, SortOrder.DESC, "s", now)
      assertEquals(2, store.rememberedClaimCount)
      store.destroyClaim(first.claimId)
      store.unlockClaim(second.claimId)
      assertEquals(0, store.rememberedClaimCount)
      store.claim(5, SortOrder.ASC, "s", now)
      val empty = store.claim(5, SortOrder.ASC, "s", now)
      assertEquals(emptyList<String>(), empty.records.map { it.uuid })
      assertEquals(1, store.rememberedClaimCount)
    }
  }

  @Test
  fun reloadClaimOfAnUnlockedOrDestroyedClaimIsEmpty() {
    TrackingDatabase(dir).use { db ->
      insert(db, "a"); insert(db, "b")
      val store = TrackingDatabaseUploadStore(db, "s", { Pair(1, 1000) }, { now })
      val first = store.claim(1, SortOrder.ASC, "s", now)
      val second = store.claim(1, SortOrder.ASC, "s", now)
      store.unlockClaim(first.claimId)
      store.destroyClaim(second.claimId)
      assertEquals(emptyList<String>(), store.reloadClaim(first.claimId).records.map { it.uuid })
      assertEquals(emptyList<String>(), store.reloadClaim(second.claimId).records.map { it.uuid })
      assertEquals(emptyList<String>(), store.reloadClaim("never-issued").records.map { it.uuid })
    }
  }

  @Test
  fun pruneUsesTheCurrentRetentionSettings() {
    TrackingDatabase(dir).use { db ->
      insert(db, "a"); insert(db, "b"); insert(db, "c")
      val store = TrackingDatabaseUploadStore(db, "s", { Pair(1, 1) }, { now })
      store.prune()
      assertEquals(1, db.getCount())
    }
  }

  // --- insert hook ---

  @Test
  fun hookFiresOncePerInsertedRowAndNotForSkippedOnes() {
    TrackingDatabase(dir).use { db ->
      val fired = AtomicInteger()
      val store = SyncTriggeringStore(db) { fired.incrementAndGet() }
      val input = { uuid: String, persist: Boolean? ->
        LocationRecordInput(uuid = uuid, source = InsertSource.TRACKING, occurredAtMs = now, insertedAtMs = now,
          recordJson = "{}", payloadJson = "{}", requestedPersist = persist)
      }
      assertTrue(store.insertLocation(input("a", null), true, cfg, now) is InsertLocationResult.Inserted)
      assertEquals(1, fired.get())
      assertTrue(store.insertLocationWithOdometerState(input("b", null), "{\"o\":1}", true, cfg, now) is InsertLocationResult.Inserted)
      assertEquals(2, fired.get())
      assertEquals("{\"o\":1}", db.loadOdometerState()?.stateJson)
      assertEquals("{\"o\":1}", store.loadOdometerState()?.stateJson)
      val skipped = store.insertLocation(input("c", null).copy(sample = true), true, cfg, now)
      assertEquals(InsertLocationResult.Skipped, skipped)
      assertEquals(2, fired.get())
    }
  }

  // --- network state ---

  @Test
  fun networkMappingNeedsInternetAndValidation() {
    assertEquals(NetworkState(false, false), ConnectivityNetworkState.map(null))
    assertEquals(NetworkState(false, false), ConnectivityNetworkState.map(CapabilityFlags(internet = true, validated = false, wifi = true)))
    assertEquals(NetworkState(false, false), ConnectivityNetworkState.map(CapabilityFlags(internet = false, validated = true, wifi = true)))
    assertEquals(NetworkState(true, true), ConnectivityNetworkState.map(CapabilityFlags(internet = true, validated = true, wifi = true)))
    assertEquals(NetworkState(true, false), ConnectivityNetworkState.map(CapabilityFlags(internet = true, validated = true, wifi = false)))
  }

  @Test
  fun restoreFiresOnlyWhenConnectivityComesBack() {
    val d = RestoreDetector(initiallyConnected = true)
    assertFalse(d.update(true))
    assertFalse(d.update(false))
    assertTrue(d.update(true))
    assertFalse(d.update(true))
    val offlineStart = RestoreDetector(initiallyConnected = false)
    assertTrue(offlineStart.update(true))
  }

  @Test
  fun restoreFiresWhenWifiBecomesAvailableWhileAlreadyConnected() {
    val d = RestoreDetector(initiallyConnected = true, initiallyWifi = false)
    assertTrue("cellular to Wi-Fi", d.update(true, wifi = true))
    assertFalse("Wi-Fi stays", d.update(true, wifi = true))
    assertFalse("Wi-Fi to cellular", d.update(true, wifi = false))
    assertTrue("cellular to Wi-Fi again", d.update(true, wifi = true))
    assertFalse(d.update(false, wifi = false))
    assertTrue("back online on Wi-Fi counts once", d.update(true, wifi = true))
    val start = RestoreDetector(initiallyConnected = true, initiallyWifi = true)
    assertFalse("process started on Wi-Fi", start.update(true, wifi = true))
  }

  @Test
  fun bootTriggerFiresAfterASuccessfulRestoreOnly() {
    val fired = mutableListOf<wisetracker.core.SyncTrigger>()
    AndroidSync.requestAfterRestore(null) { fired.add(it) }
    AndroidSync.requestAfterRestore(IllegalStateException("x")) { fired.add(it) }
    assertEquals(listOf(wisetracker.core.SyncTrigger.BOOT), fired)
  }

  // --- config and json mapping ---

  @Test
  fun httpConfigReaderMapsTheHttpAndPersistenceKeys() {
    val c =
      ConfigNormalizer.commit(
        current = cfg,
        incoming = mapOf(
          "http" to mapOf(
            "url" to "https://example.test/x?q=1", "method" to "PUT", "autoSync" to false, "autoSyncThreshold" to 7,
            "batchSync" to true, "maxBatchSize" to 10, "timeout" to 5000, "headers" to mapOf("X-A" to "1"),
            "params" to mapOf("k" to "v"), "httpRootProperty" to "rows", "disableAutoSyncOnCellular" to true,
          ),
          "persistence" to mapOf("locationsOrderDirection" to "DESC"),
        ),
        reset = true,
        platform = ConfigPlatform.ANDROID,
      ).current
    val h = HttpSyncConfigReader.from(c)
    assertEquals("https://example.test/x?q=1", h.url)
    assertEquals("PUT", h.method)
    assertFalse(h.autoSync)
    assertEquals(7, h.autoSyncThreshold)
    assertTrue(h.batchSync)
    assertEquals(10, h.maxBatchSize)
    assertEquals(5000, h.timeoutMs)
    assertEquals(mapOf<String, Any?>("X-A" to "1"), h.headers)
    assertEquals(mapOf<String, Any?>("k" to "v"), h.params)
    assertEquals("rows", h.rootProperty)
    assertTrue(h.disableAutoSyncOnCellular)
    assertEquals(SortOrder.DESC, h.order)
  }

  @Test
  fun httpConfigReaderDefaultsMatchTheCoreDefaults() {
    val h = HttpSyncConfigReader.from(cfg)
    assertEquals("", h.url)
    assertEquals("POST", h.method)
    assertTrue(h.autoSync)
    assertEquals(60000, h.timeoutMs)
    assertEquals(SortOrder.ASC, h.order)
  }

  @Test
  fun recordJsonParsesObjectsInOrderWithNestedValues() {
    val rows = RecordJson.parseAll(listOf("{\"a\":1,\"b\":{\"c\":[1,2.5,\"x\",null,true]}}", "{\"z\":\"y\"}"))
    assertEquals(2, rows.size)
    assertEquals(1, rows[0]["a"])
    @Suppress("UNCHECKED_CAST")
    val b = rows[0]["b"] as Map<String, Any?>
    assertEquals(listOf<Any?>(1, 2.5, "x", null, true), b["c"])
    assertEquals(mapOf<String, Any?>("z" to "y"), rows[1])
  }

  @Test
  fun logHostShowsOnlyTheHost() {
    assertEquals("example.test", SyncDiag.host("https://user:pw@Example.test:8443/p?token=abc"))
    assertEquals("none", SyncDiag.host("not a url"))
  }

  // --- transport ---

  private class Server(private val respond: (Socket, ByteArray) -> Unit) : AutoCloseable {
    val socket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    val requests = CopyOnWriteArrayList<String>()
    val connections = AtomicInteger()
    val url get() = "http://127.0.0.1:${socket.localPort}/path"

    init {
      Thread {
        try {
          while (true) {
            val s = socket.accept()
            connections.incrementAndGet()
            Thread { try { handle(s) } catch (_: Exception) { } }.apply { isDaemon = true }.start()
          }
        } catch (_: Exception) { }
      }.apply { isDaemon = true }.start()
    }

    private fun handle(s: Socket) {
      val input = s.getInputStream()
      val head = ByteArrayOutputStream()
      var last4 = 0
      while (true) {
        val b = input.read()
        if (b < 0) break
        head.write(b)
        last4 = (last4 shl 8) or b
        if (last4 == 0x0d0a0d0a) break
      }
      val text = head.toString("UTF-8")
      val len = Regex("(?i)content-length: (\\d+)").find(text)?.groupValues?.get(1)?.toInt() ?: 0
      val body = ByteArray(len)
      var read = 0
      while (read < len) { val n = input.read(body, read, len - read); if (n < 0) break; read += n }
      requests.add(text + String(body, Charsets.UTF_8))
      respond(s, body)
    }

    override fun close() = socket.close()
  }

  private fun reply(s: Socket, status: String, headers: String = "", body: String = "") {
    val bytes = body.toByteArray()
    s.getOutputStream().apply {
      write("HTTP/1.1 $status\r\n${headers}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
      write(bytes)
      flush()
    }
    s.close()
  }

  @Test
  fun transportSendsMethodHeadersAndBodyAndReadsTheReply() {
    Server { s, _ -> reply(s, "200 OK", body = "ok") }.use { server ->
      val r = HttpUrlConnectionTransport().send("POST", server.url, mapOf("X-Test" to "abc"), "{\"k\":1}", 5000)
      assertEquals(200, r.status)
      assertEquals("ok", r.body)
      val req = server.requests.single()
      assertTrue(req.startsWith("POST /path "))
      assertTrue(req.contains("X-Test: abc"))
      assertTrue(req.endsWith("{\"k\":1}"))
    }
  }

  @Test
  fun transportReadsTheBodyOfAnErrorStatus() {
    Server { s, _ -> reply(s, "500 Internal Server Error", body = "boom") }.use { server ->
      val r = HttpUrlConnectionTransport().send("POST", server.url, emptyMap(), "{}", 5000)
      assertEquals(500, r.status)
      assertEquals("boom", r.body)
    }
  }

  @Test
  fun transportReturnsAnEmptyBodyFor204() {
    Server { s, _ -> reply(s, "204 No Content") }.use { server ->
      val r = HttpUrlConnectionTransport().send("POST", server.url, emptyMap(), "{}", 5000)
      assertEquals(204, r.status)
      assertEquals("", r.body)
    }
  }

  @Test
  fun transportDoesNotFollowARedirectAndReturnsItsLocation() {
    Server { s, _ -> reply(s, "307 Temporary Redirect", headers = "Location: /other\r\n") }.use { server ->
      val r = HttpUrlConnectionTransport().send("POST", server.url, emptyMap(), "{}", 5000)
      assertEquals(307, r.status)
      assertEquals("/other", r.locationHeader)
      assertEquals(1, server.connections.get())
    }
  }

  @Test
  fun transportCapsTheBodyAt64KiB() {
    Server { s, _ -> reply(s, "200 OK", body = "a".repeat(100_000)) }.use { server ->
      val r = HttpUrlConnectionTransport().send("POST", server.url, emptyMap(), "{}", 5000)
      assertEquals(200, r.status)
      assertEquals(64 * 1024, r.body.length)
    }
  }

  @Test
  fun transportReportsStatusZeroWhenNothingListens() {
    val port = ServerSocket(0).use { it.localPort }
    val r = HttpUrlConnectionTransport().send("POST", "http://127.0.0.1:$port/", emptyMap(), "{}", 2000)
    assertEquals(0, r.status)
    assertNull(r.locationHeader)
  }

  @Test
  fun transportReportsStatusZeroWhenTheServerHangsUpWithoutAnswer() {
    Server { s, _ -> s.close() }.use { server ->
      assertEquals(0, HttpUrlConnectionTransport().send("POST", server.url, emptyMap(), "{}", 3000).status)
    }
  }

  @Test
  fun transportReportsStatusZeroOnReadTimeout() {
    Server { _, _ -> Thread.sleep(5000) }.use { server ->
      val t0 = System.nanoTime()
      assertEquals(0, HttpUrlConnectionTransport().send("POST", server.url, emptyMap(), "{}", 400).status)
      assertTrue((System.nanoTime() - t0) / 1_000_000 < 4000)
    }
  }

  @Test
  fun transportEndsATricklingServerAtTheOverallDeadlineWithStatusZero() {
    Server { s, _ ->
      val out = s.getOutputStream()
      out.write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n".toByteArray())
      out.flush()
      repeat(60) { out.write('a'.code); out.flush(); Thread.sleep(100) }
    }.use { server ->
      val t0 = System.nanoTime()
      val r = HttpUrlConnectionTransport().send("POST", server.url, emptyMap(), "{}", 800)
      assertEquals(0, r.status)
      assertTrue("took ms=" + (System.nanoTime() - t0) / 1_000_000, (System.nanoTime() - t0) / 1_000_000 < 3000)
    }
  }

  @Test
  fun transportReportsStatusZeroForAMalformedUrl() {
    assertEquals(0, HttpUrlConnectionTransport().send("POST", "not a url", emptyMap(), "{}", 1000).status)
    assertEquals(0, HttpUrlConnectionTransport().send("POST", "ftp://example.test/", emptyMap(), "{}", 1000).status)
  }

  @Test
  fun transportThrowsWhenTheThreadIsInterrupted() {
    Server { s, _ -> reply(s, "200 OK") }.use { server ->
      Thread.currentThread().interrupt()
      try {
        HttpUrlConnectionTransport().send("POST", server.url, emptyMap(), "{}", 1000)
        fail("expected InterruptedException")
      } catch (_: InterruptedException) {
      } finally {
        Thread.interrupted()
      }
    }
  }

  @Test
  fun cancelFromAnotherThreadEndsASendInFlightWithAnException() {
    Server { _, _ -> Thread.sleep(8000) }.use { server ->
      val transport = HttpUrlConnectionTransport()
      Thread { Thread.sleep(300); transport.cancel() }.start()
      val t0 = System.nanoTime()
      try {
        transport.send("POST", server.url, emptyMap(), "{}", 7000)
        fail("expected CancellationException")
      } catch (_: CancellationException) {
      }
      assertTrue((System.nanoTime() - t0) / 1_000_000 < 5000)
    }
  }
}
