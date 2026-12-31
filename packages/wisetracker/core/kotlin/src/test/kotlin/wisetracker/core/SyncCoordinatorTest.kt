package wisetracker.core

import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val URL0 = "https://api.example.com/v1/locations"

/** In-memory upload queue with the claim, destroy and unlock rules of TrackingDatabase. */
private class SyncFakeStore(private val log: MutableList<String>) : UploadStorePort {
  class Row(val id: Long, var claimId: String? = null)

  val rows = CopyOnWriteArrayList<Row>()
  val claimLimits = CopyOnWriteArrayList<Int?>()
  val claimSessions = CopyOnWriteArrayList<String>()
  val claimTimes = CopyOnWriteArrayList<Long>()
  val pruneCalls = AtomicInteger()
  @Volatile var claimFailure: Throwable? = null
  @Volatile var payload: (Long) -> String = { "{\"id\":$it}" }
  private var nextClaim = 0

  fun seed(count: Int) {
    val start = (rows.maxOfOrNull { it.id } ?: 0L) + 1
    for (i in 0 until count) rows.add(Row(start + i))
  }

  val openClaimRows: Int get() = rows.count { it.claimId != null }
  val ids: List<Long> get() = rows.map { it.id }

  @Synchronized
  override fun claim(limit: Int?, order: SortOrder, sessionId: String, nowMs: Long): UploadClaim {
    log.add("claim")
    claimFailure?.let {
      claimFailure = null
      throw it
    }
    claimLimits.add(limit)
    claimSessions.add(sessionId)
    claimTimes.add(nowMs)
    val free = rows.filter { it.claimId == null }.sortedBy { it.id }.let { if (order == SortOrder.DESC) it.reversed() else it }
    val picked = if (limit == null) free else free.take(limit)
    val claimId = "claim-${++nextClaim}"
    picked.forEach { it.claimId = claimId }
    return UploadClaim(
      claimId,
      sessionId,
      picked.map { ClaimedLocation(it.id, "u${it.id}", "{\"rec\":${it.id}}", payload(it.id)) },
    )
  }

  @Synchronized
  override fun destroyClaim(claimId: String): Int {
    log.add("destroy")
    val gone = rows.filter { it.claimId == claimId }
    rows.removeAll(gone.toSet())
    return gone.size
  }

  @Synchronized
  override fun unlockClaim(claimId: String): Int {
    log.add("unlock")
    val locked = rows.filter { it.claimId == claimId }
    locked.forEach { it.claimId = null }
    return locked.size
  }

  @Synchronized
  override fun reloadClaim(claimId: String): UploadClaim =
    UploadClaim(
      claimId,
      "session",
      rows.filter { it.claimId == claimId }.sortedBy { it.id }.map { ClaimedLocation(it.id, "u${it.id}", "{\"rec\":${it.id}}", payload(it.id)) },
    )

  @Synchronized override fun uploadableCount(): Int = rows.count { it.claimId == null }

  override fun prune() {
    log.add("prune")
    pruneCalls.incrementAndGet()
  }
}

private class SyncSent(val method: String, val url: String, val headers: Map<String, String>, val body: String, val timeoutMs: Int)

private class SyncFakeTransport(private val log: MutableList<String>) : HttpTransportPort {
  val requests = CopyOnWriteArrayList<SyncSent>()
  private val script = java.util.concurrent.ConcurrentLinkedQueue<Any>()
  @Volatile var handler: ((SyncSent) -> HttpResponse)? = null
  val inFlight = AtomicInteger()
  val maxInFlight = AtomicInteger()

  /** The next responses, in order: an HttpResponse is returned, a Throwable is thrown. After them: 200. */
  fun script(vararg items: Any) {
    items.forEach { script.add(it) }
  }

  override fun send(method: String, url: String, headers: Map<String, String>, body: String, timeoutMs: Int): HttpResponse {
    val sent = SyncSent(method, url, headers, body, timeoutMs)
    requests.add(sent)
    log.add("send")
    val now = inFlight.incrementAndGet()
    maxInFlight.accumulateAndGet(now) { a, b -> maxOf(a, b) }
    try {
      handler?.let { return it(sent) }
      val item = script.poll() ?: return HttpResponse(200)
      if (item is Throwable) throw item
      return item as HttpResponse
    } finally {
      inFlight.decrementAndGet()
    }
  }
}

private class SyncFakeNetwork(@Volatile var current: NetworkState = NetworkState(connected = true, onWifi = true)) : NetworkStatePort {
  override fun state(): NetworkState = current
}

private class SyncFakeEvents(private val log: MutableList<String>) : HttpEventSink {
  val list = CopyOnWriteArrayList<HttpEvent>()

  override fun http(event: HttpEvent) {
    list.add(event)
    log.add("event:${event.status}:${event.success}")
  }
}

private class SyncFakeRpc(private val log: MutableList<String>, private val store: SyncFakeStore) : RpcSink {
  class Call(val status: Int, val body: String, val lockedRowsAtCall: Int)

  val calls = CopyOnWriteArrayList<Call>()
  @Volatile var onCall: (() -> Unit)? = null

  override fun responseBody(status: Int, body: String) {
    calls.add(Call(status, body, store.openClaimRows))
    log.add("rpc:$status")
    onCall?.invoke()
  }
}

/** A JVM Error, which no catch of Exception stops. */
private class SyncFatal : Error("fatal")

private class SyncHarness(diag: DiagSink? = null, executor: SyncExecutor = SyncExecutor { it.run() }) {
  val log = CopyOnWriteArrayList<String>()
  val store = SyncFakeStore(log)
  val transport = SyncFakeTransport(log)
  val network = SyncFakeNetwork()
  val events = SyncFakeEvents(log)
  val rpc = SyncFakeRpc(log, store)
  @Volatile var config = HttpSyncConfig(url = URL0)
  @Volatile var configFailure: RuntimeException? = null
  @Volatile var now = 5_000L
  val coordinator = SyncCoordinator(store, transport, network, events, rpc, { now }, executor, { configFailure?.let { throw it }; config }, sessionId = "session-1", diag = diag)

  fun auto(trigger: SyncTrigger = SyncTrigger.NEW_RECORD) = coordinator.requestAutoSync(trigger)

  fun manual(): SyncResult {
    var result: SyncResult? = null
    coordinator.sync { result = it }
    return assertNotNull(result, "sync() did not complete")
  }
}

class SyncCoordinatorTest {
  private fun harness(rows: Int, config: HttpSyncConfig? = null): SyncHarness =
    SyncHarness().also {
      it.store.seed(rows)
      if (config != null) it.config = config
    }

  @Test
  fun a200ResponseDestroysTheClaimAndEmitsOneSuccessEventWithTheResponseText() {
    val h = harness(1)
    h.transport.script(HttpResponse(200, body = "ok"))
    h.auto()
    assertEquals(emptyList(), h.store.ids)
    assertEquals(listOf(HttpEvent(true, 200, "ok")), h.events.list.toList())
  }

  @Test
  fun aSyncAttemptAndItsResultAreLoggedWithStatusAndCountButNoUrlOrHeader() {
    val store = MemoryLogStore()
    val logger = installTestLogger(store, "Info")
    try {
      val h = harness(1, HttpSyncConfig(url = URL0, headers = mapOf("X-Key" to "secret-header-value")))
      h.transport.script(HttpResponse(500, body = "boom"))
      h.auto()
      logger.flush()
      assertEquals(listOf("sync attempt count=1", "sync result status=500 count=1 ok=false"), store.lines)

      val h2 = harness(1)
      h2.transport.script(HttpResponse(200))
      h2.auto()
      logger.flush()
      assertEquals(listOf("sync attempt count=1", "sync result status=200 count=1 ok=true"), store.lines.takeLast(2))
    } finally {
      uninstallTestLogger()
    }
  }

  @Test
  fun aTransportFailureIsLoggedAsAStatusZeroResultWithoutTheExceptionText() {
    val store = MemoryLogStore()
    val logger = installTestLogger(store, "Info")
    try {
      val h = harness(1)
      h.transport.script(java.io.IOException("failed at https://x.example/v1?token=TOKENSECRET"))
      h.auto()
      logger.flush()
      assertEquals(listOf("sync attempt count=1", "sync result status=0 count=1 ok=false error=transport"), store.lines)
    } finally {
      uninstallTestLogger()
    }
  }

  @Test
  fun a201And204ResponsesAlsoDestroyTheClaim() {
    for (status in listOf(201, 204)) {
      val h = harness(1)
      h.transport.script(HttpResponse(status))
      h.auto()
      assertEquals(emptyList(), h.store.ids, "status $status")
      assertEquals(listOf(HttpEvent(true, status, "")), h.events.list.toList(), "status $status")
    }
  }

  @Test
  fun anotherTwoXxResponseUnlocksTheRowsEmitsAFailureAndHalts() {
    val h = harness(2)
    h.transport.script(HttpResponse(202, body = "accepted"))
    h.auto()
    assertEquals(listOf(1L, 2L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(1, h.transport.requests.size)
    assertEquals(listOf(HttpEvent(false, 202, "accepted")), h.events.list.toList())
  }

  @Test
  fun a301A302AndA303ResponseAreNeverFollowedAndUnlockTheRows() {
    for (status in listOf(301, 302, 303)) {
      val h = harness(1)
      h.transport.script(HttpResponse(status, locationHeader = "https://api.example.com/v1/locations"))
      h.auto()
      assertEquals(1, h.transport.requests.size, "status $status")
      assertEquals(listOf(1L), h.store.ids, "status $status")
      assertEquals(0, h.store.openClaimRows, "status $status")
      assertEquals(listOf(HttpEvent(false, status, "")), h.events.list.toList(), "status $status")
    }
  }

  @Test
  fun a302ToAPageThatReturns200DeletesNothing() {
    val h = harness(2)
    h.transport.handler = { s ->
      if (s.url == URL0) HttpResponse(302, locationHeader = "https://api.example.com/thanks") else HttpResponse(200)
    }
    h.auto()
    assertEquals(1, h.transport.requests.size)
    assertEquals(listOf(1L, 2L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(HttpEvent(false, 302, "")), h.events.list.toList())
  }

  @Test
  fun a307ToTheSameHostIsResentWithTheSameMethodBodyAndHeaders() {
    val h = harness(1, HttpSyncConfig(url = URL0, method = "PUT", headers = mapOf("X-Key" to "v")))
    h.transport.script(HttpResponse(307, locationHeader = "/v2/locations"), HttpResponse(200))
    h.auto()
    val (first, second) = h.transport.requests.toList()
    assertEquals("https://api.example.com/v2/locations", second.url)
    assertEquals(first.method, second.method)
    assertEquals("PUT", second.method)
    assertEquals(first.body, second.body)
    assertEquals(first.headers, second.headers)
    assertEquals(emptyList(), h.store.ids)
    assertEquals(listOf(HttpEvent(true, 200, "")), h.events.list.toList())
  }

  @Test
  fun a308ToTheSameHostIsResentWithTheSameMethodAndBody() {
    val h = harness(1)
    h.transport.script(HttpResponse(308, locationHeader = "https://api.example.com:8443/v2"), HttpResponse(204))
    h.auto()
    val (first, second) = h.transport.requests.toList()
    assertEquals("https://api.example.com:8443/v2", second.url)
    assertEquals(first.method, second.method)
    assertEquals(first.body, second.body)
    assertEquals(emptyList(), h.store.ids)
    assertEquals(listOf(HttpEvent(true, 204, "")), h.events.list.toList())
  }

  @Test
  fun a307ToAnotherHostFailsWithThe307StatusAndUnlocksTheRows() {
    val h = harness(1)
    h.transport.script(HttpResponse(307, locationHeader = "https://evil.example.net/v1/locations"))
    h.auto()
    assertEquals(1, h.transport.requests.size)
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(HttpEvent(false, 307, "")), h.events.list.toList())
  }

  @Test
  fun a308FromHttpsToHttpFails() {
    val h = harness(1)
    h.transport.script(HttpResponse(308, locationHeader = "http://api.example.com/v1/locations"))
    h.auto()
    assertEquals(1, h.transport.requests.size)
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(listOf(HttpEvent(false, 308, "")), h.events.list.toList())
  }

  @Test
  fun the21stRedirectFailsAfter21Requests() {
    val h = harness(1)
    h.transport.handler = { HttpResponse(307, locationHeader = "/hop") }
    h.auto()
    assertEquals(21, h.transport.requests.size)
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(HttpEvent(false, 307, "")), h.events.list.toList())
  }

  @Test
  fun twentyRedirectsFollowedThen200Succeeds() {
    val h = harness(1)
    h.transport.handler = { _ -> if (h.transport.requests.size <= 20) HttpResponse(307, locationHeader = "/hop") else HttpResponse(200) }
    h.auto()
    assertEquals(21, h.transport.requests.size)
    assertEquals(emptyList(), h.store.ids)
    assertEquals(listOf(HttpEvent(true, 200, "")), h.events.list.toList())
  }

  @Test
  fun a401ResponseFailsUnlocksAndStillHandsItsBodyToTheRpcSink() {
    val h = harness(1)
    h.transport.script(HttpResponse(401, body = "commands"))
    h.auto()
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(HttpEvent(false, 401, "commands")), h.events.list.toList())
    assertEquals(listOf(401 to "commands"), h.rpc.calls.map { it.status to it.body })
  }

  @Test
  fun a500ResponseUnlocksTheRowsEmitsAFailureAndSendsNothingMore() {
    val h = harness(3)
    h.transport.script(HttpResponse(500, body = "oops"))
    h.auto()
    assertEquals(1, h.transport.requests.size)
    assertEquals(listOf(1L, 2L, 3L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(HttpEvent(false, 500, "oops")), h.events.list.toList())
  }

  @Test
  fun aStatus0NetworkFailureIsAFailureWithNoRpcCall() {
    val h = harness(1)
    h.transport.script(HttpResponse(0))
    h.auto()
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(HttpEvent(false, 0, "")), h.events.list.toList())
    assertTrue(h.rpc.calls.isEmpty())
  }

  @Test
  fun aTransportExceptionUnlocksEmitsAStatus0FailureAndTheNextTriggerStillWorks() {
    val h = harness(1)
    h.transport.script(IllegalStateException("boom"))
    h.auto()
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(HttpEvent(false, 0, "")), h.events.list.toList())
    h.auto()
    assertEquals(emptyList(), h.store.ids)
    assertEquals(2, h.events.list.size)
  }

  @Test
  fun cancellationDuringARequestUnlocksTheRowsEmitsNoEventAndTheNextTriggerStillWorks() {
    val h = harness(1)
    h.transport.script(CancellationException("expired"))
    h.auto()
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertTrue(h.events.list.isEmpty())
    assertTrue(h.rpc.calls.isEmpty())
    h.auto()
    assertEquals(emptyList(), h.store.ids)
    assertEquals(listOf(HttpEvent(true, 200, "")), h.events.list.toList())
  }

  @Test
  fun anInterruptUnlocksTheRowsEmitsNoEventAndKeepsTheThreadInterrupted() {
    val h = harness(1)
    h.transport.script(InterruptedException("stop"))
    val stillInterrupted = AtomicBoolean(false)
    val worker =
      Thread {
        h.auto()
        stillInterrupted.set(Thread.currentThread().isInterrupted)
      }
    worker.start()
    worker.join(5_000)
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertTrue(h.events.list.isEmpty())
    assertTrue(stillInterrupted.get())
  }

  @Test
  fun aFailureInTheStoreWhileClaimingHaltsWithoutAnEventAndTheNextTriggerStillWorks() {
    val h = harness(1)
    h.store.claimFailure = IllegalStateException("db locked")
    h.auto()
    assertTrue(h.transport.requests.isEmpty())
    assertTrue(h.events.list.isEmpty())
    h.auto()
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun aBatchFailureLeavesTheLaterRecordsAndTheNextRunStartsWithRecord51() {
    val h = harness(120, HttpSyncConfig(url = URL0, batchSync = true, maxBatchSize = 50))
    h.transport.script(HttpResponse(200), HttpResponse(500))
    h.auto()
    assertEquals(listOf<Int?>(50, 50), h.store.claimLimits.toList())
    assertEquals(2, h.transport.requests.size)
    assertTrue(h.transport.requests[0].body.startsWith("{\"location\":[{\"id\":1},{\"id\":2},"), h.transport.requests[0].body)
    assertTrue(h.transport.requests[1].body.startsWith("{\"location\":[{\"id\":51},{\"id\":52},"), h.transport.requests[1].body)
    assertEquals((51L..120L).toList(), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(HttpEvent(true, 200, ""), HttpEvent(false, 500, "")), h.events.list.toList())
    h.auto()
    assertTrue(h.transport.requests[2].body.startsWith("{\"location\":[{\"id\":51},{\"id\":52},"), h.transport.requests[2].body)
    assertEquals(4, h.transport.requests.size)
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun withoutBatchSyncEveryRequestCarriesOneRecord() {
    val h = harness(3)
    h.auto()
    assertEquals(listOf<Int?>(1, 1, 1, 1), h.store.claimLimits.toList())
    assertEquals(
      listOf("{\"location\":{\"id\":1}}", "{\"location\":{\"id\":2}}", "{\"location\":{\"id\":3}}"),
      h.transport.requests.map { it.body },
    )
  }

  @Test
  fun batchSyncWithNoMaximumSendsTheWholeQueueInOneRequest() {
    val h = harness(3, HttpSyncConfig(url = URL0, batchSync = true, maxBatchSize = -1))
    h.auto()
    assertEquals(listOf<Int?>(null, null), h.store.claimLimits.toList())
    assertEquals("{\"location\":[{\"id\":1},{\"id\":2},{\"id\":3}]}", h.transport.requests.single().body)
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun rowsAreClaimedInTheConfiguredDirection() {
    val h = harness(3, HttpSyncConfig(url = URL0, order = SortOrder.DESC))
    h.auto()
    assertEquals(
      listOf("{\"location\":{\"id\":3}}", "{\"location\":{\"id\":2}}", "{\"location\":{\"id\":1}}"),
      h.transport.requests.map { it.body },
    )
  }

  @Test
  fun theRequestCarriesTheBuiltBodyTheMergedHeadersTheMethodTheUrlAndTheTimeout() {
    val h =
      harness(
        2,
        HttpSyncConfig(
          url = URL0,
          method = "PUT",
          batchSync = true,
          rootProperty = "data",
          params = mapOf("p" to "q"),
          headers = mapOf("X-Key" to "v", "content-type" to "text/plain", "Bad" to 5),
          timeoutMs = 1234,
        ),
      )
    h.auto()
    val sent = h.transport.requests.single()
    assertEquals("PUT", sent.method)
    assertEquals(URL0, sent.url)
    assertEquals(1234, sent.timeoutMs)
    assertEquals(mapOf("X-Key" to "v", "Content-Type" to "application/json"), sent.headers)
    assertEquals(mapOf("data" to listOf(mapOf("id" to 1.0), mapOf("id" to 2.0)), "p" to "q"), Json.parse(sent.body))
  }

  @Test
  fun aTimeoutOfZeroOrLessUsesThe60SecondDefault() {
    for (timeout in listOf(0, -5)) {
      val h = harness(1, HttpSyncConfig(url = URL0, timeoutMs = timeout))
      h.auto()
      assertEquals(60_000, h.transport.requests.single().timeoutMs, "timeout $timeout")
    }
  }

  @Test
  fun aBodyBuildErrorUnlocksEmitsAStatus0FailureAndSendsNothing() {
    val h = harness(2, HttpSyncConfig(url = URL0, batchSync = true, rootProperty = ".", params = mapOf("p" to "q")))
    h.auto()
    assertTrue(h.transport.requests.isEmpty())
    assertEquals(listOf(1L, 2L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(HttpEvent(false, 0, "")), h.events.list.toList())
    assertTrue(h.rpc.calls.isEmpty())
  }

  @Test
  fun theHttpConfigIsSnapshotAgainBeforeEachRequest() {
    val h = harness(2)
    h.transport.handler = { _ ->
      if (h.transport.requests.size == 1) h.config = h.config.copy(url = "https://other.example.org/in", timeoutMs = 7000)
      HttpResponse(200)
    }
    h.auto()
    assertEquals(listOf(URL0, "https://other.example.org/in"), h.transport.requests.map { it.url })
    assertEquals(listOf(60_000, 7000), h.transport.requests.map { it.timeoutMs })
  }

  @Test
  fun aClaimCarriesTheSessionIdAndTheClockTime() {
    val h = harness(1)
    h.now = 987_654L
    h.auto()
    assertEquals("session-1", h.store.claimSessions.first())
    assertEquals(987_654L, h.store.claimTimes.first())
  }

  @Test
  fun everyDrainPrunesBeforeItsFirstClaim() {
    val h = harness(1)
    h.auto()
    assertEquals(listOf("prune", "claim", "send"), h.log.take(3))
  }

  @Test
  fun responseTextIsCappedAt64KiBForTheEventButTheRpcSinkGetsTheWholeBody() {
    val h = harness(1)
    val body = "a".repeat(70_000)
    h.transport.script(HttpResponse(500, body = body))
    h.auto()
    assertEquals(65_536, h.events.list.single().responseText.length)
    assertEquals(70_000, h.rpc.calls.single().body.length)
  }

  @Test
  fun responseTextNeverCutsAMultiByteCharacterInHalf() {
    val h = harness(1)
    h.transport.script(HttpResponse(500, body = "€".repeat(30_000)))
    h.auto()
    assertEquals(21_845, h.events.list.single().responseText.length)
    val h2 = harness(1)
    h2.transport.script(HttpResponse(500, body = "é".repeat(40_000)))
    h2.auto()
    assertEquals(32_768, h2.events.list.single().responseText.length)
  }

  @Test
  fun aSuccessDestroysTheClaimBeforeTheHttpEventAndTheRpcHandOff() {
    val h = harness(1)
    h.transport.script(HttpResponse(200, body = "cmds"))
    h.auto()
    assertEquals(listOf("prune", "claim", "send", "destroy", "unlock", "event:200:true", "rpc:200"), h.log.take(7))
  }

  @Test
  fun aFailureUnlocksTheRowsBeforeTheHttpEventAndTheRpcHandOff() {
    val h = harness(1)
    h.transport.script(HttpResponse(500, body = "cmds"))
    h.auto()
    assertEquals(listOf("prune", "claim", "send", "unlock", "event:500:false", "rpc:500"), h.log.toList())
  }

  @Test
  fun theRpcSinkRunsOnlyWhenNoRowIsClaimedAndMayRequestAnotherSync() {
    val h = harness(2)
    h.transport.script(HttpResponse(200, body = "one"), HttpResponse(500, body = "two"))
    var requested = false
    h.rpc.onCall = {
      if (!requested) {
        requested = true
        h.auto(SyncTrigger.HEARTBEAT)
      }
    }
    h.auto()
    assertEquals(listOf(200 to "one", 500 to "two"), h.rpc.calls.take(2).map { it.status to it.body })
    assertTrue(h.rpc.calls.all { it.lockedRowsAtCall == 0 })
    assertEquals(2, h.store.pruneCalls.get())
  }

  @Test
  fun afterAFailureNothingMoreHappensUntilTheNextTrigger() {
    val h = harness(3)
    h.transport.script(HttpResponse(500))
    h.auto()
    assertEquals(1, h.transport.requests.size)
    h.auto(SyncTrigger.HEARTBEAT)
    assertEquals(4, h.transport.requests.size)
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun anAutomaticTriggerTheGateRefusesTouchesNothing() {
    val refused =
      listOf<(SyncHarness) -> Unit>(
        { h -> h.config = h.config.copy(autoSync = false) },
        { h -> h.config = h.config.copy(url = " ") },
        { h -> h.network.current = NetworkState(connected = false, onWifi = false) },
        { h ->
          h.config = h.config.copy(disableAutoSyncOnCellular = true)
          h.network.current = NetworkState(connected = true, onWifi = false)
        },
        { h -> h.config = h.config.copy(autoSyncThreshold = 3) },
      )
    refused.forEachIndexed { i, arrange ->
      val h = harness(2)
      arrange(h)
      h.auto()
      assertTrue(h.log.isEmpty(), "case $i: ${h.log}")
      assertTrue(h.events.list.isEmpty(), "case $i")
    }
  }

  @Test
  fun theThresholdCountsUploadableRowsAndMotionchangeBypassesIt() {
    val h = harness(2, HttpSyncConfig(url = URL0, autoSyncThreshold = 3))
    h.auto()
    assertTrue(h.log.isEmpty())
    h.auto(SyncTrigger.MOTION_CHANGE)
    assertEquals(emptyList(), h.store.ids)
    val h2 = harness(3, HttpSyncConfig(url = URL0, autoSyncThreshold = 3))
    h2.auto()
    assertEquals(emptyList(), h2.store.ids)
  }

  @Test
  fun theNetworkRuleIsCheckedAgainBeforeEachRequestOfAnAutomaticDrain() {
    val h = harness(3, HttpSyncConfig(url = URL0, disableAutoSyncOnCellular = true))
    h.transport.handler = { _ ->
      h.network.current = NetworkState(connected = true, onWifi = false)
      HttpResponse(200)
    }
    h.auto()
    assertEquals(1, h.transport.requests.size)
    assertEquals(listOf(2L, 3L), h.store.ids)
  }

  @Test
  fun aTriggerDuringADrainCausesExactlyOneFollowUpCheck() {
    val h = harness(1)
    h.transport.handler = { _ ->
      repeat(5) { h.auto(SyncTrigger.HEARTBEAT) }
      HttpResponse(200)
    }
    h.auto()
    assertEquals(2, h.store.pruneCalls.get())
  }

  @Test
  fun aMotionchangeMergedWithOtherTriggersKeepsBypassingTheThresholdInTheFollowUpCheck() {
    val h = harness(1, HttpSyncConfig(url = URL0, autoSyncThreshold = 100))
    h.transport.handler = { _ ->
      h.auto(SyncTrigger.NEW_RECORD)
      h.auto(SyncTrigger.MOTION_CHANGE)
      h.auto(SyncTrigger.NEW_RECORD)
      HttpResponse(200)
    }
    h.auto(SyncTrigger.MOTION_CHANGE)
    assertEquals(2, h.store.pruneCalls.get())
  }

  @Test
  fun triggersWithoutMotionchangeDuringADrainStillWaitForTheThreshold() {
    val h = harness(1, HttpSyncConfig(url = URL0, autoSyncThreshold = 100))
    h.transport.handler = { _ ->
      h.auto(SyncTrigger.NEW_RECORD)
      h.auto(SyncTrigger.HEARTBEAT)
      HttpResponse(200)
    }
    h.auto(SyncTrigger.MOTION_CHANGE)
    assertEquals(1, h.store.pruneCalls.get())
  }

  @Test
  fun manualSyncIgnoresAutoSyncTheThresholdAndTheCellularRuleAndListsTheUploadedRecords() {
    val h = harness(2, HttpSyncConfig(url = URL0, autoSync = false, autoSyncThreshold = 5, disableAutoSyncOnCellular = true))
    h.network.current = NetworkState(connected = true, onWifi = false)
    val result = h.manual()
    assertEquals(SyncResult(listOf("{\"rec\":1}", "{\"rec\":2}"), null), result)
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun aManualSyncFailingMidDrainReportsSyncFailedWithTheStatusAfterTheEarlierRowsWereDestroyed() {
    val h = harness(3)
    h.transport.script(HttpResponse(200), HttpResponse(503))
    val result = h.manual()
    assertEquals(SyncResult(listOf("{\"rec\":1}"), SyncError("SYNC_FAILED", 503)), result)
    assertEquals(listOf(2L, 3L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
  }

  @Test
  fun aCancelledManualSyncReportsSyncFailedWithStatus0AndUnlocks() {
    val h = harness(1)
    h.transport.script(CancellationException("expired"))
    val result = h.manual()
    assertEquals(SyncResult(emptyList(), SyncError("SYNC_FAILED", 0)), result)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(1L), h.store.ids)
  }

  @Test
  fun aManualSyncWithABlankUrlReportsNoUrlAndDeletesAndTouchesNothing() {
    val h = harness(2, HttpSyncConfig(url = "  "))
    val result = h.manual()
    assertEquals(SyncResult(emptyList(), SyncError("NO_URL", 0)), result)
    assertEquals(listOf(1L, 2L), h.store.ids)
    assertTrue(h.log.isEmpty(), h.log.toString())
  }

  @Test
  fun aManualSyncStillCompletesWithSyncFailedStatus0WhenReadingTheConfigThrows() {
    val h = harness(1)
    h.configFailure = IllegalStateException("config unavailable")
    val result = h.manual()
    assertEquals(SyncResult(emptyList(), SyncError("SYNC_FAILED", 0)), result)
    assertEquals(listOf(1L), h.store.ids)
  }

  @Test
  fun aManualSyncRequestedDuringADrainWaitsForItsTurnAndNeverRunsConcurrently() {
    val exec = Executors.newSingleThreadExecutor()
    try {
      val h = SyncHarness { exec.execute(it) }
      h.store.seed(1)
      val started = CountDownLatch(1)
      val release = CountDownLatch(1)
      h.transport.handler = { _ ->
        started.countDown()
        release.await(5, TimeUnit.SECONDS)
        HttpResponse(200)
      }
      h.auto()
      assertTrue(started.await(5, TimeUnit.SECONDS))
      val done = CountDownLatch(1)
      var result: SyncResult? = null
      h.coordinator.sync {
        result = it
        done.countDown()
      }
      assertFalse(done.await(300, TimeUnit.MILLISECONDS), "manual sync ran during the drain")
      assertEquals(1, h.store.pruneCalls.get())
      release.countDown()
      assertTrue(done.await(5, TimeUnit.SECONDS))
      assertEquals(SyncResult(emptyList(), null), result)
      assertEquals(1, h.transport.maxInFlight.get())
      assertTrue(h.log.indexOf("event:200:true") < h.log.lastIndexOf("prune"), h.log.toString())
    } finally {
      exec.shutdownNow()
    }
  }

  @Test
  fun triggersFromManyThreadsDuringADrainNeverRunTwoDrainsAtOnce() {
    val exec = Executors.newSingleThreadExecutor()
    try {
      val h = SyncHarness { exec.execute(it) }
      h.store.seed(1)
      val started = CountDownLatch(1)
      val release = CountDownLatch(1)
      h.transport.handler = { _ ->
        started.countDown()
        release.await(5, TimeUnit.SECONDS)
        HttpResponse(200)
      }
      h.auto()
      assertTrue(started.await(5, TimeUnit.SECONDS))
      val threads = List(8) { Thread { repeat(10) { h.auto(SyncTrigger.HEARTBEAT) } } }
      threads.forEach { it.start() }
      threads.forEach { it.join(5_000) }
      release.countDown()
      val idle = CountDownLatch(1)
      exec.execute { idle.countDown() }
      assertTrue(idle.await(5, TimeUnit.SECONDS))
      assertEquals(1, h.transport.maxInFlight.get())
      assertEquals(2, h.store.pruneCalls.get())
    } finally {
      exec.shutdownNow()
    }
  }

  @Test
  fun aManualSyncQueuedDuringADrainRunsRightAfterThatDrainEvenWhileTriggersKeepArriving() {
    val exec = Executors.newSingleThreadExecutor()
    try {
      val h = SyncHarness { exec.execute(it) }
      h.store.seed(1)
      val started = CountDownLatch(1)
      val release = CountDownLatch(1)
      val sends = AtomicInteger()
      h.transport.handler = { _ ->
        val n = sends.incrementAndGet()
        if (n == 1) {
          started.countDown()
          release.await(5, TimeUnit.SECONDS)
        }
        if (n <= 60) h.auto(SyncTrigger.HEARTBEAT)
        HttpResponse(500)
      }
      h.auto()
      assertTrue(started.await(5, TimeUnit.SECONDS))
      val done = CountDownLatch(1)
      val requestsWhenDone = AtomicInteger(-1)
      h.coordinator.sync {
        requestsWhenDone.set(h.transport.requests.size)
        done.countDown()
      }
      release.countDown()
      assertTrue(done.await(5, TimeUnit.SECONDS), "manual sync starved")
      // The drain it queued behind sent one request, its own drain sent the second.
      assertEquals(2, requestsWhenDone.get())
      val deadline = System.currentTimeMillis() + 5_000
      while (sends.get() < 61 && System.currentTimeMillis() < deadline) Thread.sleep(5)
      val idle = CountDownLatch(1)
      exec.execute { idle.countDown() }
      assertTrue(idle.await(5, TimeUnit.SECONDS))
      assertEquals(1, h.transport.maxInFlight.get())
    } finally {
      exec.shutdownNow()
    }
  }

  @Test
  fun aJvmErrorDuringAnAutomaticCheckUnlocksTheRowsAndTheNextTriggerStillRuns() {
    val h = harness(1)
    h.transport.script(SyncFatal())
    assertFailsWith<SyncFatal> { h.auto() }
    assertEquals(0, h.store.openClaimRows)
    h.auto()
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun aJvmErrorDuringAManualSyncStillCompletesWithSyncFailedAndThenPropagates() {
    val h = harness(1)
    h.transport.script(SyncFatal())
    var result: SyncResult? = null
    assertFailsWith<SyncFatal> { h.coordinator.sync { result = it } }
    assertEquals(SyncResult(emptyList(), SyncError("SYNC_FAILED", 0)), result)
    assertEquals(0, h.store.openClaimRows)
  }

  @Test
  fun anInterruptDuringADrainStillRunsTheTriggerMergedDuringIt() {
    val h = harness(2)
    h.transport.handler = { _ ->
      if (h.transport.requests.size == 1) {
        h.auto(SyncTrigger.HEARTBEAT)
        throw InterruptedException("stop")
      }
      HttpResponse(200)
    }
    val stillInterrupted = AtomicBoolean(false)
    val worker =
      Thread {
        h.auto()
        stillInterrupted.set(Thread.currentThread().isInterrupted)
      }
    worker.start()
    worker.join(5_000)
    assertEquals(2, h.store.pruneCalls.get())
    assertEquals(emptyList(), h.store.ids)
    assertTrue(stillInterrupted.get())
  }

  @Test
  fun afterAnInterruptTheNextTriggerRunsANewCheck() {
    val h = harness(1)
    h.transport.script(InterruptedException("stop"))
    val worker = Thread { h.auto() }
    worker.start()
    worker.join(5_000)
    assertEquals(listOf(1L), h.store.ids)
    h.auto()
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun autoSyncSwitchedOffDuringADrainStopsBeforeTheNextRequest() {
    val h = harness(3)
    h.transport.handler = { _ ->
      h.config = h.config.copy(autoSync = false)
      HttpResponse(200)
    }
    h.auto()
    assertEquals(1, h.transport.requests.size)
    assertEquals(listOf(2L, 3L), h.store.ids)
  }

  @Test
  fun diagLinesAndHttpEventsNeverCarryCoordinatesBodiesHeaderValuesParamsOrTheUrlQueryAndUserinfo() {
    val secrets = listOf("48.858370", "2.294481", "HEADERSECRET", "PARAMSECRET", "TOKENSECRET", "userinfosecret", "pwsecret")
    val diag = RecordingDiag()
    val h = SyncHarness(diag = diag)
    h.store.payload = { id -> "{\"lat\":48.858370,\"lng\":2.294481,\"id\":$id}" }
    h.store.seed(12)
    val url = "https://userinfosecret:pwsecret@api.example.com/v1/locations?token=TOKENSECRET"
    val base =
      HttpSyncConfig(
        url = url,
        headers = mapOf("Authorization" to "Bearer HEADERSECRET", "X-Count" to 5),
        params = mapOf("p" to "PARAMSECRET"),
      )
    h.config = base
    h.transport.script(
      HttpResponse(200),
      RuntimeException("failed at $url with HEADERSECRET and 48.858370"),
      HttpResponse(307, locationHeader = "https://evil.example.org/x?token=TOKENSECRET"),
      HttpResponse(500, body = "server says no"),
      CancellationException("PARAMSECRET 2.294481"),
    )
    repeat(4) { h.auto() }
    h.store.claimFailure = RuntimeException("PARAMSECRET")
    h.auto()
    h.config = base.copy(batchSync = true, rootProperty = ".")
    h.auto()
    h.config = base
    h.manual()
    assertTrue(diag.lines.any { it.startsWith("event=syncTransportError") }, diag.lines.toString())
    assertTrue(diag.lines.any { it.startsWith("event=syncBodyError") }, diag.lines.toString())
    val seen = diag.lines + h.events.list.map { "${it.success} ${it.status} ${it.responseText}" }
    assertTrue(h.events.list.isNotEmpty())
    for (secret in secrets) assertTrue(seen.none { secret in it }, "$secret leaked: $seen")
  }
}
