import Foundation

/// The runtime's `AuthConfigPort` (slice 8.3b). `AuthConfigPort` is synchronous and runs on the sync worker thread, but
/// the runtime serializes its config on the main actor. So `read` hops to the main thread for a moment, and
/// `compareAndSwap` queues `compareAndSwapAuthorization` on the runtime's own queue and waits for it with a bound
/// (`waitMs`). It never waits on the main thread (it throws instead). A write whose wait ran out still lands when its
/// turn comes: it is compare-and-swap guarded, and dropping it would lose a rotated refresh token (same as Android).
public final class RuntimeAuthConfigPort: AuthConfigPort, @unchecked Sendable {
  public enum PortError: Error, Equatable {
    case onMainThread
    case timedOut
  }

  private final class Outcome: @unchecked Sendable {
    private let lock = NSLock()
    private var result: Result<Bool, Error>?

    func finish(_ value: Result<Bool, Error>) {
      lock.lock()
      result = value
      lock.unlock()
    }

    var value: Result<Bool, Error>? {
      lock.lock()
      defer { lock.unlock() }
      return result
    }
  }

  private let provider: @Sendable () -> TrackingRuntimeCore
  private let waitMs: Int

  public convenience init(runtime: TrackingRuntimeCore, waitMs: Int = 10_000) {
    self.init(runtime: { runtime }, waitMs: waitMs)
  }

  /// `runtime` is resolved at each use, so creating the port never touches the main thread.
  public init(runtime: @escaping @Sendable () -> TrackingRuntimeCore, waitMs: Int = 10_000) {
    self.provider = runtime
    self.waitMs = waitMs
  }

  public func read() throws -> AuthState {
    let runtime = provider()
    let config: NormalizedConfig
    if Thread.isMainThread {
      config = MainActor.assumeIsolated { runtime.currentConfig }
    } else {
      config = DispatchQueue.main.sync { MainActor.assumeIsolated { runtime.currentConfig } }
    }
    return AuthState.from(config: config)
  }

  public func compareAndSwap(
    expectedAccessToken: String, expectedRefreshToken: String, accessToken: String, refreshToken: String,
    expiresAtSeconds: Int64
  ) throws -> Bool {
    // Waiting here would stall the queue the write needs.
    if Thread.isMainThread { throw PortError.onMainThread }
    let runtime = provider()
    let outcome = Outcome()
    let done = DispatchSemaphore(value: 0)
    Task {
      do {
        let wrote = try await runtime.compareAndSwapAuthorization(
          expectedAccess: expectedAccessToken, expectedRefresh: expectedRefreshToken, access: accessToken,
          refresh: refreshToken, expires: expiresAtSeconds)
        outcome.finish(.success(wrote))
      } catch {
        outcome.finish(.failure(error))
      }
      done.signal()
    }
    if done.wait(timeout: .now() + .milliseconds(max(waitMs, 1))) == .timedOut {
      // The write may have finished in the instant after the timeout.
      if let late = outcome.value { return try late.get() }
      throw PortError.timedOut
    }
    return try outcome.value!.get()
  }
}

/// The `authorization` event payload for JS (decision 8): `{ success, status, response?, error? }`, with `response`
/// and `error` only when present. `response` is already redacted by the service.
public enum AuthorizationEventPayload {
  public static func make(_ event: AuthorizationEvent) -> RuntimePayload {
    var out: [String: RuntimePayload] = ["success": .bool(event.success), "status": .int(event.status)]
    if let response = event.response { out["response"] = response }
    if let error = event.error { out["error"] = .string(error) }
    return .object(out)
  }
}

/// Sends the service's `authorization` events to the runtime's bridge, hopping to the main thread (where the runtime
/// lives) from the sync worker.
public final class RuntimeAuthorizationEventSink: AuthorizationEventSink, @unchecked Sendable {
  private let provider: @Sendable () -> TrackingRuntimeCore

  public convenience init(runtime: TrackingRuntimeCore) { self.init(runtime: { runtime }) }

  /// `runtime` is resolved on the main thread when an event is sent.
  public init(runtime: @escaping @Sendable () -> TrackingRuntimeCore) { self.provider = runtime }

  public func authorization(_ event: AuthorizationEvent) {
    let provider = self.provider
    let payload = AuthorizationEventPayload.make(event)
    DispatchQueue.main.async {
      MainActor.assumeIsolated { provider().emitEvent(name: "authorization", payload: payload) }
    }
  }
}
