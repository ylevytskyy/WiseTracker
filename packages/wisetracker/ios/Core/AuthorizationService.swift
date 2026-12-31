import Foundation

/// The `authorization` config group, read as one snapshot.
public struct AuthState: Sendable, Equatable {
  public var strategy: String
  public var accessToken: String
  public var refreshToken: String
  public var refreshUrl: String
  public var refreshPayload: [String: String]
  public var refreshHeaders: [String: String]?
  public var expires: Int64

  public init(
    strategy: String = "JWT", accessToken: String = "", refreshToken: String = "", refreshUrl: String = "",
    refreshPayload: [String: String] = [:], refreshHeaders: [String: String]? = nil, expires: Int64 = -1
  ) {
    self.strategy = strategy
    self.accessToken = accessToken
    self.refreshToken = refreshToken
    self.refreshUrl = refreshUrl
    self.refreshPayload = refreshPayload
    self.refreshHeaders = refreshHeaders
    self.expires = expires
  }

  /// Refresh is configured when the URL, the refresh token and a payload are all set (decision 3).
  public var canRefresh: Bool {
    !AuthText.isBlank(refreshUrl) && !AuthText.isBlank(refreshToken) && !refreshPayload.isEmpty
  }

  /// Reads the group from a normalized config; a missing or malformed value reads as its default.
  public static func from(config: NormalizedConfig) -> AuthState {
    func string(_ key: String, _ fallback: String) -> String {
      if case .string(let s) = config.value(at: key) { return s }
      return fallback
    }
    func strings(_ key: String) -> [String: String]? {
      guard case .object(let dict) = config.value(at: key) else { return nil }
      var out: [String: String] = [:]
      for (k, v) in dict { if case .string(let s) = v { out[k] = s } }
      return out
    }
    var expires: Int64 = -1
    switch config.value(at: "authorization.expires") {
    case .int(let i): expires = Int64(i)
    case .double(let d): if d.isFinite && abs(d) < 9.0e15 { expires = Int64(d) }
    default: break
    }
    return AuthState(
      strategy: string("authorization.strategy", "JWT"),
      accessToken: string("authorization.accessToken", ""),
      refreshToken: string("authorization.refreshToken", ""),
      refreshUrl: string("authorization.refreshUrl", ""),
      refreshPayload: strings("authorization.refreshPayload") ?? [:],
      refreshHeaders: strings("authorization.refreshHeaders"),
      expires: expires)
  }
}

/// Reads the authorization config and writes refreshed tokens back (the platform's encrypted store).
public protocol AuthConfigPort: AnyObject {
  func read() throws -> AuthState

  /// Stores the new tokens and expiry only if the stored access and refresh tokens still equal the expected ones
  /// (full values), as one atomic step. Returns whether it wrote.
  func compareAndSwap(
    expectedAccessToken: String, expectedRefreshToken: String, accessToken: String, refreshToken: String,
    expiresAtSeconds: Int64
  ) throws -> Bool
}

/// What the `authorization` event carries (decision 8). `response` is already redacted.
public struct AuthorizationEvent: Sendable, Equatable {
  public var success: Bool
  public var status: Int
  public var response: RuntimePayload?
  public var error: String?

  public init(success: Bool, status: Int, response: RuntimePayload? = nil, error: String? = nil) {
    self.success = success
    self.status = status
    self.response = response
    self.error = error
  }
}

public protocol AuthorizationEventSink: AnyObject {
  func authorization(_ event: AuthorizationEvent)
}

/// Serializes refreshes. A platform may back it with a cross-process lock.
public protocol RefreshLockPort: AnyObject {
  func withLock<T>(_ body: () throws -> T) rethrows -> T
}

public final class InProcessRefreshLock: RefreshLockPort, @unchecked Sendable {
  private let lock = NSRecursiveLock()

  public init() {}

  public func withLock<T>(_ body: () throws -> T) rethrows -> T {
    lock.lock()
    defer { lock.unlock() }
    return try body()
  }
}

/// Masks secrets in diagnostics lines. The secrets are read each time, so a rotated token is covered too.
public final class RedactingDiagSink: DiagSink, @unchecked Sendable {
  private let inner: DiagSink
  private let secrets: () -> [String]

  public init(_ inner: DiagSink, secrets: @escaping () -> [String]) {
    self.inner = inner
    self.secrets = secrets
  }

  public func log(_ line: String) {
    inner.log(SecretRedactor.redact(line, secrets: secrets()))
  }
}

/// Refreshes the access token (slice 8.3). One refresh at a time (`lock`); the tokens it stores are written with a
/// compare-and-swap on the full values it started from, so a token the app set meanwhile is never overwritten.
/// `clockMs` is wall-clock time in Unix milliseconds. Nothing here logs or emits a token, a header value, a
/// payload or a response body.
public final class AuthorizationService: @unchecked Sendable {
  private static let leadSeconds: Int64 = 60
  private static let minSecretValue = 8
  private static let maxSeen = 32
  private static let benignHeaders: Set<String> = ["content-type", "accept", "user-agent"]

  private let config: AuthConfigPort
  private let transport: HttpTransportPort
  private let clockMs: () -> Int64
  private let events: AuthorizationEventSink
  private let lock: RefreshLockPort
  private var diag: DiagSink?
  private let seenLock = NSLock()
  private var seen: [String] = []

  public init(
    config: AuthConfigPort, transport: HttpTransportPort, clockMs: @escaping () -> Int64,
    events: AuthorizationEventSink, lock: RefreshLockPort = InProcessRefreshLock(), diag: DiagSink? = nil
  ) {
    self.config = config
    self.transport = transport
    self.clockMs = clockMs
    self.events = events
    self.lock = lock
    self.diag = nil
    self.diag = diag.map { sink in RedactingDiagSink(sink) { [unowned self] in self.knownSecrets() } }
  }

  public func snapshot() throws -> AuthState {
    let state = try config.read()
    remember(state.accessToken)
    remember(state.refreshToken)
    // Static refresh header and payload values may be credentials too (a client secret, an API key).
    for (name, value) in state.refreshHeaders ?? [:] where !Self.benignHeaders.contains(name.lowercased()) {
      rememberStatic(value)
    }
    for value in state.refreshPayload.values { rememberStatic(value) }
    return state
  }

  private func rememberStatic(_ value: String) {
    if value.utf16.count >= Self.minSecretValue && !value.contains("{") { remember(value) }
  }

  /// Refreshes first when the token is within 60 s of its expiry (decision 3). Returns whether a refresh was
  /// attempted, not whether it worked: after a failure the caller still tries the old token.
  public func refreshIfNeeded(timeoutMs: Int) throws -> Bool {
    let state = try snapshot()
    guard state.canRefresh, state.expires > 0 else { return false }
    if clockMs() / 1000 < state.expires - Self.leadSeconds { return false }
    _ = try refreshAfter(rejectedToken: state.accessToken, timeoutMs: timeoutMs)
    return true
  }

  /// Refreshes after `rejectedToken` was refused. Returns whether the upload may be retried: a new token was saved,
  /// or the app's own newer token is in place. The cancellation of the sync worker passes through.
  public func refreshAfter(rejectedToken: String, timeoutMs: Int) throws -> Bool {
    try lock.withLock {
      let before = try snapshot()
      // Someone (the app, or an earlier refresh) already replaced the rejected token.
      if before.accessToken != rejectedToken { return !AuthText.isBlank(before.accessToken) }
      guard before.canRefresh else { return false }
      let request = RefreshRequestBuilder.build(
        refreshUrl: before.refreshUrl, refreshHeaders: before.refreshHeaders, refreshPayload: before.refreshPayload,
        accessToken: before.accessToken, refreshToken: before.refreshToken)
      let response: HttpResponse
      do {
        response = try transport.send(
          method: "POST", url: request.url, headers: request.headers, body: request.body, timeoutMs: timeoutMs)
      } catch is CancellationError {
        throw CancellationError()
      } catch {
        response = HttpResponse(status: 0)
      }
      let status = response.status
      let failure: String?
      if status == 0 {
        failure = "NETWORK"
      } else if (300...399).contains(status) {
        failure = "REDIRECT_REFUSED"
      } else if !(200...299).contains(status) {
        failure = "HTTP_\(status)"
      } else {
        failure = nil
      }
      if let failure {
        emit(AuthorizationEvent(success: false, status: status, response: nil, error: failure))
        return false
      }
      let parsed = try? StrictJson.parse(Array(response.body.utf16))
      let tokens = parsed.map { TokenExtractor.extract(json: $0, nowSeconds: clockMs() / 1000) } ?? ExtractedTokens()
      if let t = tokens.accessToken { remember(t) }
      if let t = tokens.refreshToken { remember(t) }
      let redacted = parsed.map { SecretRedactor.redactResponse($0, secrets: knownSecrets()) }
      guard let newAccess = tokens.accessToken else {
        emit(AuthorizationEvent(success: true, status: status, response: redacted, error: "NO_TOKEN"))
        return false
      }
      var kept = false
      do {
        kept = try config.compareAndSwap(
          expectedAccessToken: before.accessToken, expectedRefreshToken: before.refreshToken,
          accessToken: newAccess, refreshToken: tokens.refreshToken ?? before.refreshToken,
          expiresAtSeconds: tokens.expiresAtSeconds ?? -1)
      } catch is CancellationError {
        throw CancellationError()
      } catch {
        diag?.log("event=authSaveFailed")
      }
      emit(AuthorizationEvent(success: true, status: status, response: redacted, error: nil))
      if kept { return true }
      // The app changed the tokens meanwhile; its newer token wins.
      let current = try config.read().accessToken
      return current != rejectedToken && !AuthText.isBlank(current)
    }
  }

  /// Every secret this service has seen, for masking text: tokens now and before, and static refresh header and payload values of 8 or more characters.
  public func knownSecrets() -> [String] {
    seenLock.lock()
    defer { seenLock.unlock() }
    return seen
  }

  private func emit(_ event: AuthorizationEvent) {
    diag?.log(
      "event=authRefresh success=\(event.success) status=\(event.status) error=\(event.error ?? "none")")
    events.authorization(event)
  }

  private func remember(_ secret: String) {
    if AuthText.isBlank(secret) { return }
    seenLock.lock()
    defer { seenLock.unlock() }
    if !seen.contains(secret) { seen.append(secret) }
    while seen.count > Self.maxSeen { seen.removeFirst() }
  }
}
