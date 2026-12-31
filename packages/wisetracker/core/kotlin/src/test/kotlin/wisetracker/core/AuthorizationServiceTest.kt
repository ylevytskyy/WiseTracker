package wisetracker.core

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val NOW_MS = 1_700_000_000_000L
private const val NOW_S = 1_700_000_000L

private class ServiceHarness(state: AuthState = authState(), diag: DiagSink? = null) {
  val config = FakeAuthConfig(state)
  val transport = ScriptedTransport()
  val events = AuthEvents()
  @Volatile var nowMs = NOW_MS
  val service = AuthorizationService(config, transport, { nowMs }, events, diag = diag)
}

private fun ok(body: String) = HttpResponse(200, body = body)

class AuthorizationServiceTest {
  @Test
  fun aRefreshThatReturns200SavesTheNewTokensAndReportsSuccess() {
    val h = ServiceHarness()
    h.transport.script(ok("""{"access_token":"AT-new","refresh_token":"RT-new","expires_in":3600}"""))
    assertTrue(h.service.refreshAfter("AT-old", 30_000))
    same("saved access token", "AT-new", h.config.state.accessToken)
    same("saved refresh token", "RT-new", h.config.state.refreshToken)
    assertEquals(NOW_S + 3600, h.config.state.expires)
    assertEquals(1, h.events.list.size)
    assertTrue(h.events.list[0].success)
    assertEquals(200, h.events.list[0].status)
    assertNull(h.events.list[0].error)
  }

  @Test
  fun theRefreshRequestIsAPostWithTheBuiltHeadersBodyAndTheGivenTimeout() {
    val h = ServiceHarness(authState(access = "AT-old", refresh = "RT-old", payload = mapOf("refresh_token" to "{refreshToken}")))
    h.transport.script(ok("""{"token":"AT-new"}"""))
    h.service.refreshAfter("AT-old", 12_345)
    val sent = h.transport.requests.single()
    assertEquals("POST", sent.method)
    assertEquals(REFRESH_URL, sent.url)
    assertEquals(12_345, sent.timeoutMs)
    same("headers", mapOf("Authorization" to "Bearer AT-old", "Content-Type" to "application/x-www-form-urlencoded"), sent.headers)
    same("body", "refresh_token=RT-old", sent.body)
  }

  @Test
  fun aJsonContentTypeSendsAJsonBody() {
    val h = ServiceHarness(authState(headers = mapOf("Content-Type" to "application/json"), payload = mapOf("r" to "Bearer {refreshToken}")))
    h.transport.script(ok("""{"token":"AT-new"}"""))
    h.service.refreshAfter("AT-old", 1000)
    same("body", """{"r":"Bearer RT-old"}""", h.transport.requests.single().body)
  }

  @Test
  fun aTokenTheAppChangedBeforeTheRefreshStartedIsUsedWithoutAnyRequest() {
    val h = ServiceHarness(authState(access = "AT-app"))
    assertTrue(h.service.refreshAfter("AT-rejected", 1000))
    assertTrue(h.transport.requests.isEmpty())
    assertTrue(h.events.list.isEmpty())
  }

  @Test
  fun whenTheAppClearedTheTokenThereIsNothingToRetryWith() {
    val h = ServiceHarness(authState(access = ""))
    assertFalse(h.service.refreshAfter("AT-rejected", 1000))
    assertTrue(h.transport.requests.isEmpty())
  }

  @Test
  fun refreshIsNotAttemptedWhenAnyRefreshSettingIsMissing() {
    val missing =
      listOf(
        authState(url = ""),
        authState(refresh = ""),
        authState(payload = emptyMap()),
      )
    for ((i, state) in missing.withIndex()) {
      val h = ServiceHarness(state)
      assertFalse(h.service.refreshAfter("AT-old", 1000), "case $i")
      assertTrue(h.transport.requests.isEmpty(), "case $i")
      assertTrue(h.events.list.isEmpty(), "case $i")
    }
  }

  @Test
  fun aTokenTheAppSetDuringTheRefreshIsNeverOverwrittenAndIsUsedForTheRetry() {
    val h = ServiceHarness()
    h.transport.handler = {
      h.config.state = h.config.state.copy(accessToken = "AT-app", refreshToken = "RT-app")
      ok("""{"access_token":"AT-new","refresh_token":"RT-new","expires_in":60}""")
    }
    assertTrue(h.service.refreshAfter("AT-old", 1000))
    same("access token", "AT-app", h.config.state.accessToken)
    same("refresh token", "RT-app", h.config.state.refreshToken)
    assertTrue(h.config.writes.isEmpty())
    assertEquals(1, h.events.list.size)
    assertTrue(h.events.list[0].success)
  }

  @Test
  fun whenOnlyTheRefreshTokenChangedDuringTheRefreshTheNewTokenIsNotSavedAndTheRetryHalts() {
    val h = ServiceHarness()
    h.transport.handler = {
      h.config.state = h.config.state.copy(refreshToken = "RT-app")
      ok("""{"access_token":"AT-new"}""")
    }
    assertFalse(h.service.refreshAfter("AT-old", 1000))
    same("access token", "AT-old", h.config.state.accessToken)
    same("refresh token", "RT-app", h.config.state.refreshToken)
  }

  @Test
  fun aResponseWithoutARefreshTokenKeepsTheOldOneAndWithoutExpiryResetsItToUnknown() {
    val h = ServiceHarness(authState(expires = NOW_S + 5))
    h.transport.script(ok("""{"access_token":"AT-new"}"""))
    assertTrue(h.service.refreshAfter("AT-old", 1000))
    same("access token", "AT-new", h.config.state.accessToken)
    same("refresh token", "RT-old", h.config.state.refreshToken)
    assertEquals(-1L, h.config.state.expires)
  }

  @Test
  fun theNewTokenIsSavedBeforeTheAuthorizationEventIsEmitted() {
    val h = ServiceHarness()
    val order = java.util.Collections.synchronizedList(ArrayList<String>())
    h.config.order = order
    h.events.order = order
    h.transport.script(ok("""{"access_token":"AT-new"}"""))
    h.service.refreshAfter("AT-old", 1000)
    assertEquals(listOf("save", "auth:true"), order.toList())
  }

  @Test
  fun aNon2xxRefreshFailsWithAnHttpCodeAndSavesNothing() {
    for (status in listOf(400, 401, 500)) {
      val h = ServiceHarness()
      h.transport.script(HttpResponse(status, body = """{"access_token":"AT-never"}"""))
      assertFalse(h.service.refreshAfter("AT-old", 1000), "status $status")
      assertTrue(h.config.writes.isEmpty(), "status $status")
      val e = h.events.list.single()
      assertFalse(e.success)
      assertEquals(status, e.status)
      assertEquals("HTTP_$status", e.error)
      assertNull(e.response)
    }
  }

  @Test
  fun aNetworkFailureReportsNetwork() {
    val h = ServiceHarness()
    h.transport.script(HttpResponse(0))
    assertFalse(h.service.refreshAfter("AT-old", 1000))
    val e = h.events.list.single()
    assertFalse(e.success)
    assertEquals(0, e.status)
    assertEquals("NETWORK", e.error)
  }

  @Test
  fun aTransportExceptionReportsNetworkToo() {
    val h = ServiceHarness()
    h.transport.script(IOException("boom AT-old"))
    assertFalse(h.service.refreshAfter("AT-old", 1000))
    assertEquals("NETWORK", h.events.list.single().error)
  }

  @Test
  fun everyRedirectIsRefusedAndNeverFollowed() {
    for (status in listOf(301, 302, 303, 307, 308)) {
      val h = ServiceHarness()
      h.transport.script(HttpResponse(status, locationHeader = "https://auth.example.com/elsewhere"))
      assertFalse(h.service.refreshAfter("AT-old", 1000), "status $status")
      assertEquals(1, h.transport.requests.size, "status $status")
      val e = h.events.list.single()
      assertFalse(e.success)
      assertEquals(status, e.status)
      assertEquals("REDIRECT_REFUSED", e.error)
    }
  }

  @Test
  fun a2xxWithoutAUsableTokenReportsSuccessWithNoTokenAndFails() {
    val bodies = listOf("""{"hello":"world"}""", """{"access_token":""}""", "not json", "")
    for (body in bodies) {
      val h = ServiceHarness()
      h.transport.script(ok(body))
      assertFalse(h.service.refreshAfter("AT-old", 1000))
      assertTrue(h.config.writes.isEmpty())
      val e = h.events.list.single()
      assertTrue(e.success)
      assertEquals(200, e.status)
      assertEquals("NO_TOKEN", e.error)
    }
  }

  @Test
  fun theEventResponseHasEveryStringUnderATokenLikeKeyReplaced() {
    val h = ServiceHarness()
    h.transport.script(
      ok("""{"access_token":"AT-new","refresh_token":"RT-new","token_type":"Bearer","user":{"id":"u-77","idToken":"ID-new"},"expires_in":3600}"""),
    )
    h.service.refreshAfter("AT-old", 1000)
    val expected =
      mapOf(
        "access_token" to "[REDACTED]",
        "refresh_token" to "[REDACTED]",
        "token_type" to "[REDACTED]",
        "user" to mapOf("id" to "u-77", "idToken" to "[REDACTED]"),
        "expires_in" to 3600L,
      )
    same("event response", expected, h.events.list.single().response)
  }

  @Test
  fun anyOtherStringHoldingAKnownTokenIsRedactedInTheEventResponse() {
    val h = ServiceHarness()
    h.transport.script(ok("""{"access_token":"AT-new","note":"issued AT-new and replaced AT-old"}"""))
    h.service.refreshAfter("AT-old", 1000)
    val response = h.events.list.single().response as Map<*, *>
    same("note", "issued [REDACTED] and replaced [REDACTED]", response["note"])
  }

  @Test
  fun aStoreFailureWhileSavingDoesNotCountAsARefresh() {
    val diag = CapturingDiag()
    val h = ServiceHarness(diag = diag)
    h.config.casFailure = IOException("disk")
    h.transport.script(ok("""{"access_token":"AT-new"}"""))
    assertFalse(h.service.refreshAfter("AT-old", 1000))
    same("access token", "AT-old", h.config.state.accessToken)
    assertTrue(diag.lines.any { it.contains("authSaveFailed") })
  }

  @Test
  fun cancellationOrInterruptWhileSavingPropagatesAndReleasesTheLock() {
    val h = ServiceHarness()
    h.transport.script(ok("""{"access_token":"AT-new"}"""))
    h.config.casFailure = CancellationException("stop")
    assertFailsWith<CancellationException> { h.service.refreshAfter("AT-old", 1000) }
    h.transport.script(ok("""{"access_token":"AT-new"}"""))
    h.config.casFailure = InterruptedException("stop")
    assertFailsWith<InterruptedException> { h.service.refreshAfter("AT-old", 1000) }
    h.config.casFailure = null
    h.transport.script(ok("""{"access_token":"AT-new"}"""))
    assertTrue(h.service.refreshAfter("AT-old", 1000))
  }

  @Test
  fun cancellationDuringTheRefreshPropagatesAndReleasesTheLock() {
    val h = ServiceHarness()
    h.transport.script(CancellationException("stop"))
    assertFailsWith<CancellationException> { h.service.refreshAfter("AT-old", 1000) }
    h.transport.script(ok("""{"access_token":"AT-new"}"""))
    assertTrue(h.service.refreshAfter("AT-old", 1000))
  }

  @Test
  fun concurrentRefreshesAreSerializedAndTheSecondUsesTheFirstResult() {
    val h = ServiceHarness()
    val inside = CountDownLatch(1)
    val release = CountDownLatch(1)
    h.transport.handler = {
      inside.countDown()
      release.await(5, TimeUnit.SECONDS)
      ok("""{"access_token":"AT-new","refresh_token":"RT-new"}""")
    }
    val results = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
    val first = thread { results.add(h.service.refreshAfter("AT-old", 1000)) }
    assertTrue(inside.await(5, TimeUnit.SECONDS))
    val second = thread { results.add(h.service.refreshAfter("AT-old", 1000)) }
    Thread.sleep(100)
    assertEquals(1, h.transport.requests.size, "second refresh must wait for the lock")
    release.countDown()
    first.join(5000)
    second.join(5000)
    assertEquals(listOf(true, true), results.toList())
    assertEquals(1, h.transport.requests.size)
    assertEquals(1, h.events.list.size)
  }

  // ---- proactive refresh (decision 3)

  @Test
  fun proactiveRefreshDoesNothingWhenRefreshIsNotConfigured() {
    val h = ServiceHarness(authState(url = "", expires = NOW_S - 100))
    assertFalse(h.service.refreshIfNeeded(1000))
    assertTrue(h.transport.requests.isEmpty())
  }

  @Test
  fun proactiveRefreshDoesNothingWhenTheExpiryIsUnknown() {
    for (expires in listOf(-1L, 0L)) {
      val h = ServiceHarness(authState(expires = expires))
      assertFalse(h.service.refreshIfNeeded(1000), "expires $expires")
      assertTrue(h.transport.requests.isEmpty())
    }
  }

  @Test
  fun proactiveRefreshWaitsUntilSixtySecondsBeforeExpiry() {
    val h = ServiceHarness(authState(expires = NOW_S + 61))
    assertFalse(h.service.refreshIfNeeded(1000))
    assertTrue(h.transport.requests.isEmpty())
  }

  @Test
  fun proactiveRefreshStartsExactlySixtySecondsBeforeExpiry() {
    val h = ServiceHarness(authState(expires = NOW_S + 60))
    h.transport.script(ok("""{"access_token":"AT-new","expires_in":3600}"""))
    assertTrue(h.service.refreshIfNeeded(1000))
    assertEquals(1, h.transport.requests.size)
    same("access token", "AT-new", h.config.state.accessToken)
  }

  @Test
  fun proactiveRefreshRunsForAnAlreadyExpiredToken() {
    val h = ServiceHarness(authState(expires = NOW_S - 1000))
    h.transport.script(ok("""{"access_token":"AT-new"}"""))
    assertTrue(h.service.refreshIfNeeded(1000))
    assertEquals(1, h.transport.requests.size)
  }

  @Test
  fun aFailedProactiveRefreshStillCountsAsAttemptedAndKeepsTheOldToken() {
    val h = ServiceHarness(authState(expires = NOW_S - 1))
    h.transport.script(HttpResponse(500))
    assertTrue(h.service.refreshIfNeeded(1000))
    same("access token", "AT-old", h.config.state.accessToken)
    assertEquals("HTTP_500", h.events.list.single().error)
  }

  @Test
  fun aSecondProactiveCheckAfterASuccessfulRefreshDoesNotRefreshAgain() {
    val h = ServiceHarness(authState(expires = NOW_S - 1))
    h.transport.script(ok("""{"access_token":"AT-new","expires_in":3600}"""))
    assertTrue(h.service.refreshIfNeeded(1000))
    assertFalse(h.service.refreshIfNeeded(1000))
    assertEquals(1, h.transport.requests.size)
  }

  @Test
  fun theClockDecidesWhetherTheTokenIsDue() {
    val h = ServiceHarness(authState(expires = NOW_S + 3600))
    assertFalse(h.service.refreshIfNeeded(1000))
    h.nowMs = (NOW_S + 3600 - 30) * 1000
    h.transport.script(ok("""{"access_token":"AT-new"}"""))
    assertTrue(h.service.refreshIfNeeded(1000))
  }

  @Test
  fun authStateReadsTheGroupFromAConfig() {
    val config =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming =
          mapOf(
            "authorization" to
              mapOf(
                "strategy" to "SAS",
                "accessToken" to "AT-cfg",
                "refreshToken" to "RT-cfg",
                "refreshUrl" to REFRESH_URL,
                "refreshPayload" to mapOf("t" to "{refreshToken}"),
                "refreshHeaders" to mapOf("X" to "1"),
                "expires" to 1_900_000_000,
              ),
          ),
        reset = true,
        platform = ConfigPlatform.ANDROID,
      ).current
    val state = AuthState.from(config)
    same("state", AuthState("SAS", "AT-cfg", "RT-cfg", REFRESH_URL, mapOf("t" to "{refreshToken}"), mapOf("X" to "1"), 1_900_000_000), state)
    assertTrue(state.canRefresh)
    val defaults = AuthState.from(ConfigNormalizer.defaults(ConfigPlatform.IOS))
    same("defaults", AuthState(), defaults)
    assertFalse(defaults.canRefresh)
  }
}
