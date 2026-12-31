import Foundation

@testable import WiseTrackerCore

private func oDouble(_ v: Any?) -> Double? {
  guard let v, !(v is NSNull) else { return nil }
  if let s = v as? String { return Double(s) }
  return (v as? NSNumber)?.doubleValue
}

private func oInt64(_ v: Any?) -> Int64 {
  (v as? NSNumber)?.int64Value ?? 0
}

private func parseOdometerSettings(_ raw: [String: Any]) -> OdometerSettings {
  OdometerSettings(
    accuracyThreshold: oDouble(raw["accuracyThreshold"]) ?? 20.0,
    useKalmanFilter: raw["useKalmanFilter"] as? Bool ?? true,
    kalmanProfile: KalmanProfile.fromString(raw["kalmanProfile"] as? String ?? "Default"),
    policy: LocationFilterPolicy.fromString(raw["policy"] as? String ?? "Adjust"),
    maxImpliedSpeed: oDouble(raw["maxImpliedSpeed"]) ?? 60.0
  )
}

private func parseOdometerFix(_ raw: [String: Any]) -> LocationFix {
  let tMs = oInt64(raw["tMs"])
  return LocationFix(
    uuid: raw["uuid"] as? String ?? "odo-\(tMs)",
    latitude: oDouble(raw["lat"]) ?? 0.0,
    longitude: oDouble(raw["lon"]) ?? 0.0,
    accuracy: oDouble(raw["acc"]) ?? 0.0,
    speed: oDouble(raw["speed"]),
    timestampMs: 1_700_000_000_000 + tMs,
    elapsedRealtimeMs: tMs
  )
}

func runOdometerCase(_ json: [String: Any]) -> [String] {
  var failures: [String] = []
  guard let cases = json["odometerCases"] as? [[String: Any]], !cases.isEmpty else {
    return ["no odometerCases"]
  }
  for c in cases {
    let id = c["id"] as? String ?? "?"
    var bootId = c["bootId"] as? String ?? "boot-1"
    var settings = parseOdometerSettings(c["settings"] as? [String: Any] ?? [:])
    var state = OdometerState()
    let steps = c["steps"] as? [[String: Any]] ?? []
    for (idx, step) in steps.enumerated() {
      let op = step["op"] as? String ?? "?"
      let label = "\(id) step \(idx + 1) (\(op))"
      let expect = step["expect"] as? [String: Any] ?? [:]

      switch op {
      case "setSettings":
        settings = parseOdometerSettings(step["settings"] as? [String: Any] ?? [:])
        continue
      case "setBootId":
        bootId = step["bootId"] as? String ?? bootId
        continue
      case "roundTripJson":
        let encoded = state.toJson()
        guard let decoded = OdometerState.fromJson(encoded) else {
          failures.append("\(label): fromJson returned nil for \(encoded)")
          continue
        }
        if decoded != state {
          failures.append("\(label): roundTrip mismatch: \(decoded) vs \(state)")
        }
        state = decoded
        continue
      case "stop":
        state = state.onStop()
      case "resetTo":
        let val = oDouble(step["value"]) ?? 0.0
        state = state.resetTo(value: val, anchorFix: nil, currentBootId: nil)
      case "accept":
        let fix = parseOdometerFix(step["fix"] as? [String: Any] ?? [:])
        let isMoving = step["isMoving"] as? Bool ?? true
        state = state.accept(fix: fix, settings: settings, isMoving: isMoving, currentBootId: bootId)
      case "compareProfiles":
        let rawFixes = step["fixes"] as? [[String: Any]] ?? []
        let fixes = rawFixes.map(parseOdometerFix)
        var totals: [String: Double] = [:]
        for profile in [KalmanProfile.conservative, .default, .aggressive] {
          var s = OdometerState()
          var pSettings = settings
          pSettings.kalmanProfile = profile
          for f in fixes {
            s = s.accept(fix: f, settings: pSettings, isMoving: true, currentBootId: bootId)
          }
          totals[profile.rawValue] = s.total
        }
        if let order = expect["strictOrder"] as? [String], order.count >= 2 {
          for i in 0..<(order.count - 1) {
            let a = totals[order[i]] ?? 0
            let b = totals[order[i + 1]] ?? 0
            if !(a < b) {
              failures.append("\(label): expected \(order[i]) (\(a)) < \(order[i + 1]) (\(b))")
            }
          }
        }
        continue
      default:
        failures.append("\(label): unknown op")
        continue
      }

      if let wantTotal = oDouble(expect["total"]) {
        let tol = oDouble(expect["tol"]) ?? 0.01
        if abs(state.total - wantTotal) > tol {
          failures.append("\(label): expected total \(wantTotal) ± \(tol), got \(state.total)")
        }
      }
      if let wantError = oDouble(expect["error"]), abs(state.error - wantError) > 1e-6 {
        failures.append("\(label): expected error \(wantError), got \(state.error)")
      }
      if let minError = oDouble(expect["minError"]), state.error < minError {
        failures.append("\(label): expected error >= \(minError), got \(state.error)")
      }
      if let wantAnchor = expect["hasAnchor"] as? Bool, (state.anchor != nil) != wantAnchor {
        failures.append("\(label): expected hasAnchor=\(wantAnchor), got \(state.anchor != nil)")
      }
    }
  }
  return failures
}
