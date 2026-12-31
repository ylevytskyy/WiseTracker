import XCTest

@testable import WiseTrackerCore

private final class MemoryConfigStore: ConfigStorePort, @unchecked Sendable {
  var savedConfig: NormalizedConfig?
  var saveConfigCalls = 0
  var failSave = false

  func loadConfig() -> ConfigLoadResult { savedConfig.map { .loaded($0) } ?? .notFound }

  func saveConfig(_ config: NormalizedConfig) throws {
    if failSave { throw AuthBoom() }
    saveConfigCalls += 1
    savedConfig = config
  }

  func loadRuntimeFlags() -> RuntimeFlags? { nil }
  func saveRuntimeFlags(_ flags: RuntimeFlags) throws {}
}

private func offMain<T: Sendable>(_ body: @escaping @Sendable () throws -> T) async throws -> T {
  try await withCheckedThrowingContinuation { continuation in
    DispatchQueue.global().async { continuation.resume(with: Result { try body() }) }
  }
}

private func tokens(_ config: NormalizedConfig?) -> [String] {
  guard let config else { return [] }
  let s = AuthState.from(config: config)
  return [s.accessToken, s.refreshToken, "\(s.expires)"]
}

@MainActor
final class RuntimeAuthorizationTests: XCTestCase {
  private func makeRuntime(
    queue: TrackingCommandQueue = TrackingCommandQueue(), store: MemoryConfigStore = MemoryConfigStore()
  ) async throws -> TrackingRuntimeCore {
    let runtime = TrackingRuntimeCore(platform: .ios, queue: queue, configStore: store)
    _ = try await runtime.setConfig([
      "authorization": .object([
        "accessToken": .string("AT-app"), "refreshToken": .string("RT-app"),
        "refreshUrl": .string("https://auth.example.com/r"),
        "refreshPayload": .object(["refresh_token": .string("{refreshToken}")]),
      ])
    ])
    return runtime
  }

  func testCompareAndSwapWritesAndPersistsWhenBothTokensMatch() async throws {
    let store = MemoryConfigStore()
    let runtime = try await makeRuntime(store: store)
    let before = store.saveConfigCalls

    let wrote = try await runtime.compareAndSwapAuthorization(
      expectedAccess: "AT-app", expectedRefresh: "RT-app", access: "AT-new", refresh: "RT-new", expires: 1_900_000_000)

    XCTAssertTrue(wrote)
    XCTAssertEqual(tokens(runtime.currentConfig), ["AT-new", "RT-new", "1900000000"])
    XCTAssertEqual(tokens(store.savedConfig), ["AT-new", "RT-new", "1900000000"])
    XCTAssertEqual(store.saveConfigCalls, before + 1)
    // The rest of the authorization group is untouched.
    XCTAssertEqual(AuthState.from(config: runtime.currentConfig).refreshUrl, "https://auth.example.com/r")
  }

  func testCompareAndSwapKeepsTheAppsTokenWhenSetConfigChangedTheAccessToken() async throws {
    let store = MemoryConfigStore()
    let runtime = try await makeRuntime(store: store)
    _ = try await runtime.setConfig(["authorization": .object(["accessToken": .string("AT-app2")])])
    let before = store.saveConfigCalls

    let wrote = try await runtime.compareAndSwapAuthorization(
      expectedAccess: "AT-app", expectedRefresh: "RT-app", access: "AT-new", refresh: "RT-new", expires: 5)

    XCTAssertFalse(wrote)
    XCTAssertEqual(tokens(runtime.currentConfig), ["AT-app2", "RT-app", "-1"])
    XCTAssertEqual(tokens(store.savedConfig), ["AT-app2", "RT-app", "-1"])
    XCTAssertEqual(store.saveConfigCalls, before)
  }

  func testCompareAndSwapKeepsTheAppsTokenWhenOnlyTheRefreshTokenChanged() async throws {
    let runtime = try await makeRuntime()
    _ = try await runtime.setConfig(["authorization": .object(["refreshToken": .string("RT-app2")])])

    let wrote = try await runtime.compareAndSwapAuthorization(
      expectedAccess: "AT-app", expectedRefresh: "RT-app", access: "AT-new", refresh: "RT-new", expires: 5)

    XCTAssertFalse(wrote)
    XCTAssertEqual(tokens(runtime.currentConfig), ["AT-app", "RT-app2", "-1"])
  }

  func testCompareAndSwapComparesFullValuesNotPrefixes() async throws {
    let runtime = try await makeRuntime()
    let wrote = try await runtime.compareAndSwapAuthorization(
      expectedAccess: "AT-ap", expectedRefresh: "RT-app", access: "AT-new", refresh: "RT-new", expires: 5)
    XCTAssertFalse(wrote)
    XCTAssertEqual(tokens(runtime.currentConfig).first, "AT-app")
  }

  func testCompareAndSwapPropagatesAStoreFailureAndKeepsTheOldTokens() async throws {
    let store = MemoryConfigStore()
    let runtime = try await makeRuntime(store: store)
    store.failSave = true
    do {
      _ = try await runtime.compareAndSwapAuthorization(
        expectedAccess: "AT-app", expectedRefresh: "RT-app", access: "AT-new", refresh: "RT-new", expires: 5)
      XCTFail("expected a throw")
    } catch {}
    XCTAssertEqual(tokens(runtime.currentConfig).first, "AT-app")
  }

  func testAdapterReadsTheAuthorizationGroupFromTheRuntimeOffTheMainThread() async throws {
    let runtime = try await makeRuntime()
    let port = RuntimeAuthConfigPort(runtime: runtime)
    let state = try await offMain { try port.read() }
    XCTAssertEqual(state.accessToken, "AT-app")
    XCTAssertEqual(state.refreshToken, "RT-app")
    XCTAssertEqual(state.refreshUrl, "https://auth.example.com/r")
    XCTAssertTrue(state.canRefresh)
  }

  func testAdapterCompareAndSwapFromTheWorkerThreadWritesAndDoesNotDeadlock() async throws {
    let store = MemoryConfigStore()
    let runtime = try await makeRuntime(store: store)
    let port = RuntimeAuthConfigPort(runtime: runtime)
    let wrote = try await offMain {
      try port.compareAndSwap(
        expectedAccessToken: "AT-app", expectedRefreshToken: "RT-app", accessToken: "AT-new", refreshToken: "RT-new",
        expiresAtSeconds: 42)
    }
    XCTAssertTrue(wrote)
    XCTAssertEqual(tokens(store.savedConfig), ["AT-new", "RT-new", "42"])
  }

  func testAdapterCompareAndSwapReportsAMismatchAsFalse() async throws {
    let runtime = try await makeRuntime()
    let port = RuntimeAuthConfigPort(runtime: runtime)
    let wrote = try await offMain {
      try port.compareAndSwap(
        expectedAccessToken: "other", expectedRefreshToken: "RT-app", accessToken: "AT-new", refreshToken: "RT-new",
        expiresAtSeconds: 42)
    }
    XCTAssertFalse(wrote)
    XCTAssertEqual(tokens(runtime.currentConfig).first, "AT-app")
  }

  func testAdapterRefusesToWaitOnTheMainThread() async throws {
    let runtime = try await makeRuntime()
    let port = RuntimeAuthConfigPort(runtime: runtime)
    XCTAssertThrowsError(
      try port.compareAndSwap(
        expectedAccessToken: "AT-app", expectedRefreshToken: "RT-app", accessToken: "AT-new", refreshToken: "RT-new",
        expiresAtSeconds: 42))
    XCTAssertEqual(tokens(runtime.currentConfig).first, "AT-app")
  }

  func testAdapterTimesOutWhenTheRuntimeQueueIsBusyAndTheLateWriteStillLands() async throws {
    let queue = TrackingCommandQueue()
    let store = MemoryConfigStore()
    let runtime = try await makeRuntime(queue: queue, store: store)
    let port = RuntimeAuthConfigPort(runtime: runtime, waitMs: 150)
    let blocker = Task { try await queue.enqueue { try await Task.sleep(nanoseconds: 700_000_000) } }
    try await Task.sleep(nanoseconds: 50_000_000)

    let started = Date()
    do {
      _ = try await offMain {
        try port.compareAndSwap(
          expectedAccessToken: "AT-app", expectedRefreshToken: "RT-app", accessToken: "AT-new",
          refreshToken: "RT-new", expiresAtSeconds: 42)
      }
      XCTFail("expected a timeout")
    } catch {}
    XCTAssertLessThan(Date().timeIntervalSince(started), 0.6)

    _ = try await blocker.value
    _ = try await runtime.getState()  // the late write has had its turn
    XCTAssertEqual(tokens(runtime.currentConfig).first, "AT-new")
    XCTAssertEqual(tokens(store.savedConfig).first, "AT-new")
  }

  func testEventPayloadHasSuccessAndStatusAndOnlyThePartsThatArePresent() {
    let failure = AuthorizationEventPayload.make(
      AuthorizationEvent(success: false, status: 401, response: nil, error: "HTTP_401"))
    XCTAssertEqual(failure, .object(["success": .bool(false), "status": .int(401), "error": .string("HTTP_401")]))

    let ok = AuthorizationEventPayload.make(
      AuthorizationEvent(
        success: true, status: 200, response: .object(["access_token": .string("[REDACTED]")]), error: nil))
    XCTAssertEqual(
      ok,
      .object([
        "success": .bool(true), "status": .int(200),
        "response": .object(["access_token": .string("[REDACTED]")]),
      ]))
  }

  func testEventSinkEmitsAnAuthorizationEventWhoseResponseBridgesToJS() async throws {
    let runtime = try await makeRuntime()
    var delivered: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { delivered.append($0) }
    _ = try await runtime.ready(bridgeId: "b1", config: ["reset": .bool(false)])
    let sink = RuntimeAuthorizationEventSink(runtime: runtime)
    let event = AuthorizationEvent(
      success: true, status: 200, response: .object(["data": .object(["token": .string("[REDACTED]")])]),
      error: nil)

    try await offMain { sink.authorization(event) }
    for _ in 0..<50 where delivered.isEmpty { try await Task.sleep(nanoseconds: 20_000_000) }

    XCTAssertEqual(delivered.count, 1)
    XCTAssertEqual(delivered.first?.name, "authorization")
    let js = delivered.first?.payload.toAny() as? [String: Any]
    XCTAssertEqual(js?["success"] as? Bool, true)
    XCTAssertEqual(js?["status"] as? Int, 200)
    XCTAssertNil(js?["error"])
    let token = ((js?["response"] as? [String: Any])?["data"] as? [String: Any])?["token"] as? String
    XCTAssertEqual(token, "[REDACTED]")
  }

  func testServiceRefreshThroughTheRuntimeAdapterSavesTheNewTokensEncryptedAndEmitsOnce() async throws {
    let store = MemoryConfigStore()
    let runtime = try await makeRuntime(store: store)
    let transport = ScriptedTransport()
    transport.script(
      scriptReply(200, body: #"{"access_token":"AT-fresh","refresh_token":"RT-fresh","expires_in":3600}"#))
    var delivered: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { delivered.append($0) }
    _ = try await runtime.ready(bridgeId: "b1", config: ["reset": .bool(false)])
    let service = AuthorizationService(
      config: RuntimeAuthConfigPort(runtime: runtime), transport: transport, clockMs: { 1_000_000 },
      events: RuntimeAuthorizationEventSink(runtime: runtime))

    let retry = try await offMain { try service.refreshAfter(rejectedToken: "AT-app", timeoutMs: 1000) }
    for _ in 0..<50 where delivered.isEmpty { try await Task.sleep(nanoseconds: 20_000_000) }

    XCTAssertTrue(retry)
    XCTAssertEqual(tokens(store.savedConfig), ["AT-fresh", "RT-fresh", "4600"])
    XCTAssertEqual(delivered.filter { $0.name == "authorization" }.count, 1)
  }

  func testServiceKeepsTheTokenTheAppSetDuringASlowRefresh() async throws {
    let runtime = try await makeRuntime()
    let transport = ScriptedTransport()
    transport.handler = { _ in
      // The app calls setConfig while the refresh request is in flight.
      let done = DispatchSemaphore(value: 0)
      Task { @MainActor in
        _ = try? await runtime.setConfig(["authorization": .object(["accessToken": .string("AT-from-app")])])
        done.signal()
      }
      _ = done.wait(timeout: .now() + 5)
      return HttpResponse(status: 200, body: #"{"access_token":"AT-fresh","refresh_token":"RT-fresh"}"#)
    }
    let service = AuthorizationService(
      config: RuntimeAuthConfigPort(runtime: runtime), transport: transport, clockMs: { 0 },
      events: RuntimeAuthorizationEventSink(runtime: runtime))

    let retry = try await offMain { try service.refreshAfter(rejectedToken: "AT-app", timeoutMs: 1000) }

    XCTAssertTrue(retry)
    XCTAssertEqual(tokens(runtime.currentConfig), ["AT-from-app", "RT-app", "-1"])
  }
}
