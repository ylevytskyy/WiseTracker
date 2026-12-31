import Foundation

@testable import WiseTrackerCore

/// Runs the shared cases for renderPayload, buildUploadBody, chunkSize and mergeHeaders.
enum PayloadCases {
  static let functions: Set<String> = ["renderPayload", "buildUploadBody", "chunkSize", "mergeHeaders"]

  static func run(function: String, args: [Any]) throws -> Any {
    switch function {
    case "renderPayload":
      guard let a = args.first as? [String: Any],
        let sourceName = a["source"] as? String, let source = source(named: sourceName),
        let record = dictArg(a["record"]),
        let extras = dictArg(a["extras"]),
        let template = a["template"] as? String,
        let geofenceTemplate = a["geofenceTemplate"] as? String,
        let format = a["timestampFormat"] as? String
      else { throw CaseError.malformed("renderPayload args") }
      let rendered = PayloadRenderer.render(
        source: source, record: record, extras: extras, locationTemplate: template,
        geofenceTemplate: geofenceTemplate, timestampFormat: format)
      guard let payload = rendered.payloadJson else { return ["error": true] as [String: Any] }
      let parsed = try JSONSerialization.jsonObject(
        with: Data(payload.utf8), options: [.fragmentsAllowed])
      return ["payload": parsed] as [String: Any]
    case "buildUploadBody":
      guard let a = args.first as? [String: Any],
        let payloads = a["payloads"] as? [String],
        let batch = a["batch"] as? Bool,
        let root = a["rootProperty"] as? String,
        let params = dictArg(a["params"])
      else { throw CaseError.malformed("buildUploadBody args") }
      let result = UploadBody.build(payloads: payloads, batch: batch, rootProperty: root, params: params)
      if let body = result.body {
        return ["body": try JSONSerialization.jsonObject(with: Data(body.utf8), options: [.fragmentsAllowed])]
          as [String: Any]
      }
      return ["errorCode": result.errorCode ?? "none"] as [String: Any]
    case "chunkSize":
      guard args.count == 2, let batch = args[0] as? Bool, let max = (args[1] as? NSNumber)?.intValue
      else { throw CaseError.malformed("chunkSize args") }
      if let size = UploadBody.chunkSize(batchSync: batch, maxBatchSize: max) { return size }
      return NSNull()
    case "mergeHeaders":
      guard let a = args.first as? [String: Any],
        let headers = dictArg(a["headers"])
      else { throw CaseError.malformed("mergeHeaders args") }
      return ["headers": UploadHeaders.merge(headers)] as [String: Any]
    default:
      throw CaseError.unknownFunction(function)
    }
  }

  private static func source(named name: String) -> InsertSource? {
    switch name {
    case "TRACKING": return .tracking
    case "GEOFENCE": return .geofence
    case "CURRENT_POSITION": return .currentPosition
    default: return nil
    }
  }

  /// A `{"$number": "NaN"}` object stands for a non-finite number, which JSON cannot hold.
  private static func dictArg(_ value: Any?) -> [String: RuntimePayload]? {
    guard let value, case .object(let o) = revive(value) else { return nil }
    return o
  }

  private static func revive(_ value: Any) -> RuntimePayload {
    if let dict = value as? [String: Any] {
      if dict.count == 1, let marker = dict["$number"] as? String {
        switch marker {
        case "NaN": return .double(Double.nan)
        case "Infinity": return .double(Double.infinity)
        case "-Infinity": return .double(-Double.infinity)
        default: return .null
        }
      }
      return .object(dict.mapValues { revive($0) })
    }
    if let arr = value as? [Any] { return .array(arr.map { revive($0) }) }
    return RuntimePayload.fromAny(value)
  }
}
