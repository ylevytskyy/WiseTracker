import Foundation

/// The debug-build geofence injection of the transition matrix (scripts/geofence-matrix.sh). Release builds compile it out
/// and the module function rejects. The rules live in `DebugGeofenceInjection` (Core), which also rejects when `available` is false.
enum DebugGeofence {
  static var available: Bool {
    #if DEBUG
      return true
    #else
      return false
    #endif
  }

  struct Target: DebugGeofenceTarget, @unchecked Sendable {
    let runtime: GeofenceRuntime
    let db: TrackingDatabase

    func transition(_ t: GeofenceNativeTransition, done: @escaping @Sendable () -> Void) { runtime.onTransition(t, done: done) }

    func fix(_ fix: GeofenceFix) { runtime.onFix(fix) }

    func pendingCount() -> Int { ((try? db.activeTransitionRows()) ?? []).filter { $0.stored.entryState == 2 }.count }
  }
}
