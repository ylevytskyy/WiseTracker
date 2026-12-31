package wisetracker.core

import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val UPLOAD_URL = "https://api.example.com/v1/locations"
private const val NOW_MS = 1_700_000_000_000L
private const val NOW_S = 1_700_000_000L

/** An upload queue with claim, destroy, unlock and a reload that can be told which rows survive. */
private class AuthSyncStore(private val log: MutableList<String>) : UploadStorePort {
  class Row(val id: Long, var claimId: String? = null)

  val rows = CopyOnWriteArrayList<Row>()
  var claims = 0
  var reloads = 0
  @Volatile var reloadKeeps: ((Long) -> Boolean)? = null
  @Volatile var reloadFailure: RuntimeException? = null
  val reloadedClaimIds = CopyOnWriteArrayList<String>()
  private var nextClaim = 0

  fun seed(count: Int) {
    val start = (rows.maxOfOrNull { it.id } ?: 0L) + 1
    for (i in 0 until count) rows.add(Row(start + i))
  }

  val openClaimRows: Int get() = rows.count { it.claimId != null }
  val ids: List<Long> get() = rows.map { it.id }

  private fun records(claimId: String, picked: List<Row>) =
    UploadClaim(claimId, "session-1", picked.map { ClaimedLocation(it.id, "u${it.id}", "{\"rec\":${it.id}}", "{\"id\":${it.id}}") })

  @Synchronized
  override fun claim(limit: Int?, order: SortOrder, sessionId: String, nowMs: Long): UploadClaim {
    log.add("claim")
    claims++
    val free = rows.filter { it.claimId == null }.sortedBy { it.id }
    val picked = if (limit == null) free else free.take(limit)
    val claimId = "claim-${++nextClaim}"
    picked.forEach { it.claimId = claimId }
    return records(claimId, picked)
  }

  @Synchronized
  override fun reloadClaim(claimId: String): UploadClaim {
    reloads++
    reloadedClaimIds.add(claimId)
    reloadFailure?.let { throw it }
    reloadKeeps?.let { keep -> rows.filter { it.claimId == claimId && !keep(it.id) }.forEach { rows.remove(it) } }
    return records(claimId, rows.filter { it.claimId == claimId }.sortedBy { it.id })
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

  @Synchronized override fun uploadableCount(): Int = rows.count { it.claimId == null }

  override fun prune() {}
}

private class AuthSyncRpc(private val log: MutableList<String>, private val store: AuthSyncStore) : RpcSink {
  class Call(val status: Int, val lockedRowsAtCall: Int, val body: String)

  val calls = CopyOnWriteArrayList<Call>()

  override fun responseBody(status: Int, body: String) {
    calls.add(Call(status, store.openClaimRows, body))
    log.add("rpc:$status")
  }
}

private class AuthSyncHttpEvents(private val log: MutableList<String>) : HttpEventSink {
  val list = CopyOnWriteArrayList<HttpEvent>()

  override fun http(event: HttpEvent) {
    list.add(event)
    log.add("http:${event.status}:${event.success}")
  }
}

private class AuthSyncHarness(
  state: AuthState = authState(),
  rows: Int = 1,
  var syncConfig: HttpSyncConfig = HttpSyncConfig(url = UPLOAD_URL),
  diag: DiagSink? = null,
) {
  val log = CopyOnWriteArrayList<String>()
  val store = AuthSyncStore(log).also { it.seed(rows) }
  val transport = ScriptedTransport()
  val authConfig = FakeAuthConfig(state)
  val authEvents = AuthEvents()
  val httpEvents = AuthSyncHttpEvents(log)
  val rpc = AuthSyncRpc(log, store)
  @Volatile var wallMs = NOW_MS
  private val uploadQueue = ConcurrentLinkedQueue<Any>()
  private val refreshQueue = ConcurrentLinkedQueue<Any>()
  @Volatile var onUpload: ((SentRequest) -> Unit)? = null
  @Volatile var onRefresh: ((SentRequest) -> Unit)? = null
  val uploads: List<SentRequest> get() = transport.requests.filter { it.url != REFRESH_URL }
  val refreshes: List<SentRequest> get() = transport.requests.filter { it.url == REFRESH_URL }

  val service = AuthorizationService(authConfig, transport, { wallMs }, authEvents, diag = diag)
  val coordinator =
    SyncCoordinator(
      store, transport, object : NetworkStatePort { override fun state() = NetworkState(true, true) }, httpEvents, rpc,
      { 5_000L }, { it.run() }, { syncConfig }, sessionId = "session-1", diag = diag, auth = service,
    )

  init {
    transport.order = log
    authConfig.order = log
    authEvents.order = log
    transport.handler = { req ->
      val refresh = req.url == REFRESH_URL
      (if (refresh) onRefresh else onUpload)?.invoke(req)
      val item = (if (refresh) refreshQueue else uploadQueue).poll()
      when {
        item is Throwable -> throw item
        item != null -> item as HttpResponse
        refresh -> HttpResponse(200, body = """{"access_token":"AT-new","refresh_token":"RT-new","expires_in":3600}""")
        else -> HttpResponse(204)
      }
    }
  }

  fun upload(vararg items: Any) = items.forEach { uploadQueue.add(it) }

  fun refresh(vararg items: Any) = items.forEach { refreshQueue.add(it) }

  fun manual(): SyncResult {
    var result: SyncResult? = null
    coordinator.sync { result = it }
    return assertNotNull(result, "sync() did not complete")
  }
}

private fun SentRequest.auth(): String? = headers["Authorization"]

class SyncAuthorizationTest {
  // ---- upload header (decision 2)

  @Test
  fun aJwtTokenIsSentAsABearerAndReplacesAConfiguredAuthorizationHeader() {
    val h = AuthSyncHarness(authState(access = "AT-old"), syncConfig = HttpSyncConfig(url = UPLOAD_URL, headers = mapOf("authorization" to "Basic abc", "X-Id" to "7")))
    h.manual()
    val sent = h.uploads.single()
    same("authorization", "Bearer AT-old", sent.auth())
    assertEquals(1, sent.headers.keys.count { it.equals("authorization", ignoreCase = true) })
    same("other header", "7", sent.headers["X-Id"])
  }

  @Test
  fun aSasTokenIsSentWithoutBearer() {
    val h = AuthSyncHarness(authState(access = "SAS-old", strategy = "SAS"))
    h.manual()
    same("authorization", "SAS-old", h.uploads.single().auth())
  }

  @Test
  fun withoutAnAccessTokenTheConfiguredAuthorizationHeaderIsKept() {
    val h = AuthSyncHarness(authState(access = ""), syncConfig = HttpSyncConfig(url = UPLOAD_URL, headers = mapOf("Authorization" to "Basic abc")))
    h.manual()
    same("authorization", "Basic abc", h.uploads.single().auth())
  }

  @Test
  fun theTokenHeaderIsAlsoSentOnASameHostRedirect() {
    val h = AuthSyncHarness(authState(access = "AT-old"))
    h.upload(HttpResponse(307, locationHeader = "https://api.example.com/v2/locations"), HttpResponse(204))
    h.manual()
    assertEquals(2, h.uploads.size)
    same("redirected authorization", "Bearer AT-old", h.uploads[1].auth())
  }

  // ---- proactive refresh (decision 3)

  @Test
  fun aTokenCloseToExpiryIsRefreshedBeforeTheFirstRequestAndTheUploadUsesTheNewToken() {
    val h = AuthSyncHarness(authState(expires = NOW_S + 30))
    h.manual()
    assertEquals(listOf("claim", "send:$REFRESH_URL", "save", "auth:true", "send:$UPLOAD_URL"), h.log.take(5))
    same("authorization", "Bearer AT-new", h.uploads.single().auth())
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun theRowsStayClaimedWhileTheProactiveRefreshRuns() {
    val h = AuthSyncHarness(authState(expires = NOW_S + 30))
    var locked = -1
    h.onRefresh = { locked = h.store.openClaimRows }
    h.manual()
    assertEquals(1, locked)
  }

  @Test
  fun aFailedProactiveRefreshStillUploadsWithTheOldToken() {
    val h = AuthSyncHarness(authState(expires = NOW_S + 30))
    h.refresh(HttpResponse(500))
    val result = h.manual()
    assertNull(result.error)
    same("authorization", "Bearer AT-old", h.uploads.single().auth())
    assertEquals("HTTP_500", h.authEvents.list.single().error)
  }

  @Test
  fun aTokenThatIsNotDueIsNotRefreshed() {
    val h = AuthSyncHarness(authState(expires = NOW_S + 3600))
    h.manual()
    assertTrue(h.refreshes.isEmpty())
  }

  @Test
  fun aProactiveRefreshIsMadeOncePerClaimOnlyWhenDue() {
    val h = AuthSyncHarness(authState(expires = NOW_S + 30), rows = 2)
    h.manual()
    assertEquals(1, h.refreshes.size)
    assertEquals(2, h.uploads.size)
    same("second upload token", "Bearer AT-new", h.uploads[1].auth())
  }

  @Test
  fun theRefreshUsesTheUploadTimeout() {
    val h = AuthSyncHarness(authState(expires = NOW_S + 30), syncConfig = HttpSyncConfig(url = UPLOAD_URL, timeoutMs = 7000))
    h.manual()
    assertEquals(7000, h.refreshes.single().timeoutMs)
    assertEquals(7000, h.uploads.single().timeoutMs)
    val d = AuthSyncHarness(authState(expires = NOW_S + 30), syncConfig = HttpSyncConfig(url = UPLOAD_URL, timeoutMs = 0))
    d.manual()
    assertEquals(60_000, d.refreshes.single().timeoutMs)
  }

  // ---- 401 flow (decision 4, phase-4 4.10)

  @Test
  fun a401RefreshesAndRetriesOnceUnderTheSameClaimAndThen204DestroysTheRows() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401, body = "expired"), HttpResponse(204))
    val result = h.manual()
    assertNull(result.error)
    assertEquals(
      listOf(
        "claim", "send:$UPLOAD_URL", "http:401:false", "send:$REFRESH_URL", "save", "auth:true",
        "send:$UPLOAD_URL", "destroy", "unlock", "http:204:true", "rpc:401", "rpc:204",
      ),
      h.log.take(12),
    )
    assertEquals(2, h.store.claims, "one claim for the rows, one empty claim that ends the drain")
    same("first token", "Bearer AT-old", h.uploads[0].auth())
    same("retry token", "Bearer AT-new", h.uploads[1].auth())
    assertEquals(listOf(HttpEvent(false, 401, "expired"), HttpEvent(true, 204, "")), h.httpEvents.list.toList())
    assertEquals(emptyList(), h.store.ids)
    assertEquals(1, h.refreshes.size)
  }

  @Test
  fun theRowsStayLockedWhileTheRefreshRuns() {
    val h = AuthSyncHarness(rows = 2, syncConfig = HttpSyncConfig(url = UPLOAD_URL, batchSync = true))
    h.upload(HttpResponse(401))
    var locked = -1
    h.onRefresh = { locked = h.store.openClaimRows }
    h.manual()
    assertEquals(2, locked)
  }

  @Test
  fun aSecond401AfterTheRetryUnlocksAndHaltsWithoutAnotherRefresh() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401, body = "first"), HttpResponse(401, body = "second"))
    val result = h.manual()
    assertEquals(SyncError("SYNC_FAILED", 401), result.error)
    assertEquals(1, h.refreshes.size)
    assertEquals(2, h.uploads.size)
    assertEquals(listOf(HttpEvent(false, 401, "first"), HttpEvent(false, 401, "second")), h.httpEvents.list.toList())
    assertEquals(listOf(401, 401), h.rpc.calls.map { it.status })
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(1, h.authEvents.list.size)
  }

  @Test
  fun everyRpcBodyIsDeliveredInOrderAfterTheClaimIsUnlocked() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401, body = "first"), HttpResponse(401, body = "second"))
    h.manual()
    assertEquals(listOf(0, 0), h.rpc.calls.map { it.lockedRowsAtCall })
    assertEquals(listOf("first", "second"), h.rpc.calls.map { it.body })
  }

  @Test
  fun theFirst401sHttpEventStillGoesOutBeforeTheRetryWhileItsRpcBodyWaits() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401, body = "first"), HttpResponse(204))
    var eventsBeforeRetry = -1
    var rpcBeforeRetry = -1
    h.onUpload = {
      if (h.uploads.size == 2) {
        eventsBeforeRetry = h.httpEvents.list.size
        rpcBeforeRetry = h.rpc.calls.size
      }
    }
    h.manual()
    assertEquals(1, eventsBeforeRetry)
    assertEquals(0, rpcBeforeRetry)
    assertEquals(listOf(0, 0), h.rpc.calls.map { it.lockedRowsAtCall })
    assertEquals(listOf("first", ""), h.rpc.calls.map { it.body })
  }

  @Test
  fun aFailedRefreshStillDeliversTheHeldRpcBodyAfterTheUnlock() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401, body = "expired"))
    h.refresh(HttpResponse(500))
    h.manual()
    assertEquals(listOf(0), h.rpc.calls.map { it.lockedRowsAtCall })
  }

  @Test
  fun aFailedRefreshAfter401UnlocksAndHaltsWithOneHttpEventForThatAttempt() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401, body = "expired"))
    h.refresh(HttpResponse(500))
    val result = h.manual()
    assertEquals(SyncError("SYNC_FAILED", 401), result.error)
    assertEquals(listOf(HttpEvent(false, 401, "expired")), h.httpEvents.list.toList())
    assertEquals(listOf(401), h.rpc.calls.map { it.status })
    assertEquals(1, h.uploads.size)
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
    assertEquals("HTTP_500", h.authEvents.list.single().error)
  }

  @Test
  fun a401WithoutRefreshConfiguredFailsLikeBeforeAndReadsTheBodyAfterTheUnlock() {
    val h = AuthSyncHarness(authState(url = ""))
    h.upload(HttpResponse(401, body = "no"))
    val result = h.manual()
    assertEquals(SyncError("SYNC_FAILED", 401), result.error)
    assertTrue(h.refreshes.isEmpty())
    assertEquals(listOf(HttpEvent(false, 401, "no")), h.httpEvents.list.toList())
    assertEquals(listOf(0), h.rpc.calls.map { it.lockedRowsAtCall })
    assertTrue(h.authEvents.list.isEmpty())
  }

  @Test
  fun a401AfterAProactiveRefreshDoesNotRefreshAgain() {
    val h = AuthSyncHarness(authState(expires = NOW_S + 30))
    h.upload(HttpResponse(401))
    val result = h.manual()
    assertEquals(SyncError("SYNC_FAILED", 401), result.error)
    assertEquals(1, h.refreshes.size)
    assertEquals(1, h.uploads.size)
  }

  @Test
  fun a401AfterAFailedProactiveRefreshDoesNotRefreshAgainEither() {
    val h = AuthSyncHarness(authState(expires = NOW_S + 30))
    h.refresh(HttpResponse(500))
    h.upload(HttpResponse(401))
    h.manual()
    assertEquals(1, h.refreshes.size)
  }

  @Test
  fun aRefreshAnswering2xxWithoutATokenHaltsTheUploadAsA401() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401))
    h.refresh(HttpResponse(200, body = """{"hello":"world"}"""))
    val result = h.manual()
    assertEquals(SyncError("SYNC_FAILED", 401), result.error)
    val e = h.authEvents.list.single()
    assertTrue(e.success)
    assertEquals("NO_TOKEN", e.error)
    assertEquals(1, h.uploads.size)
    assertEquals(0, h.store.openClaimRows)
  }

  @Test
  fun aRefreshRedirectIsRefusedAndTheUploadHalts() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401))
    h.refresh(HttpResponse(307, locationHeader = "https://auth.example.com/other"))
    val result = h.manual()
    assertEquals(SyncError("SYNC_FAILED", 401), result.error)
    assertEquals(1, h.refreshes.size)
    assertEquals("REDIRECT_REFUSED", h.authEvents.list.single().error)
  }

  // ---- setConfig during the flow (decision 7)

  @Test
  fun aTokenTheAppSetDuringTheRefreshIsNotOverwrittenAndTheUploadRetriesWithIt() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401), HttpResponse(204))
    h.onRefresh = { h.authConfig.state = h.authConfig.state.copy(accessToken = "AT-app", refreshToken = "RT-app") }
    val result = h.manual()
    assertNull(result.error)
    same("kept access token", "AT-app", h.authConfig.state.accessToken)
    same("kept refresh token", "RT-app", h.authConfig.state.refreshToken)
    assertTrue(h.authConfig.writes.isEmpty())
    same("retry token", "Bearer AT-app", h.uploads[1].auth())
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun aTokenTheAppSetWhileTheUploadWasInFlightIsUsedForTheRetryWithoutARefresh() {
    val h = AuthSyncHarness()
    h.onUpload = { if (h.uploads.size == 1) h.authConfig.state = h.authConfig.state.copy(accessToken = "AT-app") }
    h.upload(HttpResponse(401), HttpResponse(204))
    val result = h.manual()
    assertNull(result.error)
    assertTrue(h.refreshes.isEmpty())
    same("retry token", "Bearer AT-app", h.uploads[1].auth())
  }

  // ---- the retry re-reads the claim

  @Test
  fun theRetryReReadsTheClaimAndSendsOnlyTheRowsThatStillExist() {
    val h = AuthSyncHarness(rows = 3, syncConfig = HttpSyncConfig(url = UPLOAD_URL, batchSync = true, rootProperty = "location"))
    h.upload(HttpResponse(401), HttpResponse(204))
    h.store.reloadKeeps = { it != 2L }
    h.manual()
    assertEquals(2, h.uploads.size)
    isTrue("first body has 3 rows", h.uploads[0].body.contains("\"id\":2"))
    isTrue("retry body has no deleted row", !h.uploads[1].body.contains("\"id\":2"))
    isTrue("retry body keeps the others", h.uploads[1].body.contains("\"id\":1") && h.uploads[1].body.contains("\"id\":3"))
    assertEquals(emptyList(), h.store.ids)
  }

  @Test
  fun ifEveryRowWasDeletedDuringTheRefreshNothingIsRetriedAndTheDrainContinues() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401))
    h.store.reloadKeeps = { false }
    val result = h.manual()
    assertNull(result.error)
    assertEquals(1, h.uploads.size)
    assertEquals(listOf(HttpEvent(false, 401, "")), h.httpEvents.list.toList())
  }

  @Test
  fun theStoreIsAskedToReloadExactlyTheClaimThatGotThe401() {
    val h = AuthSyncHarness(rows = 3, syncConfig = HttpSyncConfig(url = UPLOAD_URL, batchSync = true, maxBatchSize = 2))
    h.upload(HttpResponse(401), HttpResponse(204), HttpResponse(204))
    val result = h.manual()
    assertNull(result.error)
    assertEquals(listOf("claim-1"), h.store.reloadedClaimIds.toList())
    assertEquals(3, h.uploads.size)
  }

  @Test
  fun aStoreThatFailsToReReadTheClaimHaltsTheSyncWithoutResendingAndUnlocksTheRows() {
    val h = AuthSyncHarness()
    h.store.reloadFailure = IllegalStateException("db closed")
    h.upload(HttpResponse(401), HttpResponse(204))
    val result = h.manual()
    assertEquals(SyncError("SYNC_FAILED", 0), result.error)
    assertEquals(1, h.uploads.size)
    assertEquals(listOf(1L), h.store.ids)
    assertEquals(0, h.store.openClaimRows)
  }

  @Test
  fun eachClaimMayRefreshOnce() {
    val h = AuthSyncHarness(rows = 2)
    h.upload(HttpResponse(401), HttpResponse(204), HttpResponse(401), HttpResponse(204))
    val result = h.manual()
    assertNull(result.error)
    assertEquals(2, h.refreshes.size)
    assertEquals(4, h.uploads.size)
  }

  // ---- cancellation and automatic sync

  @Test
  fun cancellationDuringTheRefreshUnlocksTheClaim() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401))
    h.refresh(CancellationException("stop"))
    val result = h.manual()
    assertEquals(SyncError("SYNC_FAILED", 0), result.error)
    assertEquals(0, h.store.openClaimRows)
    assertEquals(listOf(1L), h.store.ids)
  }

  @Test
  fun anAutomaticSyncRefreshesAndRetriesToo() {
    val h = AuthSyncHarness()
    h.upload(HttpResponse(401), HttpResponse(204))
    h.coordinator.requestAutoSync(SyncTrigger.NEW_RECORD)
    assertEquals(2, h.uploads.size)
    assertEquals(1, h.refreshes.size)
    assertEquals(emptyList(), h.store.ids)
  }

  private fun assertNull(value: Any?) = kotlin.test.assertNull(value)
}

private const val ACCESS_OLD = "AT-old-9f3c1d7e"
private const val REFRESH_OLD = "RT-old-4b8a2e61"
private const val ACCESS_NEW = "AT-new-71c0aa93"
private const val REFRESH_NEW = "RT-new-5d2f8e04"
private const val PAYLOAD_SECRET = "client-secret-77aa31bb"
private const val HEADER_SECRET = "hdr-secret-55dd90ee"
private val ALL_SECRETS = listOf(ACCESS_OLD, REFRESH_OLD, ACCESS_NEW, REFRESH_NEW, PAYLOAD_SECRET, HEADER_SECRET)

class AuthorizationRedactionTest {
  private fun leaky() =
    authState(
      access = ACCESS_OLD,
      refresh = REFRESH_OLD,
      payload = mapOf("client_secret" to PAYLOAD_SECRET, "refresh_token" to "{refreshToken}"),
      headers = mapOf("X-Client" to HEADER_SECRET, "Authorization" to "Bearer {accessToken}", "Content-Type" to "application/json"),
      expires = NOW_S + 30,
    )

  /** What a log reader, an event listener or a caller could see, grouped by where it came from. */
  private fun surfaces(h: AuthSyncHarness, diag: CapturingDiag, vararg results: SyncResult): Map<String, String> =
    mapOf(
      "diagnostics" to diag.lines.joinToString("\n"),
      "http events" to h.httpEvents.list.joinToString("\n") { "${it.success} ${it.status} ${it.responseText}" },
      "authorization events" to h.authEvents.list.joinToString("\n") { it.toString() },
      "sync results" to results.joinToString("\n") { it.toString() },
    )

  private fun assertNoSecret(surfaces: Map<String, String>) {
    for ((where, text) in surfaces) {
      for ((i, secret) in ALL_SECRETS.withIndex()) isTrue("secret #$i appears in $where", !text.contains(secret))
    }
  }

  @Test
  fun noTokenOrSecretReachesDiagnosticsEventsOrResultsDuringAFullRefreshFlow() {
    val diag = CapturingDiag()
    val h =
      AuthSyncHarness(
        leaky().copy(expires = -1),
        syncConfig = HttpSyncConfig(url = UPLOAD_URL, headers = mapOf("X-$ACCESS_OLD" to 5)),
        diag = diag,
      )
    h.upload(HttpResponse(401, body = "expired: $ACCESS_OLD and $REFRESH_OLD"), HttpResponse(204, body = "stored with $ACCESS_NEW"))
    h.refresh(
      HttpResponse(
        200,
        body =
          """{"access_token":"$ACCESS_NEW","refresh_token":"$REFRESH_NEW","expires_in":3600,"echo":"$PAYLOAD_SECRET $HEADER_SECRET","nested":{"jwt":"$ACCESS_NEW"}}""",
      ),
    )
    val result = h.manual()
    // The flow really ran with the real tokens, so the scan below means something.
    assertNull(result.error)
    same("first upload token", "Bearer $ACCESS_OLD", h.uploads[0].auth())
    same("retry upload token", "Bearer $ACCESS_NEW", h.uploads[1].auth())
    isTrue("refresh body carried the payload secret", h.refreshes.single().body.contains(PAYLOAD_SECRET))
    isTrue("the diagnostics saw something", diag.lines.isNotEmpty())
    isTrue("the authorization event carried a response", h.authEvents.list.single().response != null)
    assertNoSecret(surfaces(h, diag, result))
  }

  @Test
  fun noTokenOrSecretReachesDiagnosticsEventsOrResultsWhenEverythingFails() {
    val diag = CapturingDiag()
    val h = AuthSyncHarness(leaky().copy(expires = -1), syncConfig = HttpSyncConfig(url = UPLOAD_URL, headers = mapOf("X-$REFRESH_OLD" to 5)), diag = diag)
    // 1: a 401 whose body echoes the tokens, then a refresh failure whose body echoes them too.
    h.upload(HttpResponse(401, body = "$ACCESS_OLD $REFRESH_OLD $PAYLOAD_SECRET"))
    h.refresh(HttpResponse(500, body = """{"error":"bad $REFRESH_OLD","access_token":"$ACCESS_NEW"}"""))
    val first = h.manual()
    // 2: transports that throw with the secrets in the exception message.
    h.authConfig.state = h.authConfig.state.copy(expires = NOW_S - 5)
    h.refresh(java.io.IOException("refresh failed: Bearer $ACCESS_OLD $REFRESH_OLD $PAYLOAD_SECRET"))
    h.upload(java.io.IOException("upload failed: Authorization: Bearer $ACCESS_OLD"))
    val second = h.manual()
    // 3: a refresh that is refused as a redirect and one that answers 2xx without a token but with the secrets.
    h.upload(HttpResponse(401))
    h.refresh(HttpResponse(302, locationHeader = "https://evil.example.com/?t=$ACCESS_OLD"))
    val third = h.manual()
    h.upload(HttpResponse(401))
    h.refresh(HttpResponse(200, body = """{"note":"$ACCESS_OLD $REFRESH_OLD","token":""}"""))
    val fourth = h.manual()
    assertEquals(SyncError("SYNC_FAILED", 401), first.error)
    assertEquals(SyncError("SYNC_FAILED", 0), second.error)
    assertEquals(SyncError("SYNC_FAILED", 401), third.error)
    assertEquals(SyncError("SYNC_FAILED", 401), fourth.error)
    isTrue("the diagnostics saw something", diag.lines.isNotEmpty())
    assertNoSecret(surfaces(h, diag, first, second, third, fourth))
  }

  @Test
  fun aKnownTokenInAUploadResponseTextIsMaskedInTheHttpEvent() {
    val h = AuthSyncHarness(leaky().copy(expires = -1))
    h.upload(HttpResponse(401, body = "token $ACCESS_OLD rejected"), HttpResponse(204))
    h.manual()
    same("first event text", "token [REDACTED] rejected", h.httpEvents.list[0].responseText)
  }

  @Test
  fun aDiagnosticsLineWithAKnownTokenIsMaskedWholeNotByPrefix() {
    val inner = CapturingDiag()
    val sink = RedactingDiagSink(inner) { listOf("AT-old-9f3c1d7e") }
    sink.log("event=x value=AT-old-9f3c1d7e tail=AT-old-9f3c1d7eZZ")
    same("line", "event=x value=[REDACTED] tail=[REDACTED]ZZ", inner.lines.single())
  }

  private fun assertNull(value: Any?) = kotlin.test.assertNull(value)
}
