import Foundation

/// What the tracking runtime tells the geofence side (slice 10.1c design section 1). Hooks only enqueue; they never
/// block the runtime queue.
public protocol GeofenceRuntimeHooks: AnyObject, Sendable {
  /// A location fix the runtime received.
  func onFix(_ fix: GeofenceFix)
  /// A forced evaluation (enabled, mode, stationary entry, restore, ready, geofence write).
  func onForce()
  /// `stop()`: reset entry states, then remove every user registration.
  func onStopped()
  /// `startGeofences()`: before the motion input, turn the geofence wake source on when over capacity.
  func prepareGeofences() async
}

extension GeofenceRuntimeHooks {
  public func prepareGeofences() async {}
}

/// Connects the runtime hooks and the geofence service's `changed` callback to the coordinator.
public final class GeofenceRuntime: GeofenceRuntimeHooks, @unchecked Sendable {
  private final class HostBox: @unchecked Sendable {
    private let lock = NSLock()
    private var value: GeofenceRuntime?
    func get() -> GeofenceRuntime? { lock.withLock { value } }
    func set(_ v: GeofenceRuntime?) { lock.withLock { value = v } }
  }

  private static let hostBox = HostBox()

  /// The process-wide runtime, set by the platform host. `GeofenceService`'s `changed` callback reads it lazily, so
  /// the service can be created before the coordinator exists.
  public static var host: GeofenceRuntime? {
    get { hostBox.get() }
    set { hostBox.set(newValue) }
  }

  private let coordinator: GeofenceCoordinator
  private let resetStates: @Sendable () async throws -> Void

  /// `resetStates` runs on the geofence worker before `stop()` clears the registrations.
  public init(coordinator: GeofenceCoordinator, resetStates: @escaping @Sendable () async throws -> Void) {
    self.coordinator = coordinator
    self.resetStates = resetStates
  }

  public func onFix(_ fix: GeofenceFix) { coordinator.onFix(fix) }

  /// An OS-style transition handed straight to the coordinator (the debug injection of the device matrix).
  public func onTransition(_ t: GeofenceNativeTransition, done: @escaping @Sendable () -> Void = {}) {
    coordinator.onTransition(t, done: done)
  }

  public func onForce() {
    coordinator.checkTransitions()
    coordinator.request(nil, force: true)
  }

  public func onStopped() { coordinator.stopAndReset(beforeClear: resetStates) }

  public func prepareGeofences() async { await coordinator.prepareGeofenceWakeSource() }

  public func handle(_ change: GeofenceChange) {
    switch change {
    case .changed: onForce()
    case .removedAll: coordinator.removeAll()
    }
  }
}

/// The payload of the `geofenceschange` event: `{on: [geofence objects], off: [identifiers]}`.
public enum GeofenceChangeEvent {
  public static let name = "geofenceschange"

  public static func payload(on: [StoredGeofence], off: [String]) -> RuntimePayload {
    .object([
      "on": .array(on.map { .object(GeofencePayload.of($0)) }),
      "off": .array(off.map { .string($0) }),
    ])
  }
}
