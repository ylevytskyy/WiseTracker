import Foundation
import XCTest

@testable import WiseTrackerCore

/// Token values never go into a failure message: `same` reports only `what` differs. Use it for anything that
/// holds a token, an Authorization value, a payload or a body.
func same<T: Equatable>(_ what: String, _ expected: T, _ actual: T, file: StaticString = #filePath, line: UInt = #line)
{
  XCTAssertTrue(expected == actual, "\(what) differs (values not shown)", file: file, line: line)
}

let refreshUrl0 = "https://auth.example.com/oauth/refresh"

func authState(
  access: String = "AT-old", refresh: String = "RT-old", expires: Int64 = -1, strategy: String = "JWT",
  url: String = refreshUrl0, payload: [String: String] = ["refresh_token": "{refreshToken}"],
  headers: [String: String]? = nil
) -> AuthState {
  AuthState(
    strategy: strategy, accessToken: access, refreshToken: refresh, refreshUrl: url, refreshPayload: payload,
    refreshHeaders: headers, expires: expires)
}

struct AuthBoom: Error {}

final class AuthLog: @unchecked Sendable {
  private let lock = NSLock()
  private var storage: [String] = []

  func add(_ s: String) {
    lock.lock()
    storage.append(s)
    lock.unlock()
  }

  var items: [String] {
    lock.lock()
    defer { lock.unlock() }
    return storage
  }
}

/// In-memory authorization config with a real compare-and-swap.
final class FakeAuthConfig: AuthConfigPort, @unchecked Sendable {
  struct Write {
    let access: String
    let refresh: String
    let expiresAt: Int64
  }

  private let lock = NSLock()
  private var current: AuthState
  private var written: [Write] = []
  var casFailure: Error?
  var log: AuthLog?

  init(_ state: AuthState) { current = state }

  var state: AuthState {
    get {
      lock.lock()
      defer { lock.unlock() }
      return current
    }
    set {
      lock.lock()
      current = newValue
      lock.unlock()
    }
  }

  var writes: [Write] {
    lock.lock()
    defer { lock.unlock() }
    return written
  }

  func read() throws -> AuthState { state }

  func compareAndSwap(
    expectedAccessToken: String, expectedRefreshToken: String, accessToken: String, refreshToken: String,
    expiresAtSeconds: Int64
  ) throws -> Bool {
    lock.lock()
    defer { lock.unlock() }
    if let failure = casFailure { throw failure }
    guard current.accessToken == expectedAccessToken, current.refreshToken == expectedRefreshToken else {
      return false
    }
    current.accessToken = accessToken
    current.refreshToken = refreshToken
    current.expires = expiresAtSeconds
    written.append(Write(access: accessToken, refresh: refreshToken, expiresAt: expiresAtSeconds))
    log?.add("save")
    return true
  }
}

struct SentRequest {
  let method: String
  let url: String
  let headers: [String: String]
  let body: String
  let timeoutMs: Int
}

enum ScriptStep {
  case response(HttpResponse)
  case failure(Error)
}

func scriptReply(_ status: Int, location: String? = nil, body: String = "") -> ScriptStep {
  .response(HttpResponse(status: status, locationHeader: location, body: body))
}

/// A scripted transport. A failure in the script is thrown; after the script every call answers 200.
final class ScriptedTransport: HttpTransportPort, @unchecked Sendable {
  private let lock = NSLock()
  private var sent: [SentRequest] = []
  private var steps: [ScriptStep] = []
  var handler: ((SentRequest) throws -> HttpResponse)?
  var log: AuthLog?

  var requests: [SentRequest] {
    lock.lock()
    defer { lock.unlock() }
    return sent
  }

  func script(_ items: ScriptStep...) {
    lock.lock()
    steps.append(contentsOf: items)
    lock.unlock()
  }

  func send(method: String, url: String, headers: [String: String], body: String, timeoutMs: Int) throws
    -> HttpResponse
  {
    let request = SentRequest(method: method, url: url, headers: headers, body: body, timeoutMs: timeoutMs)
    lock.lock()
    sent.append(request)
    let step = steps.isEmpty ? nil : steps.removeFirst()
    let handler = self.handler
    lock.unlock()
    log?.add("send:\(url)")
    if let handler { return try handler(request) }
    switch step {
    case .none: return HttpResponse(status: 200)
    case .failure(let error): throw error
    case .response(let response): return response
    }
  }
}

final class AuthEvents: AuthorizationEventSink, @unchecked Sendable {
  private let lock = NSLock()
  private var storage: [AuthorizationEvent] = []
  var log: AuthLog?

  var list: [AuthorizationEvent] {
    lock.lock()
    defer { lock.unlock() }
    return storage
  }

  func authorization(_ event: AuthorizationEvent) {
    lock.lock()
    storage.append(event)
    lock.unlock()
    log?.add("auth:\(event.success)")
  }
}

final class CapturingDiag: DiagSink, @unchecked Sendable {
  private let lock = NSLock()
  private var storage: [String] = []

  var lines: [String] {
    lock.lock()
    defer { lock.unlock() }
    return storage
  }

  func log(_ line: String) {
    lock.lock()
    storage.append(line)
    lock.unlock()
  }
}
