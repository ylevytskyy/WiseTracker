import Foundation

@testable import WiseTrackerCore

private func num(_ v: Any?) -> Double {
  if let s = v as? String { return Double(s)! }
  return (v as! NSNumber).doubleValue
}
private func int(_ v: Any?) -> Int64 { return (v as! NSNumber).int64Value }

private func rawFix(_ j: [String: Any]) -> RawFix {
  return RawFix(
    lat: num(j["lat"]), lon: num(j["lon"]), accuracyM: num(j["acc"]),
    recordedWallMs: int(j["wall"]), recordedProtectedMs: int(j["prot"]),
    receivedProtectedMs: int(j["recv"]), simulated: j["sim"] as? Bool ?? false)
}

/// Runs one location case (key locationSteps). Returns the failures, empty when it passes.
func runLocationCase(_ json: [String: Any]) -> [String] {
  var failures: [String] = []
  let journey = json["journey"] as! [String: Any]
  let sampler = Sampler(
    startedAtProtectedMs: int(journey["startedAtMs"]), limitAtProtectedMs: int(journey["limitAtMs"]))
  let steps = json["locationSteps"] as? [[String: Any]] ?? []
  if steps.isEmpty { failures.append("case has no steps") }
  for (i, step) in steps.enumerated() {
    let op = step["op"] as? String ?? "?"
    let label = "step \(i + 1) (\(op))"
    guard let expect = step["expect"] as? [String: Any] else {
      if op != "endCalled" { failures.append("\(label): no expect") }
      if op == "endCalled" { sampler.endCalled(atProtectedMs: int(step["atMs"])) }
      continue
    }
    switch op {
    case "distance":
      let a = step["a"] as! [Double], b = step["b"] as! [Double]
      let d = haversineMeters(a[0], a[1], b[0], b[1])
      if abs(d - num(expect["meters"])) > num(expect["tol"]) {
        failures.append("\(label): expected \(expect["meters"]!) m, got \(d)")
      }
    case "fix":
      let d = sampler.accept(rawFix(step["fix"] as! [String: Any]))
      var decision = "", reason: String?
      switch d {
      case .save(let r): decision = "save"; reason = r.rawValue
      case .skip: decision = "skip"
      case .reject(let r): decision = "reject"; reason = r.rawValue
      }
      if decision != expect["decision"] as? String {
        failures.append("\(label): expected \(expect["decision"]!), got \(decision) \(reason ?? "")")
      }
      if let r = expect["reason"] as? String, r != reason {
        failures.append("\(label): expected reason \(r), got \(reason ?? "none")")
      }
      if let m = expect["movement"] as? String, m != sampler.movement.rawValue {
        failures.append("\(label): expected \(m), got \(sampler.movement.rawValue)")
      }
    case "finish":
      let f = sampler.finish()
      let want = expect["decision"] as? String
      if (f != nil) != (want == "save") { failures.append("\(label): expected \(want!), got \(f == nil ? "none" : "save")") }
      if let f = f, let p = expect["prot"], f.fix.recordedProtectedMs != int(p) {
        failures.append("\(label): wrong location kept")
      }
      if let f = f, let r = expect["reason"] as? String, r != f.reason.rawValue {
        failures.append("\(label): expected reason \(r), got \(f.reason.rawValue)")
      }
    case "tick":
      let events = sampler.tick(nowMs: int(step["nowMs"]), recordingKnown: step["known"] as! Bool)
      let got = events.map { "\($0.kind.rawValue)@\($0.sinceMs)" }
      let want = (expect["events"] as! [[String: Any]]).map { "\($0["kind"] as! String)@\(int($0["sinceMs"]))" }
      if got != want { failures.append("\(label): expected \(want), got \(got)") }
    default: failures.append("\(label): unknown op")
    }
  }
  return failures
}
