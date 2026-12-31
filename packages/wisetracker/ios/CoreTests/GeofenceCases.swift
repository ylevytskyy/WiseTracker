import Foundation

@testable import WiseTrackerCore

/// Runs the shared cases in shared-tests/geofences/ (slice 10.1a). Numbers in results are doubles, like the expected values.
enum GeofenceCases {
  static let functions: Set<String> = [
    "validateGeofence", "geoBox", "haversine", "selectGeofences", "geofenceTrigger",
    "geofenceTransition", "pendingExitCheck", "pathEvidenceFind", "pathEvidencePrune", "dwellIsDue", "dwellDecideDue", "dwellKeepUpdates",
    "wakePlan",
  ]
  private static let transitionFunctions: Set<String> = [
    "geofenceTransition", "pendingExitCheck", "pathEvidenceFind", "pathEvidencePrune", "dwellIsDue", "dwellDecideDue", "dwellKeepUpdates",
  ]

  static func run(function: String, args: [Any]) throws -> Any {
    guard let a = args.first as? [String: Any] else { throw CaseError.malformed("\(function) args") }
    switch function {
    case "validateGeofence":
      switch GeofenceValidator.validate(RuntimePayload.fromDictionary(a)) {
      case .valid(let d):
        let extras: Any = d.extras.map { RuntimePayload.object($0).toAny() } ?? NSNull()
        let ok: [String: Any] = [
          "identifier": d.identifier, "latitude": d.latitude, "longitude": d.longitude, "radius": d.radius,
          "notifyOnEntry": d.notifyOnEntry, "notifyOnExit": d.notifyOnExit, "notifyOnDwell": d.notifyOnDwell,
          "loiteringDelay": Double(d.loiteringDelayMs), "extras": extras,
        ]
        return ["ok": ok] as [String: Any]
      case .invalid(let field, _):
        return ["invalid": ["field": field]] as [String: Any]
      }
    case "geoBox":
      return GeoBox.around(lat: try num(a["lat"]), lon: try num(a["lon"]), distanceM: try num(a["distance"])).map {
        ["minLat": $0.minLat, "maxLat": $0.maxLat, "minLon": $0.minLon, "maxLon": $0.maxLon] as [String: Any]
      }
    case "haversine":
      return GeoMath.haversineMeters(try num(a["lat1"]), try num(a["lon1"]), try num(a["lat2"]), try num(a["lon2"]))
    case "selectGeofences":
      guard let l = a["location"] as? [String: Any], let cs = a["candidates"] as? [[String: Any]]
      else { throw CaseError.malformed("selectGeofences args") }
      let max: Double? = (a["maxRegisterableRadius"] is NSNull || a["maxRegisterableRadius"] == nil) ? nil : try num(a["maxRegisterableRadius"])
      let rows = try cs.map(stored)
      return GeofenceSelector.select(
        location: GeofenceFix(lat: try num(l["lat"]), lon: try num(l["lon"]), accuracy: try num(l["accuracy"])),
        candidates: rows, capacity: Int(try num(a["capacity"])), proximityRadius: try num(a["proximityRadius"]),
        maxRegisterableRadius: max
      ).map { Double($0.id) as Any }
    case "geofenceTrigger":
      guard let f = a["fix"] as? [String: Any] else { throw CaseError.malformed("geofenceTrigger args") }
      var last: GeofenceLast?
      if let m = a["last"] as? [String: Any] {
        last = GeofenceLast(lat: try num(m["lat"]), lon: try num(m["lon"]), monotonicMs: Int64(try num(m["monotonicMs"])))
      }
      return GeofenceTrigger.shouldEvaluate(
        last: last,
        fix: GeofenceFix(lat: try num(f["lat"]), lon: try num(f["lon"]), accuracy: try num(f["accuracy"]), monotonicMs: Int64(try num(f["monotonicMs"]))),
        proximityRadius: try num(a["proximityRadius"]))
    case "geofenceTransition":
      guard let action = TAction(rawValue: a["action"] as? String ?? ""), let mode = DwellMode(rawValue: a["dwellMode"] as? String ?? ""),
        let fix = try tFix(a["fix"])
      else { throw CaseError.malformed("geofenceTransition args") }
      return decisionMap(
        GeofenceTransitionMachine.decide(
          try tGeofence(a["geofence"]), action: action, fix: fix, nowMs: Int64(try num(a["nowMs"])), dwellMode: mode, visit: try tFix(a["visit"])))
    case "pendingExitCheck":
      return decisionMap(PendingExitRules.check(try tGeofence(a["geofence"]), fix: try tFix(a["fix"]), nowMs: Int64(try num(a["nowMs"]))))
    case "pathEvidenceFind":
      let visit = PathEvidence.findVisit(
        try tGeofence(a["geofence"]), points: try tFixes(a["points"]), untilMs: Int64(try num(a["untilMs"])),
        maxImpliedSpeedMps: try num(a["maxImpliedSpeedMps"]))
      return visit.map { fixMap($0) as Any } ?? NSNull()
    case "pathEvidencePrune":
      return PathEvidence.prune(try tFixes(a["points"]), nowMs: Int64(try num(a["nowMs"]))).map { fixMap($0) as Any }
    case "dwellIsDue":
      return DwellRules.isDue(try tGeofence(a["geofence"]), nowMs: Int64(try num(a["nowMs"])))
    case "dwellDecideDue":
      guard let fix = try tFix(a["fix"]) else { throw CaseError.malformed("dwellDecideDue args") }
      return decisionMap(DwellRules.decideDue(try tGeofence(a["geofence"]), fix: fix, nowMs: Int64(try num(a["nowMs"]))))
    case "dwellKeepUpdates":
      guard let gs = a["geofences"] as? [Any] else { throw CaseError.malformed("dwellKeepUpdates args") }
      return DwellRules.keepUpdates(try gs.map(tGeofence))
    case "wakePlan":
      guard let mode = a["mode"] as? String, let platform = a["platform"] as? String,
        let plat = WakePlatform(rawValue: platform), mode == "GEOFENCES" || mode == "LOCATION"
      else { throw CaseError.malformed("wakePlan args") }
      let wake = GeofenceWakePlan.of(
        enabled: try flag(a["enabled"]), mode: mode == "GEOFENCES" ? .geofences : .location,
        storedCount: Int(try num(a["storedCount"])), capacity: Int(try num(a["capacity"])), highAccuracy: try flag(a["highAccuracy"]),
        platform: plat)
      return ["proximity": wake.proximity, "highAccuracyUpdates": wake.highAccuracyUpdates] as [String: Any]
    default:
      throw CaseError.unknownFunction(function)
    }
  }

  /// Transition-core results compare structurally; lat/lon within 1e-9 degrees, every other number within 1e-6.
  private static func deepMatches(key: String?, _ expected: Any, _ actual: Any) -> Bool {
    if expected is NSNull || actual is NSNull { return expected is NSNull && actual is NSNull }
    if let e = expected as? NSNumber {
      guard let a = actual as? NSNumber else { return false }
      if StrictJsonEqual.isBool(e) || StrictJsonEqual.isBool(a) { return StrictJsonEqual.isBool(e) && StrictJsonEqual.isBool(a) && e.boolValue == a.boolValue }
      return abs(e.doubleValue - a.doubleValue) <= (key == "lat" || key == "lon" ? 1e-9 : 1e-6)
    }
    if let e = expected as? String { return (actual as? String) == e }
    if let e = expected as? [String: Any] {
      guard let a = actual as? [String: Any], Set(e.keys) == Set(a.keys) else { return false }
      return e.allSatisfy { k, v in a[k].map { deepMatches(key: k, v, $0) } ?? false }
    }
    if let e = expected as? [Any] {
      guard let a = actual as? [Any], e.count == a.count else { return false }
      return zip(e, a).allSatisfy { deepMatches(key: key, $0, $1) }
    }
    return false
  }

  private static func fixMap(_ f: TFix) -> [String: Any] {
    ["lat": f.lat, "lon": f.lon, "accuracy": f.accuracy, "timeMs": Double(f.timeMs)]
  }

  private static func decisionMap(_ d: TDecision) -> [String: Any] {
    [
      "state": Double(d.state),
      "emits": d.emits.map { ["action": $0.action.rawValue, "fix": fixMap($0.fix)] as [String: Any] },
      "reject": d.reject.map { $0 as Any } ?? NSNull(),
      "pending": d.pending.rawValue,
      "freshFix": d.freshFix,
      "dwell": d.dwell.rawValue,
      "dwellDueAtMs": d.dwellDueAtMs.map { Double($0) as Any } ?? NSNull(),
    ]
  }

  private static func tFix(_ v: Any?) throws -> TFix? {
    if v == nil || v is NSNull { return nil }
    guard let m = v as? [String: Any] else { throw CaseError.malformed("fix") }
    return TFix(lat: try num(m["lat"]), lon: try num(m["lon"]), accuracy: try num(m["accuracy"]), timeMs: Int64(try num(m["timeMs"])))
  }

  private static func tFixes(_ v: Any?) throws -> [TFix] {
    guard let list = v as? [Any] else { throw CaseError.malformed("fixes") }
    return try list.map {
      guard let f = try tFix($0) else { throw CaseError.malformed("fix") }
      return f
    }
  }

  private static func optInt64(_ v: Any?) throws -> Int64? {
    (v == nil || v is NSNull) ? nil : Int64(try num(v))
  }

  private static func flag(_ v: Any?) throws -> Bool {
    guard let n = v as? NSNumber, StrictJsonEqual.isBool(n) else { throw CaseError.malformed("bool") }
    return n.boolValue
  }

  private static func tGeofence(_ v: Any?) throws -> TGeofence {
    guard let m = v as? [String: Any] else { throw CaseError.malformed("geofence") }
    return TGeofence(
      lat: try num(m["lat"]), lon: try num(m["lon"]), radius: try num(m["radius"]),
      notifyOnEntry: try flag(m["notifyOnEntry"]), notifyOnExit: try flag(m["notifyOnExit"]), notifyOnDwell: try flag(m["notifyOnDwell"]),
      loiteringDelayMs: Int64(try num(m["loiteringDelayMs"])), entryState: Int(try num(m["entryState"])),
      pendingExitAtMs: try optInt64(m["pendingExitAtMs"]), pendingExitFix: try tFix(m["pendingExitFix"]),
      dwellDueAtMs: try optInt64(m["dwellDueAtMs"]))
  }

  /// Exact comparison, except geoBox (1e-9 degrees) and haversine (1e-6 m).
  static func matches(function: String, expected: Any, actual: Any) -> Bool {
    if transitionFunctions.contains(function) { return deepMatches(key: nil, expected, actual) }
    switch function {
    case "haversine":
      guard let e = expected as? NSNumber, let a = actual as? NSNumber else { return false }
      return abs(e.doubleValue - a.doubleValue) <= 1e-6
    case "geoBox":
      guard let e = expected as? [[String: Any]], let a = actual as? [[String: Any]], e.count == a.count else { return false }
      for (x, y) in zip(e, a) {
        guard Set(x.keys) == Set(y.keys) else { return false }
        for (k, v) in x {
          guard let ev = v as? NSNumber, let av = y[k] as? NSNumber, abs(ev.doubleValue - av.doubleValue) <= 1e-9 else { return false }
        }
      }
      return true
    default:
      return StrictJsonEqual.equal(actual, expected)
    }
  }

  private static func num(_ v: Any?) throws -> Double {
    guard let n = v as? NSNumber, !StrictJsonEqual.isBool(n) else { throw CaseError.malformed("number") }
    return n.doubleValue
  }

  private static func stored(_ m: [String: Any]) throws -> StoredGeofence {
    let id = Int64(try num(m["id"]))
    return StoredGeofence(
      id: id,
      definition: GeofenceDefinition(
        identifier: "g\(id)", latitude: try num(m["latitude"]), longitude: try num(m["longitude"]), radius: try num(m["radius"]),
        notifyOnEntry: false, notifyOnExit: false, notifyOnDwell: false, loiteringDelayMs: 0, extras: nil),
      entryState: Int(try num(m["entryState"])), hits: 0, stateUpdatedAt: nil)
  }
}
