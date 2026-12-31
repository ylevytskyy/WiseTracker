import Foundation

/// Builders for the short, greppable engine log lines that need more than a string literal. Nothing here takes or prints
/// a latitude or longitude: positions are reduced to distances and accuracies in whole metres.
public enum EngineLogLines {
  /// Whole metres, e.g. `656m`; `?` for a value that is not finite.
  public static func metres(_ value: Double) -> String {
    guard value.isFinite, abs(value) < 1e9 else { return "?" }
    return "\(Int(value.rounded()))m"
  }

  /// The name a motion input is logged under (`reason=`).
  public static func reason(_ input: MotionInput) -> String {
    switch input {
    case .start: return "start"
    case .startGeofences: return "startGeofences"
    case .stop: return "stop"
    case .changePace: return "changePace"
    case .configChanged: return "configChanged"
    case .activityUpdate: return "activity"
    case .motionTriggerDelayFired: return "motionTriggerDelay"
    case .stopDelayFired: return "stopDelay"
    case .stopTimeoutFired: return "stopTimeout"
    case .elapsedLimitFired: return "elapsedLimit"
    case .transitionFixResult: return "transitionFix"
    case .stationaryRegionArmed: return "regionArmed"
    case .stationaryExit: return "regionExit"
    case .exitVerificationFixResult: return "exitVerifyFix"
    case .streamLocation: return "streamFix"
    case .systemDidPauseLocationUpdates: return "systemPause"
    case .foregroundReady: return "foregroundReady"
    case .foregroundDenied: return "foregroundDenied"
    case .permissionRevoked: return "permissionRevoked"
    }
  }

  /// `dist=656m acc=10m` of a fix against the anchor, or `anchor=none` when there is no anchor.
  public static func distanceFields(anchor: MotionAnchor?, fix: MotionAnchor) -> String {
    guard let anchor else { return "anchor=none acc=\(metres(fix.accuracy))" }
    let dist = haversineMeters(anchor.latitude, anchor.longitude, fix.latitude, fix.longitude)
    return "dist=\(metres(dist)) acc=\(metres(fix.accuracy))"
  }

  /// The lines for one motion input: the phase change, and for a region exit or an exit verification fix the verdict
  /// with distance and accuracy.
  public static func motion(
    before: MotionState, after: MotionState, input: MotionInput, config: MotionConfig
  ) -> [String] {
    var lines: [String] = []
    let radius = MotionEvaluators.effectiveStationaryRadius(config: config)
    let waiting = before.phase == .stationary || before.phase == .triggerPending
    switch input {
    case .stationaryExit(let location, let isCurrentRegion):
      if !isCurrentRegion {
        lines.append("exit ignored reason=oldRegion")
      } else if !waiting || before.isMoving {
        lines.append("exit ignored phase=\(before.phase.rawValue)")
      } else {
        let verdict = MotionEvaluators.evaluateStationaryExit(
          anchor: before.stationaryAnchor, location: location, radiusMeters: radius)
        if let location {
          lines.append("exit verdict=\(verdict.rawValue) \(distanceFields(anchor: before.stationaryAnchor, fix: location))")
        } else {
          lines.append("exit verdict=\(verdict.rawValue) fix=none")
        }
      }
    case .exitVerificationFixResult(let transitionId, let fix):
      guard before.pendingExitVerificationTransitionId == transitionId, waiting, !before.isMoving else { break }
      let verdict = MotionEvaluators.evaluateStationaryExit(
        anchor: before.stationaryAnchor, location: fix, radiusMeters: radius)
      if let fix {
        lines.append("exitVerify verdict=\(verdict.rawValue) \(distanceFields(anchor: before.stationaryAnchor, fix: fix))")
      } else {
        lines.append("exitVerify verdict=\(verdict.rawValue) fix=none")
      }
    default:
      break
    }
    if before.phase != after.phase {
      lines.append("\(before.phase.rawValue)->\(after.phase.rawValue) reason=\(reason(input))")
    }
    return lines
  }
}
