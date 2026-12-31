import Foundation

/// The pending-exit fix as stored in `pending_exit_json`: `{"lat","lon","accuracy","timeMs"}`. Never logged.
public enum GeofencePendingJson {
  public static func write(_ fix: TFix) -> String {
    let map: [String: RuntimePayload] = [
      "lat": .double(fix.lat), "lon": .double(fix.lon), "accuracy": .double(fix.accuracy), "timeMs": .int(Int(fix.timeMs)),
    ]
    return (try? JsonText.write(.object(map))) ?? "{}"
  }

  /// A bad or unusable value reads as nil.
  public static func read(_ text: String?) -> TFix? {
    guard let text, case .object(let m)? = try? StrictJson.parse(Array(text.utf16)) else { return nil }
    func num(_ key: String) -> Double? {
      switch m[key] {
      case .int(let i)?: return Double(i)
      case .double(let d)?: return d
      default: return nil
      }
    }
    guard let lat = num("lat"), let lon = num("lon"), let accuracy = num("accuracy"), case .int(let t)? = m["timeMs"] else {
      return nil
    }
    let fix = TFix(lat: lat, lon: lon, accuracy: accuracy, timeMs: Int64(t))
    return fix.isUsable ? fix : nil
  }
}

public enum GeofenceCommitPlan {
  /// The commit for `decision`, or nil when nothing changes and nothing is emitted. `fix` is the trigger fix a pending
  /// SET stores. `stateUpdatedAtSec` moves only when the JS-visible state changes (`0` against non-`0`).
  public static func of(
    _ row: GeofenceTransitionRow, decision d: TDecision, nowMs: Int64, records: [LocationRecordInput], clearInitial: Bool,
    fix: TFix? = nil
  ) -> GeofenceTransitionCommit? {
    // KEEP carries the repaired values (a state 2 row missing either pending value reads as state 1 with none).
    let repaired = row.toTGeofence()
    var pendingAt = repaired.pendingExitAtMs
    var pendingJson = repaired.pendingExitFix.map(GeofencePendingJson.write)
    switch d.pending {
    case .KEEP: break
    case .CLEAR:
      pendingAt = nil
      pendingJson = nil
    case .SET:
      pendingAt = nowMs
      pendingJson = fix.map(GeofencePendingJson.write)
    }
    var dwellDue = row.dwellDueAtMs
    switch d.dwell {
    case .KEEP: break
    case .CANCEL: dwellDue = nil
    case .START: dwellDue = d.dwellDueAtMs
    }
    let old = row.stored.entryState
    let clear = clearInitial && row.initialCheckPending
    let unchanged =
      d.state == old && pendingAt == row.pendingExitAtMs && pendingJson == row.pendingExitFix.map(GeofencePendingJson.write)
      && dwellDue == row.dwellDueAtMs && d.emits.isEmpty && !clear
    if unchanged { return nil }
    return GeofenceTransitionCommit(
      id: row.stored.id, entryState: d.state, stateUpdatedAtSec: (old != 0) != (d.state != 0) ? nowMs / 1000 : nil,
      pendingExitAtMs: pendingAt, pendingExitJson: pendingJson, dwellDueAtMs: dwellDue, hitsDelta: d.emits.count,
      clearInitialCheck: clear, records: records)
  }
}

public struct GeofenceBuiltRecord: Sendable {
  public let recordMap: [String: RuntimePayload]
  /// Nil when persistence excludes geofence records.
  public let input: LocationRecordInput?
}

public enum GeofenceRecord {
  /// The record of one emitted action. The fix time is the trigger fix; `deliveredAtMs` is when the transition arrived.
  /// No `elapsed_realtime_ms`: a trigger fix has no monotonic time. The odometer is read, never changed.
  public static func build(
    fix: TFix, action: EmitAction, identifier: String, geofenceExtras: [String: RuntimePayload]?, deliveredAtMs: Int64,
    ctx: GeofenceRecordContext
  ) -> GeofenceBuiltRecord {
    var map = locationMap(fix, deliveredAtMs: deliveredAtMs, ctx: ctx)
    var block: [String: RuntimePayload] = [
      "identifier": .string(identifier), "action": .string(action.rawValue), "timestamp": .string(iso(deliveredAtMs)),
    ]
    if let geofenceExtras { block["extras"] = .object(geofenceExtras) }
    map["geofence"] = .object(block)

    guard
      PersistencePolicy.shouldPersist(source: .geofence, enabled: ctx.enabled, config: ctx.config),
      case .string(let uuid)? = map["uuid"]
    else { return GeofenceBuiltRecord(recordMap: map, input: nil) }
    let json = LocationJsonSerializer.serialize(.object(map))
    let rendered = PayloadRenderer.render(
      source: .geofence, record: map, extras: persistenceExtras(ctx.config), config: ctx.config, event: "geofence")
    let input = LocationRecordInput(
      uuid: uuid, source: .geofence, event: "geofence", occurredAtMs: fix.timeMs, insertedAtMs: deliveredAtMs,
      recordJson: json, payloadJson: rendered.payloadJson, renderError: rendered.renderError)
    return GeofenceBuiltRecord(recordMap: map, input: input)
  }

  /// The `location` event shape for a fix delivered at `deliveredAtMs` (no geofence block).
  static func locationMap(_ fix: TFix, deliveredAtMs: Int64, ctx: GeofenceRecordContext) -> [String: RuntimePayload] {
    let location = LocationFix(
      latitude: fix.lat, longitude: fix.lon, accuracy: fix.accuracy, timestampMs: fix.timeMs, elapsedRealtimeMs: 0,
      isMoving: ctx.isMoving, odometer: ctx.odometer, extras: persistenceExtras(ctx.config))
    guard case .object(var map) = location.toRecordPayload() else { return [:] }
    map["elapsed_realtime_ms"] = nil
    map["age"] = .double(Double(max(0, deliveredAtMs - fix.timeMs)) / 1000.0)
    return map
  }

  private static func persistenceExtras(_ config: NormalizedConfig) -> [String: RuntimePayload] {
    if case .object(let e)? = config.value(at: "persistence.extras") { return e }
    return [:]
  }

  static func iso(_ epochMs: Int64) -> String {
    let formatter = ISO8601DateFormatter()
    formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    return formatter.string(from: Date(timeIntervalSince1970: Double(epochMs) / 1000.0))
  }
}

public enum GeofenceEventPayload {
  /// `{identifier, action, location, extras?, timestamp}`; `timestamp` is the delivery time.
  public static func geofence(
    identifier: String, action: EmitAction, recordMap: [String: RuntimePayload], extras: [String: RuntimePayload]?,
    deliveredAtMs: Int64
  ) -> RuntimePayload {
    var o: [String: RuntimePayload] = [
      "identifier": .string(identifier), "action": .string(action.rawValue), "location": .object(recordMap),
      "timestamp": .string(GeofenceRecord.iso(deliveredAtMs)),
    ]
    if let extras { o["extras"] = .object(extras) }
    return .object(o)
  }

  /// The `locationfilter` rejection map plus `identifier` and `action`; `trackingAccuracyThreshold` is -1 (not a tracking filter).
  public static func reject(
    recordMap: [String: RuntimePayload], reason: String, accuracy: Double, identifier: String, action: String
  ) -> RuntimePayload {
    .object([
      "location": .object(recordMap), "reason": .string(reason), "accuracy": .double(accuracy),
      "trackingAccuracyThreshold": .double(-1), "identifier": .string(identifier), "action": .string(action),
    ])
  }
}
