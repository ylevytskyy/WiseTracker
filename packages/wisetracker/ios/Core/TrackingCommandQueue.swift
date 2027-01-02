import Foundation

/// Why a native entry point woke up and requested state restoration.
public enum EntryReason: String, Sendable, Equatable, Codable {
  case appLaunch
  case jsReady
  case serviceRestart
  case boot
  case geofence
  case activity
  case alarm
  case backgroundFetch
  case manual
}

/// Serial async command queue that executes every operation on the MainActor and awaits its
/// completion before starting the next queued operation.
public final class TrackingCommandQueue: @unchecked Sendable {
  private let lock = NSLock()
  private var tail: Task<Void, Never>?

  public init() {}

  /// Runs on the actor of its caller up to the point where the operation is in the queue. Otherwise it would leave that
  /// actor first, and calls made one after another could swap places.
  public func enqueue<T: Sendable>(
    isolation: isolated (any Actor)? = #isolation,
    _ operation: @escaping @MainActor () async throws -> T
  ) async throws -> T {
    let task: Task<T, Error> = lock.withLock {
      let previous = tail
      let next = Task<T, Error> { @MainActor in
        await previous?.value
        return try await operation()
      }
      tail = Task<Void, Never> { @MainActor in
        _ = try? await next.value
      }
      return next
    }
    return try await task.value
  }

  /// Like `enqueue` for a caller that does not wait: the operation is in the queue before this returns.
  public func post(_ operation: @escaping @MainActor () -> Void) {
    lock.withLock {
      let previous = tail
      tail = Task<Void, Never> { @MainActor in
        await previous?.value
        operation()
      }
    }
  }
}

/// Native-authoritative runtime shell that serializes all commands and repeatable `restore(reason)`
/// entry points through a single `TrackingCommandQueue`.
@MainActor
public final class TrackingRuntimeShell<State: Sendable> {
  public let queue: TrackingCommandQueue
  private let onRestore: @MainActor (EntryReason) async throws -> State

  public private(set) var isRestored: Bool = false
  public private(set) var lastEntryReason: EntryReason?

  public init(
    queue: TrackingCommandQueue = TrackingCommandQueue(),
    onRestore: @escaping @MainActor (EntryReason) async throws -> State
  ) {
    self.queue = queue
    self.onRestore = onRestore
  }

  public func restore(_ reason: EntryReason) async throws -> State {
    try await queue.enqueue { [self] in
      let state = try await self.onRestore(reason)
      self.isRestored = true
      self.lastEntryReason = reason
      return state
    }
  }

  public func enqueue<T: Sendable>(
    _ operation: @escaping @MainActor () async throws -> T
  ) async throws -> T {
    try await queue.enqueue(operation)
  }
}
