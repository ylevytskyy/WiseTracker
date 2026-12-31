import Foundation

public struct RenderedPayload: Equatable, Sendable {
  public let payloadJson: String?
  public let renderError: String?
  public init(payloadJson: String?, renderError: String?) {
    self.payloadJson = payloadJson
    self.renderError = renderError
  }
}

/// Renders the upload JSON of one record when it is inserted (phase-4 §4.6, slice 8.1).
/// Tags are replaced by values, never evaluated. Same rules as the Kotlin PayloadRenderer.
/// Errors and logs name tags, positions and keys only, never record values.
public enum PayloadRenderer {
  private static let coordTags: Set<String> = [
    "latitude", "longitude", "accuracy", "speed", "heading", "altitude", "altitude_accuracy",
  ]
  private static let topTags: Set<String> = [
    "timestamp", "uuid", "event", "odometer", "mock", "is_moving", "timestampMeta",
  ]
  private static let nestedTags: Set<String> = [
    "activity.type", "activity.confidence", "battery.level", "battery.is_charging",
  ]
  private static let geofenceTags: Set<String> = ["geofence.identifier", "geofence.action"]
  private static let maxNameInError = 64

  private struct RenderFailure: Error {
    let reason: String
  }

  public static func render(
    source: InsertSource,
    record: [String: RuntimePayload],
    extras: [String: RuntimePayload],
    config: NormalizedConfig,
    diag: DiagSink? = nil,
    event: String? = nil
  ) -> RenderedPayload {
    func string(_ key: String, _ fallback: String) -> String {
      if case .string(let s)? = config.value(at: key) { return s }
      return fallback
    }
    return render(
      source: source, record: record, extras: extras,
      locationTemplate: string("persistence.locationTemplate", ""),
      geofenceTemplate: string("persistence.geofenceTemplate", ""),
      timestampFormat: string("persistence.timestampFormat", "iso"),
      diag: diag, event: event)
  }

  public static func render(
    source: InsertSource,
    record: [String: RuntimePayload],
    extras: [String: RuntimePayload],
    locationTemplate: String,
    geofenceTemplate: String,
    timestampFormat: String,
    diag: DiagSink? = nil,
    event: String? = nil
  ) -> RenderedPayload {
    let template = source == .geofence ? geofenceTemplate : locationTemplate
    do {
      let json: String
      if isBlank(template) {
        json = try publicRecord(record, timestampFormat: timestampFormat)
      } else {
        json = try renderTemplate(
          source: source, template: template, record: record, extras: extras, diag: diag, event: event)
      }
      return RenderedPayload(payloadJson: json, renderError: nil)
    } catch let e as PayloadJsonError {
      return fail(e.reason, diag)
    } catch let e as RenderFailure {
      return fail(e.reason, diag)
    } catch {
      return fail("render failed", diag)
    }
  }

  private static func fail(_ reason: String, _ diag: DiagSink?) -> RenderedPayload {
    diag?.log("event=payloadRender error=\(reason.replacingOccurrences(of: "\n", with: " "))")
    return RenderedPayload(payloadJson: nil, renderError: reason)
  }

  /// Blank means only space, tab, line feed, carriage return, form feed or vertical tab.
  private static func isBlank(_ s: String) -> Bool { s.utf16.allSatisfy(isTagSpace) }

  private static func isTagSpace(_ c: UInt16) -> Bool {
    c == 0x20 || c == 0x09 || c == 0x0A || c == 0x0D || c == 0x0C || c == 0x0B
  }

  private static func publicRecord(_ record: [String: RuntimePayload], timestampFormat: String) throws -> String {
    guard timestampFormat.lowercased() == "epoch" else { return try JsonText.write(.object(record)) }
    guard case .string(let ts)? = record["timestamp"], let ms = epochMs(iso: ts) else {
      throw RenderFailure(reason: "timestamp is not ISO-8601")
    }
    var copy = record
    copy["timestamp"] = .int(ms)
    return try JsonText.write(.object(copy))
  }

  private static func epochMs(iso: String) -> Int? {
    let withFraction = ISO8601DateFormatter()
    withFraction.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
    let plain = ISO8601DateFormatter()
    plain.formatOptions = [.withInternetDateTime]
    guard let date = withFraction.date(from: iso) ?? plain.date(from: iso) else { return nil }
    return Int((date.timeIntervalSince1970 * 1000).rounded())
  }

  private static func renderTemplate(
    source: InsertSource,
    template: String,
    record: [String: RuntimePayload],
    extras: [String: RuntimePayload],
    diag: DiagSink?,
    event: String?
  ) throws -> String {
    let t = Array(template.utf16)
    var text: [UInt16] = []
    text.reserveCapacity(t.count + 64)
    var i = 0
    while i < t.count {
      if let (name, end) = tag(in: t, at: i) {
        text.append(contentsOf: try tagValue(source: source, name: name, record: record, event: event).utf16)
        i = end
      } else {
        text.append(t[i])
        i += 1
      }
    }
    switch try StrictJson.parse(text) {
    case .object(var dict):
      for (k, v) in extras { dict[k] = v }
      return try JsonText.write(.object(dict))
    case .array(let items):
      if !extras.isEmpty { diag?.log("event=payloadRender warning=arrayTemplateExtrasOmitted") }
      return try JsonText.write(.array(items))
    default:
      throw RenderFailure(reason: "template result is not an object or array")
    }
  }

  private static func isAsciiLetter(_ c: UInt16) -> Bool { (c >= 0x61 && c <= 0x7A) || (c >= 0x41 && c <= 0x5A) }

  /// The tag name and the index after its closing percent-angle, if a tag starts at [start].
  private static func tag(in t: [UInt16], at start: Int) -> (String, Int)? {
    guard start + 3 <= t.count, t[start] == 0x3C, t[start + 1] == 0x25, t[start + 2] == 0x3D else { return nil }
    var i = start + 3
    while i < t.count, isTagSpace(t[i]) { i += 1 }
    let nameStart = i
    guard i < t.count, isAsciiLetter(t[i]) || t[i] == 0x5F else { return nil }
    while i < t.count, isAsciiLetter(t[i]) || (t[i] >= 0x30 && t[i] <= 0x39) || t[i] == 0x5F || t[i] == 0x2E {
      i += 1
    }
    let name = String(decoding: t[nameStart..<i], as: UTF16.self)
    while i < t.count, isTagSpace(t[i]) { i += 1 }
    guard i + 2 <= t.count, t[i] == 0x25, t[i + 1] == 0x3E else { return nil }
    return (name, i + 2)
  }

  private static func object(_ p: RuntimePayload?) -> [String: RuntimePayload]? {
    if case .object(let o)? = p { return o }
    return nil
  }

  private static func tagValue(
    source: InsertSource, name: String, record: [String: RuntimePayload], event: String?
  ) throws -> String {
    let known =
      coordTags.contains(name) || topTags.contains(name) || nestedTags.contains(name)
      || (source == .geofence && geofenceTags.contains(name))
    guard known else { throw RenderFailure(reason: "unknown tag \(name.prefix(maxNameInError))") }
    let value: RuntimePayload?
    if coordTags.contains(name) {
      value = object(record["coords"])?[name]
    } else if name == "event" {
      value = event.map { .string($0) } ?? record[name]
    } else if topTags.contains(name) {
      value = record[name]
    } else {
      let parts = name.split(separator: ".", maxSplits: 1).map(String.init)
      value = object(record[parts[0]])?[parts[1]]
    }
    switch value {
    case nil, .null?: return "null"
    case .string(let s)?: return JsonText.escapeContents(s)
    case let v?: return try JsonText.write(v)
    }
  }
}

public enum UploadBody {
  public struct Result: Equatable, Sendable {
    public let body: String?
    public let errorCode: String?
    public init(body: String?, errorCode: String?) {
      self.body = body
      self.errorCode = errorCode
    }
  }

  private static let defaultRoot = "location"

  public static func build(
    payloads: [String], batch: Bool, rootProperty: String, params: [String: RuntimePayload]
  ) -> Result {
    if payloads.isEmpty { return Result(body: nil, errorCode: "NO_RECORDS") }
    if !batch && payloads.count != 1 { return Result(body: nil, errorCode: "SINGLE_REQUIRES_ONE_RECORD") }
    do {
      var records: [RuntimePayload] = []
      for p in payloads {
        let parsed = try StrictJson.parse(Array(p.utf16))
        switch parsed {
        case .object, .array: records.append(parsed)
        default: return Result(body: nil, errorCode: "INVALID_PAYLOAD")
        }
      }
      let root = rootProperty.isEmpty ? defaultRoot : rootProperty
      let body: RuntimePayload
      if root == "." {
        if batch || isArray(records[0]) {
          if !params.isEmpty { return Result(body: nil, errorCode: "ROOT_ARRAY_WITH_PARAMS") }
          body = batch ? .array(records) : records[0]
        } else {
          var merged = params
          if case .object(let fields) = records[0] { for (k, v) in fields { merged[k] = v } }
          body = .object(merged)
        }
      } else {
        var out = params
        out[root] = batch ? .array(records) : records[0]
        body = .object(out)
      }
      return Result(body: try JsonText.write(body), errorCode: nil)
    } catch {
      return Result(body: nil, errorCode: "INVALID_PAYLOAD")
    }
  }

  private static func isArray(_ p: RuntimePayload) -> Bool {
    if case .array = p { return true }
    return false
  }

  /// Records per request. Nil means no limit.
  public static func chunkSize(batchSync: Bool, maxBatchSize: Int) -> Int? {
    if !batchSync { return 1 }
    return maxBatchSize <= 0 ? nil : maxBatchSize
  }
}

public enum UploadHeaders {
  /// Configured string headers plus Content-Type: application/json. Dropped keys are logged by name only.
  public static func merge(_ configured: [String: RuntimePayload], diag: DiagSink? = nil) -> [String: String] {
    var out: [String: String] = [:]
    var dropped: [String] = []
    for (key, value) in configured {
      guard case .string(let s) = value else {
        dropped.append(safeName(key))
        continue
      }
      if key.lowercased() == "content-type" { continue }
      out[key] = s
    }
    out["Content-Type"] = "application/json"
    if !dropped.isEmpty { diag?.log("event=uploadHeaders dropped=\(dropped.sorted().joined(separator: ","))") }
    return out
  }

  private static func safeName(_ key: String) -> String {
    String(
      key.prefix(64).map { ch -> Character in
        if let a = ch.asciiValue, a >= 0x21, a <= 0x7E, ch != ",", ch != "=" { return ch }
        return "?"
      })
  }
}
