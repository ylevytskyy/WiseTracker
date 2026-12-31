import Foundation

@testable import WiseTrackerCore

/// Runs the shared cases in shared-tests/authorization/. Failure text never carries a value: the cases hold token-like strings.
enum AuthorizationCases {
  static let functions: Set<String> = ["extractTokens", "buildRefreshRequest", "applyAuthHeader", "redactSecrets", "redactResponse"]

  static func run(function: String, args: [Any]) throws -> Any {
    guard let a = args.first as? [String: Any] else { throw CaseError.malformed("\(function) args") }
    switch function {
    case "extractTokens":
      guard let body = a["body"] as? String, let now = (a["nowSeconds"] as? NSNumber)?.int64Value
      else { throw CaseError.malformed("extractTokens args") }
      let t = TokenExtractor.extract(text: body, nowSeconds: now)
      return [
        "accessToken": t.accessToken.map { $0 as Any } ?? NSNull(),
        "refreshToken": t.refreshToken.map { $0 as Any } ?? NSNull(),
        "expiresAt": t.expiresAtSeconds.map { Double($0) as Any } ?? NSNull(),
      ] as [String: Any]
    case "buildRefreshRequest":
      guard let url = a["refreshUrl"] as? String, let payload = a["refreshPayload"] as? [String: String],
        let access = a["accessToken"] as? String, let refresh = a["refreshToken"] as? String
      else { throw CaseError.malformed("buildRefreshRequest args") }
      let headers = a["refreshHeaders"] as? [String: String]  // JSON null arrives as NSNull, which is nil here
      let r = RefreshRequestBuilder.build(
        refreshUrl: url, refreshHeaders: headers, refreshPayload: payload, accessToken: access, refreshToken: refresh)
      return ["url": r.url, "headers": r.headers, "body": r.body, "json": r.json] as [String: Any]
    case "applyAuthHeader":
      guard let headers = a["headers"] as? [String: String], let strategy = a["strategy"] as? String,
        let token = a["accessToken"] as? String
      else { throw CaseError.malformed("applyAuthHeader args") }
      return ["headers": AuthHeader.apply(headers, strategy: strategy, accessToken: token)] as [String: Any]
    case "redactSecrets":
      guard let text = a["text"] as? String, let secrets = a["secrets"] as? [String]
      else { throw CaseError.malformed("redactSecrets args") }
      return SecretRedactor.redact(text, secrets: secrets)
    case "redactResponse":
      guard let body = a["body"] as? String, let secrets = a["secrets"] as? [String]
      else { throw CaseError.malformed("redactResponse args") }
      let redacted = SecretRedactor.redactResponse(try StrictJson.parse(Array(body.utf16)), secrets: secrets)
      return redacted.toAny()
    default:
      throw CaseError.unknownFunction(function)
    }
  }

  /// Names the differing top-level keys only.
  static func describeMismatch(expected: Any, actual: Any) -> String {
    if let e = expected as? [String: Any], let a = actual as? [String: Any] {
      let keys = Set(e.keys).union(a.keys).filter { k in
        guard let x = e[k], let y = a[k] else { return true }
        return !StrictJsonEqual.equal(x, y)
      }.sorted()
      return "differs at \(keys) (values not shown)"
    }
    return "differs (values not shown)"
  }
}
