import Foundation

@testable import WiseTrackerCore

private func optDouble(_ v: Any?) -> Double? {
  guard let v, !(v is NSNull) else { return nil }
  if let s = v as? String {
    if s == "NaN" { return Double.nan }
    if s == "Infinity" { return Double.infinity }
    return Double(s)
  }
  return (v as? NSNumber)?.doubleValue
}

private func parseElasticitySettings(_ raw: [String: Any]) -> ElasticitySettings {
  let strategyRaw = raw["roundingStrategy"] as? String ?? "roundUp"
  let strategy = ElasticityRoundingStrategy(rawValue: strategyRaw) ?? .roundUp
  return ElasticitySettings(
    distanceFilter: optDouble(raw["distanceFilter"]) ?? 10.0,
    disableElasticity: raw["disableElasticity"] as? Bool ?? false,
    elasticityMultiplier: optDouble(raw["elasticityMultiplier"]) ?? 1.0,
    trackingAccuracyThreshold: optDouble(raw["trackingAccuracyThreshold"]) ?? 100.0,
    roundingStrategy: strategy
  )
}

func runElasticityCase(_ json: [String: Any]) -> [String] {
  var failures: [String] = []
  guard let cases = json["elasticityCases"] as? [[String: Any]], !cases.isEmpty else {
    return ["no elasticityCases"]
  }
  for c in cases {
    let id = c["id"] as? String ?? "?"
    var settings = parseElasticitySettings(c["settings"] as? [String: Any] ?? [:])
    var tracker = ElasticityTracker(settings: settings)
    let steps = c["steps"] as? [[String: Any]] ?? []
    for (idx, step) in steps.enumerated() {
      let op = step["op"] as? String ?? "?"
      let label = "\(id) step \(idx + 1) (\(op))"
      let expect = step["expect"] as? [String: Any] ?? [:]
      let result: ElasticityUpdateResult
      switch op {
      case "update":
        let speed = optDouble(step["speed"])
        let acc = optDouble(step["accuracy"]) ?? 0.0
        result = tracker.update(speed: speed, accuracy: acc, settings: settings)
      case "reset":
        settings = parseElasticitySettings(step["settings"] as? [String: Any] ?? [:])
        result = tracker.reset(to: settings)
      default:
        failures.append("\(label): unknown op")
        continue
      }
      if let wantEff = optDouble(expect["effective"]), abs(result.effectiveDistanceFilter - wantEff) > 1e-6 {
        failures.append("\(label): expected effective \(wantEff), got \(result.effectiveDistanceFilter)")
      }
      if let wantChanged = expect["changed"] as? Bool, result.changed != wantChanged {
        failures.append("\(label): expected changed=\(wantChanged), got \(result.changed)")
      }
    }
  }
  return failures
}
