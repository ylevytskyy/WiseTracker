import Foundation

@testable import WiseTrackerCore

/// In-memory ports that log every call and can be told to fail.
final class Fakes: ProtectedClock, JourneyStore, KeyPort, TrackingPort, SpaceCheck {
  var calls: [String] = []
  var clockMs: Int64 = 0
  var spaceReserved = true
  var saveFailsFor: Set<String> = []
  var keyCreateFails = false
  var trackingRequestFails = false
  var trackingStopFails = false
  var clearFails = false
  var loadFails = false
  var trackingMode: Mode?
  var stored: JourneyRecord?
  var keyPresent = false
  var trackingOn = false

  func nowMs() -> Int64 { return clockMs }

  func save(_ record: JourneyRecord) throws {
    calls.append("save:" + record.status.rawValue)
    if saveFailsFor.contains(record.status.rawValue) { throw PortFailure() }
    stored = record
  }

  func load() throws -> JourneyRecord? {
    if loadFails { throw PortFailure() }
    return stored
  }

  func clear() throws {
    calls.append("clear")
    if clearFails { throw PortFailure() }
    stored = nil
  }

  func createKey(journeyId: String) throws {
    calls.append("createKey")
    if keyCreateFails { throw PortFailure() }
    keyPresent = true
  }

  func destroyKey(journeyId: String) throws {
    calls.append("destroyKey")
    keyPresent = false
  }

  func requestTracking(mode: Mode) throws {
    calls.append("requestTracking")
    if trackingRequestFails { throw PortFailure() }
    trackingOn = true
    trackingMode = mode
  }

  func stopTracking() throws {
    calls.append("stopTracking")
    if trackingStopFails { throw PortFailure() }
    trackingOn = false
    trackingMode = nil
  }

  func endSpaceReserved() -> Bool { return spaceReserved }
}

/// Runs one journey case (a sequence of steps). Returns the failures, empty when it passes.
func runJourneyCase(_ json: [String: Any]) -> [String] {
  var failures: [String] = []
  let setup = json["setup"] as? [String: Any] ?? [:]
  let release = (setup["release"] as? Bool) ?? false
  let f = Fakes()
  func newCore() -> JourneyCore {
    return JourneyCore(clock: f, store: f, keys: f, tracking: f, space: f, isRelease: release)
  }
  var core = newCore()
  let steps = json["steps"] as? [[String: Any]] ?? []
  if steps.isEmpty { failures.append("case has no steps") }
  for (i, step) in steps.enumerated() {
    let command = step["command"] as? String ?? "?"
    let label = "step \(i + 1) (\(command))"
    applyPorts(f, step["ports"] as? [String: Any])
    f.calls.removeAll()
    let args = step["args"] as? [String: Any] ?? [:]
    func int64(_ key: String) -> Int64 { return (args[key] as! NSNumber).int64Value }
    var result: JourneyResult?
    switch command {
    case "start":
      result = core.start(
        id: args["id"] as! String, owner: args["owner"] as! String,
        timeLimitMs: int64("timeLimitMs"), maxLimitMs: int64("maxLimitMs"),
        accessLevel: accessLevel(args["accessLevel"] as! String),
        timeSource: args["timeSource"] as! String)
    case "end": result = core.end(id: args["id"] as! String)
    case "resume": result = core.resume(id: args["id"] as! String)
    case "onLaunch":
      let isNew = (args["isNewProcess"] as? Bool) ?? false
      if isNew { core = newCore() }
      result = core.onLaunch(isNewProcess: isNew)
    case "onAccessChanged": result = core.onAccessChanged(accessLevel(args["level"] as! String))
    case "onLocationServices": result = core.onLocationServices(args["on"] as! Bool)
    case "tick": result = core.tick(nowMs: int64("nowMs"))
    case "locationSaved": result = core.locationSaved(atMs: int64("atMs"))
    case "locationSaveFailed": result = core.locationSaveFailed(atMs: int64("atMs"))
    case "seedLastLocation":
      // Test-only: stands in for the location store (slice 4).
      f.stored?.lastLocationAtMs = int64("atMs")
    default: failures.append("\(label): unknown command")
    }
    let expect = step["expect"] as? [String: Any] ?? [:]
    if expect.isEmpty { failures.append("\(label): no expect") }
    var actual: [String: Any] = [
      "calls": f.calls,
      "tracking": f.trackingOn ? "on" : "off",
      "trackingMode": f.trackingMode?.rawValue ?? NSNull(),
      "key": f.keyPresent ? "present" : "absent",
      "stored": f.stored?.status.rawValue ?? NSNull(),
    ]
    if let result = result { actual["result"] = resultJson(result) }
    for (k, v) in expect {
      if let a = actual[k] {
        subset(v, a, "\(label) \(k)", &failures)
      } else {
        failures.append("\(label): no such expectation \(k)")
      }
    }
  }
  return failures
}

private func accessLevel(_ wire: String) -> AccessLevel { return AccessLevel(rawValue: wire)! }

private func applyPorts(_ f: Fakes, _ p: [String: Any]?) {
  guard let p = p else { return }
  if let v = p["clockMs"] as? NSNumber { f.clockMs = v.int64Value }
  if let v = p["spaceReserved"] as? Bool { f.spaceReserved = v }
  if let v = p["saveFailsFor"] as? [String] { f.saveFailsFor = Set(v) }
  if let v = p["keyCreateFails"] as? Bool { f.keyCreateFails = v }
  if let v = p["trackingRequestFails"] as? Bool { f.trackingRequestFails = v }
  if let v = p["trackingStopFails"] as? Bool { f.trackingStopFails = v }
  if let v = p["clearFails"] as? Bool { f.clearFails = v }
  if let v = p["loadFails"] as? Bool { f.loadFails = v }
}

private func resultJson(_ r: JourneyResult) -> [String: Any] {
  var out: [String: Any] = ["ok": r.ok]
  if let e = r.error { out["error"] = e.rawValue }
  if let s = r.state { out["state"] = stateJson(s) }
  return out
}

private func stateJson(_ s: JourneyRecord) -> [String: Any] {
  var out: [String: Any] = ["id": s.id, "status": s.status.rawValue]
  if let m = s.mode { out["mode"] = m.rawValue }
  if let p = s.pauseReason { out["pauseReason"] = p.rawValue }
  out["needsResume"] = s.needsResume
  if let l = s.lastLocationAtMs { out["lastLocationAtMs"] = l }
  out["offers"] = s.offers.map { $0.rawValue }
  out["gaps"] = s.gaps.map { g -> [String: Any] in
    var m: [String: Any] = ["fromMs": g.fromMs, "reason": g.reason.rawValue]
    if let t = g.toMs { m["toMs"] = t }
    return m
  }
  if let e = s.endReason { out["endReason"] = e.rawValue }
  out["stopPending"] = s.stopPending
  out["continuePending"] = s.continuePending
  out["access"] = s.access.rawValue
  return out
}

/// Every key in the expected value must match; arrays must match exactly.
private func subset(_ e: Any, _ a: Any?, _ path: String, _ out: inout [String]) {
  if let es = e as? String {
    if (a as? String) != es { out.append("\(path): expected \(es), got \(String(describing: a))") }
  } else if e is NSNull {
    if !(a == nil || a is NSNull) { out.append("\(path): expected null, got \(String(describing: a))") }
  } else if let en = e as? NSNumber {
    if CFGetTypeID(en) == CFBooleanGetTypeID() {
      if (a as? Bool) != en.boolValue { out.append("\(path): expected \(en), got \(String(describing: a))") }
    } else if let ai = a as? Int64 {
      if Double(ai) != en.doubleValue { out.append("\(path): expected \(en), got \(ai)") }
    } else {
      out.append("\(path): expected \(en), got \(String(describing: a))")
    }
  } else if let em = e as? [String: Any] {
    guard let am = a as? [String: Any] else {
      out.append("\(path): expected an object, got \(String(describing: a))")
      return
    }
    for (k, v) in em {
      if let av = am[k] {
        subset(v, av, "\(path).\(k)", &out)
      } else if !(v is NSNull) {
        out.append("\(path).\(k): missing")
      }
    }
  } else if let el = e as? [Any] {
    guard let al = a as? [Any], al.count == el.count else {
      out.append("\(path): expected \(el), got \(String(describing: a))")
      return
    }
    for (i, v) in el.enumerated() { subset(v, al[i], "\(path)[\(i)]", &out) }
  } else {
    out.append("\(path): unsupported expected value")
  }
}
