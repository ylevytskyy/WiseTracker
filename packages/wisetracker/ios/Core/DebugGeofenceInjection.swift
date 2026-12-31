import Foundation

/// What the debug injection needs from the geofence runtime; a fake in tests.
public protocol DebugGeofenceTarget: Sendable {
  /// Hands an OS-style transition to the coordinator; `done` runs on the geofence worker when it settled.
  func transition(_ t: GeofenceNativeTransition, done: @escaping @Sendable () -> Void)
  /// Feeds a runtime fix to the coordinator.
  func fix(_ fix: GeofenceFix)
  /// Rows saved as pending exit. Called on the geofence worker, inside `transition`'s done.
  func pendingCount() -> Int
}

public struct DebugGeofenceError: Error, Equatable, Sendable {
  public let code: String
}

/// The debug-build injection of the transition matrix (scripts/geofence-matrix.sh): where the OS cannot produce an input
/// (a poor-accuracy EXIT, an EXIT with no ENTER), the driver injects a transition or a fix placed `distanceM` north of a
/// stored geofence's centre. The coordinates are computed here and never leave native code; the answer is counts only.
/// Platform glue passes `available` (`#if DEBUG`); a release build rejects.
public enum DebugGeofenceInjection {
  public static func run(
    available: Bool, op: String, action: String, distanceM: Double, accuracyM: Double, geofence: StoredGeofence?,
    target: DebugGeofenceTarget, nowMs: Int64, monotonicMs: Int64, done: @escaping @Sendable ([String: Int]) -> Void
  ) throws {
    guard available else { throw DebugGeofenceError(code: "unavailable") }
    guard op == "transition" || op == "fix" else { throw DebugGeofenceError(code: "op") }
    guard distanceM.isFinite, distanceM >= 0 else { throw DebugGeofenceError(code: "distance") }
    guard accuracyM.isFinite, accuracyM > 0 else { throw DebugGeofenceError(code: "accuracy") }
    guard let g = geofence else { throw DebugGeofenceError(code: "geofence") }
    let lat = g.definition.latitude + distanceM / GeoMath.earthRadiusM * 180 / .pi
    let lon = g.definition.longitude
    let answer: @Sendable () -> Void = { done(["ok": 1, "pending": target.pendingCount()]) }
    if op == "fix" {
      target.fix(GeofenceFix(lat: lat, lon: lon, accuracy: accuracyM, monotonicMs: monotonicMs, timeMs: nowMs))
      // The worker runs jobs in order: an empty transition settles after the fix was handled.
      target.transition(GeofenceNativeTransition(requestIds: [], action: .ENTER, fix: nil, receivedAtMs: nowMs), done: answer)
      return
    }
    let a: TAction
    switch action {
    case "ENTER": a = .ENTER
    case "EXIT": a = .EXIT
    case "DWELL": a = .DWELL
    default: throw DebugGeofenceError(code: "action")
    }
    target.transition(
      GeofenceNativeTransition(
        requestIds: [GeofenceRequestId.of(g.id)], action: a, fix: TFix(lat: lat, lon: lon, accuracy: accuracyM, timeMs: nowMs),
        receivedAtMs: nowMs), done: answer)
  }
}
