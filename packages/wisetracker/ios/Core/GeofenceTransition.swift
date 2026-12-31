import Foundation

/// A fix for the transition core. `timeMs` is wall time. Usable: finite coordinates in range and a finite accuracy above zero.
public struct TFix: Sendable, Equatable {
  public let lat: Double
  public let lon: Double
  public let accuracy: Double
  public let timeMs: Int64

  public init(lat: Double, lon: Double, accuracy: Double, timeMs: Int64) {
    self.lat = lat
    self.lon = lon
    self.accuracy = accuracy
    self.timeMs = timeMs
  }

  var isUsable: Bool {
    accuracy.isFinite && accuracy > 0 && lat.isFinite && lon.isFinite && lat >= -90 && lat <= 90 && lon >= -180
      && lon <= 180
  }
}

/// A geofence with its saved transition state. `entryState`: 0 OUTSIDE, 1 INSIDE, 2 PENDING_EXIT.
public struct TGeofence: Sendable, Equatable {
  public let lat: Double
  public let lon: Double
  public let radius: Double
  public let notifyOnEntry: Bool
  public let notifyOnExit: Bool
  public let notifyOnDwell: Bool
  public let loiteringDelayMs: Int64
  public let entryState: Int
  public let pendingExitAtMs: Int64?
  public let pendingExitFix: TFix?
  public let dwellDueAtMs: Int64?

  public init(
    lat: Double, lon: Double, radius: Double, notifyOnEntry: Bool, notifyOnExit: Bool, notifyOnDwell: Bool,
    loiteringDelayMs: Int64, entryState: Int, pendingExitAtMs: Int64?, pendingExitFix: TFix?, dwellDueAtMs: Int64?
  ) {
    self.lat = lat
    self.lon = lon
    self.radius = radius
    self.notifyOnEntry = notifyOnEntry
    self.notifyOnExit = notifyOnExit
    self.notifyOnDwell = notifyOnDwell
    self.loiteringDelayMs = loiteringDelayMs
    self.entryState = entryState
    self.pendingExitAtMs = pendingExitAtMs
    self.pendingExitFix = pendingExitFix
    self.dwellDueAtMs = dwellDueAtMs
  }

  /// `fix` is certainly inside: `d + accuracy < radius`.
  func clearlyInside(_ fix: TFix) -> Bool {
    GeoMath.haversineMeters(lat, lon, fix.lat, fix.lon) + fix.accuracy < radius
  }

  /// `fix` is certainly outside: `d - accuracy > radius`.
  func clearlyOutside(_ fix: TFix) -> Bool {
    GeoMath.haversineMeters(lat, lon, fix.lat, fix.lon) - fix.accuracy > radius
  }
}

/// ENTER_SILENT is the initial check with `geofenceInitialTriggerEntry = false`.
public enum TAction: String, Sendable { case ENTER, EXIT, DWELL, ENTER_SILENT }

/// NATIVE: the OS sends DWELL (Android). TIMER: the core keeps `dwell_due_at` (iOS).
public enum DwellMode: String, Sendable { case NATIVE, TIMER }

public enum EmitAction: String, Sendable { case ENTER, EXIT, DWELL }

public struct Emit: Sendable, Equatable {
  public let action: EmitAction
  public let fix: TFix

  public init(_ action: EmitAction, _ fix: TFix) {
    self.action = action
    self.fix = fix
  }
}

public enum PendingChange: String, Sendable { case KEEP, CLEAR, SET }

public enum DwellChange: String, Sendable { case KEEP, CANCEL, START }

/// `state` is the new entry state; `emits` only holds actions the geofence asked for, in send order.
public struct TDecision: Sendable, Equatable {
  public var state: Int
  public var emits: [Emit]
  public var reject: String?
  public var pending: PendingChange
  public var freshFix: Bool
  public var dwell: DwellChange
  public var dwellDueAtMs: Int64?

  public init(
    _ state: Int, emits: [Emit] = [], reject: String? = nil, pending: PendingChange = .KEEP, freshFix: Bool = false,
    dwell: DwellChange = .KEEP, dwellDueAtMs: Int64? = nil
  ) {
    self.state = state
    self.emits = emits
    self.reject = reject
    self.pending = pending
    self.freshFix = freshFix
    self.dwell = dwell
    self.dwellDueAtMs = dwellDueAtMs
  }
}

public enum GeofenceTransitionMachine {
  public static let rejectDuplicateEnter = "geofence-duplicate-enter"
  public static let rejectSpuriousExit = "geofence-spurious-exit"
  public static let rejectNoPathEvidence = "geofence-no-path-evidence"

  /// `visit` is `PathEvidence.findVisit(...)`, passed by the caller only for EXIT while OUTSIDE.
  public static func decide(
    _ g: TGeofence, action: TAction, fix: TFix, nowMs: Int64, dwellMode: DwellMode, visit: TFix?
  ) -> TDecision {
    var d = raw(g, action, fix, nowMs, dwellMode, visit)
    if dwellMode == .NATIVE {
      d.dwell = .KEEP
      d.dwellDueAtMs = nil
    }
    return d
  }

  private static func raw(
    _ g: TGeofence, _ action: TAction, _ fix: TFix, _ nowMs: Int64, _ dwellMode: DwellMode, _ visit: TFix?
  ) -> TDecision {
    var same = TDecision(g.entryState)
    switch action {
    case .ENTER:
      switch g.entryState {
      case 0:
        return enterDwell(g, fix, nowMs, dwellMode, TDecision(1, emits: g.notifyOnEntry ? [Emit(.ENTER, fix)] : []))
      case 1:
        same.reject = rejectDuplicateEnter
        return same
      default:
        return TDecision(1, pending: .CLEAR)
      }
    case .ENTER_SILENT:
      return g.entryState == 0 ? TDecision(1) : same
    case .EXIT:
      if g.entryState == 0 {
        guard let visit else {
          same.reject = rejectNoPathEvidence
          return same
        }
        var emits: [Emit] = []
        if g.notifyOnEntry { emits.append(Emit(.ENTER, visit)) }
        if g.notifyOnExit { emits.append(Emit(.EXIT, fix)) }
        return TDecision(0, emits: emits, dwell: .CANCEL)
      }
      if g.clearlyOutside(fix) {
        return TDecision(0, emits: g.notifyOnExit ? [Emit(.EXIT, fix)] : [], pending: .CLEAR, dwell: .CANCEL)
      }
      if g.clearlyInside(fix) { return TDecision(1, reject: rejectSpuriousExit, pending: .CLEAR) }
      return g.entryState == 1 ? TDecision(2, pending: .SET, freshFix: true) : same
    case .DWELL:
      let emits = g.notifyOnDwell ? [Emit(.DWELL, fix)] : []
      switch g.entryState {
      case 1: return TDecision(1, emits: emits)
      case 0: return g.clearlyInside(fix) ? TDecision(1, emits: emits) : same
      default: return g.clearlyInside(fix) ? TDecision(1, emits: emits, pending: .CLEAR) : same
      }
    }
  }

  /// After a committed ENTER in TIMER mode: delay 0 emits DWELL now, a longer delay starts the timer.
  private static func enterDwell(_ g: TGeofence, _ fix: TFix, _ nowMs: Int64, _ dwellMode: DwellMode, _ decision: TDecision) -> TDecision {
    guard dwellMode == .TIMER, g.notifyOnDwell else { return decision }
    var d = decision
    if g.loiteringDelayMs <= 0 {
      d.emits.append(Emit(.DWELL, fix))
    } else {
      d.dwell = .START
      d.dwellDueAtMs = nowMs + g.loiteringDelayMs
    }
    return d
  }
}

public enum PendingExitRules {
  public static let timeoutMs: Int64 = 300_000

  /// For a geofence in state 2. `fix` nil is the launch / tick check. Any other state: no change.
  public static func check(_ g: TGeofence, fix: TFix?, nowMs: Int64) -> TDecision {
    guard g.entryState == 2 else { return TDecision(g.entryState) }
    if let fix, fix.isUsable {
      if g.clearlyOutside(fix) { return exit(g, fix) }
      if g.clearlyInside(fix) {
        return TDecision(1, reject: GeofenceTransitionMachine.rejectSpuriousExit, pending: .CLEAR)
      }
    }
    if let at = g.pendingExitAtMs, nowMs - at >= timeoutMs { return exit(g, g.pendingExitFix) }
    return TDecision(2)
  }

  private static func exit(_ g: TGeofence, _ fix: TFix?) -> TDecision {
    var emits: [Emit] = []
    if g.notifyOnExit, let fix { emits.append(Emit(.EXIT, fix)) }
    return TDecision(0, emits: emits, pending: .CLEAR, dwell: .CANCEL)
  }
}

public enum DwellRules {
  /// A pending exit pauses the dwell; once it resolves to INSIDE a passed deadline is due at the next check.
  public static func isDue(_ g: TGeofence, nowMs: Int64) -> Bool {
    guard let due = g.dwellDueAtMs else { return false }
    return nowMs >= due && g.entryState == 1
  }

  /// DWELL for a due dwell; the dwell is cancelled (one DWELL per entry).
  /// One DWELL per entry, and only when the due-time fix is clearly inside (slice 10.2 decision 9); otherwise nothing, timer cancelled.
  public static func decideDue(_ g: TGeofence, fix: TFix, nowMs: Int64) -> TDecision {
    if !g.clearlyInside(fix) { return TDecision(g.entryState, dwell: .CANCEL) }
    var d = GeofenceTransitionMachine.decide(g, action: .DWELL, fix: fix, nowMs: nowMs, dwellMode: .TIMER, visit: nil)
    d.dwell = .CANCEL
    return d
  }

  /// The iOS host keeps location updates on while true.
  public static func keepUpdates(_ geofences: [TGeofence]) -> Bool {
    geofences.contains { ($0.entryState == 1 || $0.entryState == 2) && $0.dwellDueAtMs != nil }
  }
}
