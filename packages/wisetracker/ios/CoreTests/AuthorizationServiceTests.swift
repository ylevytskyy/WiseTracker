import Foundation
import XCTest

@testable import WiseTrackerCore

private let nowMs: Int64 = 1_700_000_000_000
private let nowS: Int64 = 1_700_000_000

private final class ServiceHarness {
  let config: FakeAuthConfig
  let transport = ScriptedTransport()
  let events = AuthEvents()
  var now: Int64 = nowMs
  var service: AuthorizationService!

  init(_ state: AuthState = authState(), diag: DiagSink? = nil) {
    config = FakeAuthConfig(state)
    service = AuthorizationService(
      config: config, transport: transport, clockMs: { [unowned self] in self.now }, events: events, diag: diag)
  }
}

private func ok(_ body: String) -> ScriptStep { scriptReply(200, body: body) }

final class AuthorizationServiceTests: XCTestCase {
  func testARefreshThatReturns200SavesTheNewTokensAndReportsSuccess() throws {
    let h = ServiceHarness()
    h.transport.script(ok(#"{"access_token":"AT-new","refresh_token":"RT-new","expires_in":3600}"#))
    XCTAssertTrue(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 30_000))
    same("saved access token", "AT-new", h.config.state.accessToken)
    same("saved refresh token", "RT-new", h.config.state.refreshToken)
    XCTAssertEqual(h.config.state.expires, nowS + 3600)
    XCTAssertEqual(h.events.list.count, 1)
    XCTAssertTrue(h.events.list[0].success)
    XCTAssertEqual(h.events.list[0].status, 200)
    XCTAssertNil(h.events.list[0].error)
  }

  func testTheRefreshRequestIsAPostWithTheBuiltHeadersBodyAndTheGivenTimeout() throws {
    let h = ServiceHarness(authState(payload: ["refresh_token": "{refreshToken}"]))
    h.transport.script(ok(#"{"token":"AT-new"}"#))
    _ = try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 12_345)
    let sent = try XCTUnwrap(h.transport.requests.first)
    XCTAssertEqual(h.transport.requests.count, 1)
    XCTAssertEqual(sent.method, "POST")
    XCTAssertEqual(sent.url, refreshUrl0)
    XCTAssertEqual(sent.timeoutMs, 12_345)
    same(
      "headers", ["Authorization": "Bearer AT-old", "Content-Type": "application/x-www-form-urlencoded"],
      sent.headers)
    same("body", "refresh_token=RT-old", sent.body)
  }

  func testAJsonContentTypeSendsAJsonBody() throws {
    let h = ServiceHarness(
      authState(payload: ["r": "Bearer {refreshToken}"], headers: ["Content-Type": "application/json"]))
    h.transport.script(ok(#"{"token":"AT-new"}"#))
    _ = try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000)
    same("body", #"{"r":"Bearer RT-old"}"#, h.transport.requests[0].body)
  }

  func testATokenTheAppChangedBeforeTheRefreshStartedIsUsedWithoutAnyRequest() throws {
    let h = ServiceHarness(authState(access: "AT-app"))
    XCTAssertTrue(try h.service.refreshAfter(rejectedToken: "AT-rejected", timeoutMs: 1000))
    XCTAssertTrue(h.transport.requests.isEmpty)
    XCTAssertTrue(h.events.list.isEmpty)
  }

  func testWhenTheAppClearedTheTokenThereIsNothingToRetryWith() throws {
    let h = ServiceHarness(authState(access: ""))
    XCTAssertFalse(try h.service.refreshAfter(rejectedToken: "AT-rejected", timeoutMs: 1000))
    XCTAssertTrue(h.transport.requests.isEmpty)
  }

  func testRefreshIsNotAttemptedWhenAnyRefreshSettingIsMissing() throws {
    let missing = [authState(url: ""), authState(refresh: ""), authState(payload: [:])]
    for (i, state) in missing.enumerated() {
      let h = ServiceHarness(state)
      XCTAssertFalse(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000), "case \(i)")
      XCTAssertTrue(h.transport.requests.isEmpty, "case \(i)")
      XCTAssertTrue(h.events.list.isEmpty, "case \(i)")
    }
  }

  func testATokenTheAppSetDuringTheRefreshIsNeverOverwrittenAndIsUsedForTheRetry() throws {
    let h = ServiceHarness()
    h.transport.handler = { _ in
      var s = h.config.state
      s.accessToken = "AT-app"
      s.refreshToken = "RT-app"
      h.config.state = s
      return HttpResponse(
        status: 200, body: #"{"access_token":"AT-new","refresh_token":"RT-new","expires_in":60}"#)
    }
    XCTAssertTrue(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000))
    same("access token", "AT-app", h.config.state.accessToken)
    same("refresh token", "RT-app", h.config.state.refreshToken)
    XCTAssertTrue(h.config.writes.isEmpty)
    XCTAssertEqual(h.events.list.count, 1)
    XCTAssertTrue(h.events.list[0].success)
  }

  func testWhenOnlyTheRefreshTokenChangedDuringTheRefreshTheNewTokenIsNotSavedAndTheRetryHalts() throws {
    let h = ServiceHarness()
    h.transport.handler = { _ in
      var s = h.config.state
      s.refreshToken = "RT-app"
      h.config.state = s
      return HttpResponse(status: 200, body: #"{"access_token":"AT-new"}"#)
    }
    XCTAssertFalse(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000))
    same("access token", "AT-old", h.config.state.accessToken)
    same("refresh token", "RT-app", h.config.state.refreshToken)
  }

  func testAResponseWithoutARefreshTokenKeepsTheOldOneAndWithoutExpiryResetsItToUnknown() throws {
    let h = ServiceHarness(authState(expires: nowS + 5))
    h.transport.script(ok(#"{"access_token":"AT-new"}"#))
    XCTAssertTrue(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000))
    same("access token", "AT-new", h.config.state.accessToken)
    same("refresh token", "RT-old", h.config.state.refreshToken)
    XCTAssertEqual(h.config.state.expires, -1)
  }

  func testTheNewTokenIsSavedBeforeTheAuthorizationEventIsEmitted() throws {
    let h = ServiceHarness()
    let order = AuthLog()
    h.config.log = order
    h.events.log = order
    h.transport.script(ok(#"{"access_token":"AT-new"}"#))
    _ = try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000)
    XCTAssertEqual(order.items, ["save", "auth:true"])
  }

  func testANon2xxRefreshFailsWithAnHttpCodeAndSavesNothing() throws {
    for status in [400, 401, 500] {
      let h = ServiceHarness()
      h.transport.script(scriptReply(status, body: #"{"access_token":"AT-never"}"#))
      XCTAssertFalse(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000), "status \(status)")
      XCTAssertTrue(h.config.writes.isEmpty, "status \(status)")
      let e = try XCTUnwrap(h.events.list.first)
      XCTAssertEqual(h.events.list.count, 1)
      XCTAssertFalse(e.success)
      XCTAssertEqual(e.status, status)
      XCTAssertEqual(e.error, "HTTP_\(status)")
      XCTAssertNil(e.response)
    }
  }

  func testANetworkFailureReportsNetwork() throws {
    let h = ServiceHarness()
    h.transport.script(scriptReply(0))
    XCTAssertFalse(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000))
    let e = try XCTUnwrap(h.events.list.first)
    XCTAssertFalse(e.success)
    XCTAssertEqual(e.status, 0)
    XCTAssertEqual(e.error, "NETWORK")
  }

  func testATransportExceptionReportsNetworkToo() throws {
    let h = ServiceHarness()
    h.transport.script(.failure(AuthBoom()))
    XCTAssertFalse(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000))
    XCTAssertEqual(h.events.list.first?.error, "NETWORK")
  }

  func testEveryRedirectIsRefusedAndNeverFollowed() throws {
    for status in [301, 302, 303, 307, 308] {
      let h = ServiceHarness()
      h.transport.script(scriptReply(status, location: "https://auth.example.com/elsewhere"))
      XCTAssertFalse(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000), "status \(status)")
      XCTAssertEqual(h.transport.requests.count, 1, "status \(status)")
      let e = try XCTUnwrap(h.events.list.first)
      XCTAssertFalse(e.success)
      XCTAssertEqual(e.status, status)
      XCTAssertEqual(e.error, "REDIRECT_REFUSED")
    }
  }

  func testA2xxWithoutAUsableTokenReportsSuccessWithNoTokenAndFails() throws {
    for body in [#"{"hello":"world"}"#, #"{"access_token":""}"#, "not json", ""] {
      let h = ServiceHarness()
      h.transport.script(ok(body))
      XCTAssertFalse(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000))
      XCTAssertTrue(h.config.writes.isEmpty)
      let e = try XCTUnwrap(h.events.list.first)
      XCTAssertEqual(h.events.list.count, 1)
      XCTAssertTrue(e.success)
      XCTAssertEqual(e.status, 200)
      XCTAssertEqual(e.error, "NO_TOKEN")
    }
  }

  func testTheEventResponseHasEveryStringUnderATokenLikeKeyReplaced() throws {
    let h = ServiceHarness()
    h.transport.script(
      ok(
        #"{"access_token":"AT-new","refresh_token":"RT-new","token_type":"Bearer","user":{"id":"u-77","idToken":"ID-new"},"expires_in":3600}"#
      ))
    _ = try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000)
    let expected: RuntimePayload = .object([
      "access_token": .string("[REDACTED]"),
      "refresh_token": .string("[REDACTED]"),
      "token_type": .string("[REDACTED]"),
      "user": .object(["id": .string("u-77"), "idToken": .string("[REDACTED]")]),
      "expires_in": .int(3600),
    ])
    same("event response", expected, h.events.list[0].response)
  }

  func testAnyOtherStringHoldingAKnownTokenIsRedactedInTheEventResponse() throws {
    let h = ServiceHarness()
    h.transport.script(ok(#"{"access_token":"AT-new","note":"issued AT-new and replaced AT-old"}"#))
    _ = try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000)
    guard case .object(let response)? = h.events.list.first?.response else { return XCTFail("no response") }
    same("note", RuntimePayload.string("issued [REDACTED] and replaced [REDACTED]"), response["note"])
  }

  func testAStoreFailureWhileSavingDoesNotCountAsARefresh() throws {
    let diag = CapturingDiag()
    let h = ServiceHarness(diag: diag)
    h.config.casFailure = AuthBoom()
    h.transport.script(ok(#"{"access_token":"AT-new"}"#))
    XCTAssertFalse(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000))
    same("access token", "AT-old", h.config.state.accessToken)
    XCTAssertTrue(diag.lines.contains { $0.contains("authSaveFailed") })
  }

  func testCancellationDuringTheRefreshPropagatesAndReleasesTheLock() throws {
    let h = ServiceHarness()
    h.transport.script(.failure(CancellationError()))
    XCTAssertThrowsError(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000)) {
      XCTAssertTrue($0 is CancellationError)
    }
    h.transport.script(ok(#"{"access_token":"AT-new"}"#))
    XCTAssertTrue(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000))
  }

  func testCancellationWhileSavingPropagatesAndReleasesTheLock() throws {
    let h = ServiceHarness()
    h.transport.script(ok(#"{"access_token":"AT-new"}"#))
    h.config.casFailure = CancellationError()
    XCTAssertThrowsError(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000)) {
      XCTAssertTrue($0 is CancellationError)
    }
    h.config.casFailure = nil
    h.transport.script(ok(#"{"access_token":"AT-new"}"#))
    XCTAssertTrue(try h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000))
  }

  func testConcurrentRefreshesAreSerializedAndTheSecondUsesTheFirstResult() throws {
    let h = ServiceHarness()
    let inside = DispatchSemaphore(value: 0)
    let release = DispatchSemaphore(value: 0)
    h.transport.handler = { _ in
      inside.signal()
      _ = release.wait(timeout: .now() + 5)
      return HttpResponse(status: 200, body: #"{"access_token":"AT-new","refresh_token":"RT-new"}"#)
    }
    let results = AuthLog()
    let done = DispatchGroup()
    func spawn() {
      done.enter()
      Thread.detachNewThread {
        let ok = (try? h.service.refreshAfter(rejectedToken: "AT-old", timeoutMs: 1000)) ?? false
        results.add("\(ok)")
        done.leave()
      }
    }
    spawn()
    XCTAssertEqual(inside.wait(timeout: .now() + 5), .success)
    spawn()
    Thread.sleep(forTimeInterval: 0.1)
    XCTAssertEqual(h.transport.requests.count, 1, "second refresh must wait for the lock")
    release.signal()
    XCTAssertEqual(done.wait(timeout: .now() + 5), .success)
    XCTAssertEqual(results.items, ["true", "true"])
    XCTAssertEqual(h.transport.requests.count, 1)
    XCTAssertEqual(h.events.list.count, 1)
  }

  // MARK: proactive refresh (decision 3)

  func testProactiveRefreshDoesNothingWhenRefreshIsNotConfigured() throws {
    let h = ServiceHarness(authState(expires: nowS - 100, url: ""))
    XCTAssertFalse(try h.service.refreshIfNeeded(timeoutMs: 1000))
    XCTAssertTrue(h.transport.requests.isEmpty)
  }

  func testProactiveRefreshDoesNothingWhenTheExpiryIsUnknown() throws {
    for expires: Int64 in [-1, 0] {
      let h = ServiceHarness(authState(expires: expires))
      XCTAssertFalse(try h.service.refreshIfNeeded(timeoutMs: 1000), "expires \(expires)")
      XCTAssertTrue(h.transport.requests.isEmpty)
    }
  }

  func testProactiveRefreshWaitsUntilSixtySecondsBeforeExpiry() throws {
    let h = ServiceHarness(authState(expires: nowS + 61))
    XCTAssertFalse(try h.service.refreshIfNeeded(timeoutMs: 1000))
    XCTAssertTrue(h.transport.requests.isEmpty)
  }

  func testProactiveRefreshStartsExactlySixtySecondsBeforeExpiry() throws {
    let h = ServiceHarness(authState(expires: nowS + 60))
    h.transport.script(ok(#"{"access_token":"AT-new","expires_in":3600}"#))
    XCTAssertTrue(try h.service.refreshIfNeeded(timeoutMs: 1000))
    XCTAssertEqual(h.transport.requests.count, 1)
    same("access token", "AT-new", h.config.state.accessToken)
  }

  func testProactiveRefreshRunsForAnAlreadyExpiredToken() throws {
    let h = ServiceHarness(authState(expires: nowS - 1000))
    h.transport.script(ok(#"{"access_token":"AT-new"}"#))
    XCTAssertTrue(try h.service.refreshIfNeeded(timeoutMs: 1000))
    XCTAssertEqual(h.transport.requests.count, 1)
  }

  func testAFailedProactiveRefreshStillCountsAsAttemptedAndKeepsTheOldToken() throws {
    let h = ServiceHarness(authState(expires: nowS - 1))
    h.transport.script(scriptReply(500))
    XCTAssertTrue(try h.service.refreshIfNeeded(timeoutMs: 1000))
    same("access token", "AT-old", h.config.state.accessToken)
    XCTAssertEqual(h.events.list.first?.error, "HTTP_500")
  }

  func testASecondProactiveCheckAfterASuccessfulRefreshDoesNotRefreshAgain() throws {
    let h = ServiceHarness(authState(expires: nowS - 1))
    h.transport.script(ok(#"{"access_token":"AT-new","expires_in":3600}"#))
    XCTAssertTrue(try h.service.refreshIfNeeded(timeoutMs: 1000))
    XCTAssertFalse(try h.service.refreshIfNeeded(timeoutMs: 1000))
    XCTAssertEqual(h.transport.requests.count, 1)
  }

  func testTheClockDecidesWhetherTheTokenIsDue() throws {
    let h = ServiceHarness(authState(expires: nowS + 3600))
    XCTAssertFalse(try h.service.refreshIfNeeded(timeoutMs: 1000))
    h.now = (nowS + 3600 - 30) * 1000
    h.transport.script(ok(#"{"access_token":"AT-new"}"#))
    XCTAssertTrue(try h.service.refreshIfNeeded(timeoutMs: 1000))
  }

  func testAuthStateReadsTheGroupFromAConfig() throws {
    let incoming: [String: RuntimePayload] = [
      "authorization": .object([
        "strategy": .string("SAS"), "accessToken": .string("AT-cfg"), "refreshToken": .string("RT-cfg"),
        "refreshUrl": .string(refreshUrl0), "refreshPayload": .object(["t": .string("{refreshToken}")]),
        "refreshHeaders": .object(["X": .string("1")]), "expires": .int(1_900_000_000),
      ])
    ]
    let config = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .android), incoming: incoming, reset: true, platform: .android
    ).current
    let state = AuthState.from(config: config)
    same(
      "state",
      AuthState(
        strategy: "SAS", accessToken: "AT-cfg", refreshToken: "RT-cfg", refreshUrl: refreshUrl0,
        refreshPayload: ["t": "{refreshToken}"], refreshHeaders: ["X": "1"], expires: 1_900_000_000), state)
    XCTAssertTrue(state.canRefresh)
    let defaults = AuthState.from(config: ConfigNormalizer.defaults(platform: .ios))
    same("defaults", AuthState(), defaults)
    XCTAssertFalse(defaults.canRefresh)
  }
}
