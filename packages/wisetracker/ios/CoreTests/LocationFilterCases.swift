import Foundation

@testable import WiseTrackerCore

private func fDouble(_ v: Any?) -> Double? {
  guard let v, !(v is NSNull) else { return nil }
  if let s = v as? String {
    if s == "NaN" { return Double.nan }
    return Double(s)
  }
  return (v as? NSNumber)?.doubleValue
}

private func fInt64(_ v: Any?) -> Int64 {
  (v as? NSNumber)?.int64Value ?? 0
}

private func parseFilterSettings(_ raw: [String: Any]) -> LocationFilterSettings {
  let policyRaw = raw["policy"] as? String ?? "Conservative"
  let policy = LocationFilterPolicy.fromString(policyRaw)
  return LocationFilterSettings(
    policy: policy,
    trackingAccuracyThreshold: fDouble(raw["trackingAccuracyThreshold"]) ?? 100.0,
    maxImpliedSpeed: fDouble(raw["maxImpliedSpeed"]) ?? 60.0,
    burstWindowSeconds: fDouble(raw["burstWindowSeconds"]) ?? 10.0,
    maxBurstDistanceMeters: fDouble(raw["maxBurstDistanceMeters"]) ?? 300.0,
    rollingWindow: Int(fDouble(raw["rollingWindow"]) ?? 5.0),
    filterDebug: raw["filterDebug"] as? Bool ?? false
  )
}

private func parseFilterFix(_ raw: [String: Any]) -> LocationFix {
  let tMs = fInt64(raw["tMs"])
  return LocationFix(
    uuid: raw["uuid"] as? String ?? "fix-\(tMs)",
    latitude: fDouble(raw["lat"]) ?? 0.0,
    longitude: fDouble(raw["lon"]) ?? 0.0,
    accuracy: fDouble(raw["acc"]) ?? 0.0,
    speed: fDouble(raw["speed"]),
    timestampMs: 1_700_000_000_000 + tMs,
    elapsedRealtimeMs: tMs
  )
}

func runLocationFilterCase(_ json: [String: Any]) -> [String] {
  var failures: [String] = []
  guard let cases = json["locationFilterCases"] as? [[String: Any]], !cases.isEmpty else {
    return ["no locationFilterCases"]
  }
  for c in cases {
    let id = c["id"] as? String ?? "?"
    var settings = parseFilterSettings(c["settings"] as? [String: Any] ?? [:])
    let filter = LocationFilter()
    let steps = c["steps"] as? [[String: Any]] ?? []
    for (idx, step) in steps.enumerated() {
      let op = step["op"] as? String ?? "?"
      let label = "\(id) step \(idx + 1) (\(op))"
      switch op {
      case "setSettings":
        settings = parseFilterSettings(step["settings"] as? [String: Any] ?? [:])
      case "reset":
        filter.reset()
      case "evaluate":
        let fix = parseFilterFix(step["fix"] as? [String: Any] ?? [:])
        let activeDF = fDouble(step["activeDistanceFilter"]) ?? 0.0
        let decision = filter.evaluate(fix, settings: settings, activeDistanceFilter: activeDF)
        let expect = step["expect"] as? [String: Any] ?? [:]
        let wantDecision = expect["decision"] as? String ?? ""
        switch decision {
        case .accept(let original, let stepMeters):
          if wantDecision != "accept" {
            failures.append("\(label): expected \(wantDecision), got accept(step=\(stepMeters))")
            continue
          }
          if let wantStep = fDouble(expect["step"]) {
            let tol = fDouble(expect["tol"]) ?? 0.01
            if abs(stepMeters - wantStep) > tol {
              failures.append("\(label): expected step \(wantStep) ± \(tol), got \(stepMeters)")
            }
          }
          if let maxStep = fDouble(expect["maxStep"]), stepMeters > maxStep {
            failures.append("\(label): expected step <= \(maxStep), got \(stepMeters)")
          }
          if let wantLat = fDouble(expect["lat"]), original.latitude != wantLat {
            failures.append("\(label): expected preserved lat \(wantLat), got \(original.latitude)")
          }
          if let wantLon = fDouble(expect["lon"]), original.longitude != wantLon {
            failures.append("\(label): expected preserved lon \(wantLon), got \(original.longitude)")
          }
        case .reject(let original, let reason, _, let threshold):
          if wantDecision != "reject" {
            failures.append("\(label): expected \(wantDecision), got reject(\(reason.rawValue))")
            continue
          }
          if let wantReason = expect["reason"] as? String, reason.rawValue != wantReason {
            failures.append("\(label): expected reason \(wantReason), got \(reason.rawValue)")
          }
          if let wantThreshold = fDouble(expect["threshold"]), abs(threshold - wantThreshold) > 1e-6 {
            failures.append("\(label): expected threshold \(wantThreshold), got \(threshold)")
          }
          if let wantLat = fDouble(expect["lat"]), original.latitude != wantLat {
            failures.append("\(label): expected preserved lat \(wantLat), got \(original.latitude)")
          }
          if let wantLon = fDouble(expect["lon"]), original.longitude != wantLon {
            failures.append("\(label): expected preserved lon \(wantLon), got \(original.longitude)")
          }
        case .ignore(let reason):
          if wantDecision != "ignore" {
            failures.append("\(label): expected \(wantDecision), got ignore(\(reason))")
            continue
          }
          if let wantReason = expect["reason"] as? String, reason != wantReason {
            failures.append("\(label): expected ignore reason \(wantReason), got \(reason)")
          }
        }
      default:
        failures.append("\(label): unknown op")
      }
    }
  }
  return failures
}
