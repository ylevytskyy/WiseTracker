import Foundation

/// Plain-text rules the authorization helpers share. ASCII only, so both languages agree.
enum AuthText {
  static func isBlank(_ s: String) -> Bool {
    s.utf16.allSatisfy { $0 == 0x20 || $0 == 0x09 || $0 == 0x0D || $0 == 0x0A }
  }

  static func trim(_ s: String) -> String {
    var units = Array(s.utf16)
    func blank(_ u: UInt16) -> Bool { u == 0x20 || u == 0x09 || u == 0x0D || u == 0x0A }
    while let last = units.last, blank(last) { units.removeLast() }
    while let first = units.first, blank(first) { units.removeFirst() }
    return String(decoding: units, as: UTF16.self)
  }

  /// A plain decimal number: digits with an optional fraction and exponent. No hex, no "inf", no "f" or "d" suffix.
  static func numberFromText(_ s: String) -> Double? {
    let t = trim(s)
    guard t.range(of: "^[+-]?([0-9]+(\\.[0-9]+)?|\\.[0-9]+)([eE][+-]?[0-9]+)?$", options: .regularExpression) != nil
    else { return nil }
    return Double(t)
  }

  /// Replaces each `{name}` of `values` in one pass, so a value that holds a placeholder is never expanded again.
  static func fill(_ text: String, _ values: [String: String]) -> String {
    guard text.contains("{") else { return text }
    let units = Array(text.utf16)
    let marks = values.map { (Array("{\($0.key)}".utf16), Array($0.value.utf16)) }
    var out: [UInt16] = []
    var i = 0
    while i < units.count {
      if units[i] == 0x7B,
        let hit = marks.first(where: { m in
          i + m.0.count <= units.count && Array(units[i..<(i + m.0.count)]) == m.0
        })
      {
        out.append(contentsOf: hit.1)
        i += hit.0.count
        continue
      }
      out.append(units[i])
      i += 1
    }
    return String(decoding: out, as: UTF16.self)
  }

  static func lessByCodeUnit(_ a: String, _ b: String) -> Bool {
    a.utf16.lexicographicallyPrecedes(b.utf16)
  }
}

public struct ExtractedTokens: Sendable, Equatable {
  public var accessToken: String?
  public var refreshToken: String?
  public var expiresAtSeconds: Int64?

  public init(accessToken: String? = nil, refreshToken: String? = nil, expiresAtSeconds: Int64? = nil) {
    self.accessToken = accessToken
    self.refreshToken = refreshToken
    self.expiresAtSeconds = expiresAtSeconds
  }
}

/// Finds the tokens and the expiry in a refresh response (slice 8.3, decision 6). Pure. For each wanted key, in
/// priority order, the response is searched depth-first (an object before its members, members in sorted key
/// order, array elements in order) down to `maxDepth`; the first usable value wins.
public enum TokenExtractor {
  public static let maxDepth = 8
  private static let accessKeys = ["accessToken", "access_token", "token", "id_token", "jwt"]
  private static let refreshKeys = ["refreshToken", "refresh_token"]
  private static let absoluteExpiryKeys = ["expires", "expiresAt", "expires_at", "exp"]
  private static let relativeExpiryKey = "expires_in"
  private static let unixTimeFloor = 1_000_000_000.0
  private static let maxSeconds = 9.0e15

  /// `text` is the response text. Anything that is not JSON gives no tokens.
  public static func extract(text: String, nowSeconds: Int64) -> ExtractedTokens {
    guard let json = try? StrictJson.parse(Array(text.utf16)) else { return ExtractedTokens() }
    return extract(json: json, nowSeconds: nowSeconds)
  }

  /// `json` is a parsed response.
  public static func extract(json: RuntimePayload, nowSeconds: Int64) -> ExtractedTokens {
    let access = firstOf(accessKeys) { find(json, $0, tokenText) }
    let refresh = firstOf(refreshKeys) { find(json, $0, tokenText) }
    var expiresAt: Int64?
    if let rel = find(json, relativeExpiryKey, expiryNumber) {
      expiresAt = nowSeconds + Int64(rel)
    } else {
      expiresAt = firstOf(absoluteExpiryKeys) { key -> Int64? in
        guard let d = find(json, key, expiryNumber) else { return nil }
        return d < unixTimeFloor ? nowSeconds + Int64(d) : Int64(d)
      }
    }
    return ExtractedTokens(accessToken: access, refreshToken: refresh, expiresAtSeconds: expiresAt)
  }

  private static func firstOf<T>(_ keys: [String], _ search: (String) -> T?) -> T? {
    for key in keys { if let v = search(key) { return v } }
    return nil
  }

  private static func tokenText(_ v: RuntimePayload) -> String? {
    if case .string(let s) = v, !AuthText.isBlank(s) { return s }
    return nil
  }

  private static func expiryNumber(_ v: RuntimePayload) -> Double? {
    let d: Double
    switch v {
    case .int(let i): d = Double(i)
    case .double(let x): d = x
    case .string(let s):
      guard let parsed = AuthText.numberFromText(s) else { return nil }
      d = parsed
    default: return nil
    }
    return d.isFinite && abs(d) < maxSeconds ? d : nil
  }

  private static func find<T>(_ node: RuntimePayload, _ key: String, _ pick: (RuntimePayload) -> T?, _ depth: Int = 0)
    -> T?
  {
    if depth > maxDepth { return nil }
    switch node {
    case .object(let dict):
      if let value = dict[key], let hit = pick(value) { return hit }
      for name in dict.keys.sorted(by: AuthText.lessByCodeUnit) {
        if let hit = find(dict[name]!, key, pick, depth + 1) { return hit }
      }
    case .array(let items):
      for item in items { if let hit = find(item, key, pick, depth + 1) { return hit } }
    default:
      break
    }
    return nil
  }
}

public struct RefreshRequest: Sendable, Equatable {
  public var url: String
  public var headers: [String: String]
  public var body: String
  public var json: Bool
}

/// Builds the refresh POST (decision 5). Pure.
public enum RefreshRequestBuilder {
  private static let form = "application/x-www-form-urlencoded"

  public static func build(
    refreshUrl: String, refreshHeaders: [String: String]?, refreshPayload: [String: String], accessToken: String,
    refreshToken: String
  ) -> RefreshRequest {
    let tokens = ["accessToken": accessToken, "refreshToken": refreshToken]
    var headers: [String: String] = [:]
    for (name, value) in refreshHeaders ?? ["Authorization": "Bearer {accessToken}"] {
      headers[name] = AuthText.fill(value, tokens)
    }
    let contentType = headers.first(where: { $0.key.lowercased() == "content-type" })?.value
    let json: Bool
    if let contentType {
      let mediaType = contentType.split(separator: ";", maxSplits: 1, omittingEmptySubsequences: false).first ?? ""
      json = AuthText.trim(String(mediaType)).lowercased() == "application/json"
    } else {
      json = false
      headers["Content-Type"] = form
    }
    let payload = refreshPayload.mapValues { AuthText.fill($0, ["refreshToken": refreshToken]) }
    let body: String
    if json {
      body = (try? JsonText.write(.object(payload.mapValues { .string($0) }))) ?? "{}"
    } else {
      body = formEncode(payload)
    }
    return RefreshRequest(url: refreshUrl, headers: headers, body: body, json: json)
  }

  private static func formEncode(_ fields: [String: String]) -> String {
    fields.keys.sorted(by: AuthText.lessByCodeUnit).map { "\(encode($0))=\(encode(fields[$0]!))" }.joined(
      separator: "&")
  }

  /// application/x-www-form-urlencoded: letters, digits and - . _ ~ stay, a space is +, every other UTF-8 byte is %XX.
  private static func encode(_ s: String) -> String {
    let hex = Array("0123456789ABCDEF")
    var out = ""
    for b in s.utf8 {
      let c = Int(b)
      switch c {
      case 0x61...0x7A, 0x41...0x5A, 0x30...0x39, 0x2D, 0x2E, 0x5F, 0x7E:
        out.append(Character(UnicodeScalar(UInt8(c))))
      case 0x20:
        out.append("+")
      default:
        out.append("%")
        out.append(hex[c >> 4])
        out.append(hex[c & 15])
      }
    }
    return out
  }
}

/// The upload `Authorization` header (decision 2). Pure.
public enum AuthHeader {
  /// With a non-blank `accessToken`, `headers` without any `Authorization` (any case) plus ours; otherwise `headers` unchanged.
  public static func apply(_ headers: [String: String], strategy: String, accessToken: String) -> [String: String] {
    if AuthText.isBlank(accessToken) { return headers }
    var out = headers.filter { $0.key.lowercased() != "authorization" }
    out["Authorization"] = strategy.uppercased() == "SAS" ? accessToken : "Bearer \(accessToken)"
    return out
  }
}

/// Masks known secrets in text before it is logged or emitted (decision 9). Pure.
public enum SecretRedactor {
  public static let marker = "[REDACTED]"

  /// Replaces every occurrence of each non-empty secret, whole (never a prefix), in one pass; at a position the longest
  /// match wins. Besides the exact text a secret is also found in its encoded forms, each character on its own either
  /// plain or encoded: JSON (`\"`, `\\`, `\/`, `\b \f \n \r \t`, `\uXXXX` per UTF-16 unit) and form or percent
  /// encoding (`%XX` per UTF-8 byte, a space as `+`). Hex digits match in either case; other characters match exactly.
  public static func redact(_ text: String, secrets: [String]) -> String {
    var seen = Set<String>()
    let live = secrets.filter { !$0.isEmpty && seen.insert($0).inserted }.map { Array($0.utf16) }
    if live.isEmpty || text.isEmpty { return text }
    let units = Array(text.utf16)
    let mark = Array(marker.utf16)
    let firsts = Set(live.map { $0[0] })
    let compiled = live.map { (json: steps($0, json: true), percent: steps($0, json: false)) }
    var out: [UInt16] = []
    var i = 0
    while i < units.count {
      var end = -1
      let c = units[i]
      // Only a plain first character, an escape start (\ or %) or a plus (an encoded space) can begin a match.
      if firsts.contains(c) || c == 0x5C || c == 0x25 || c == 0x2B {
        for secret in compiled {
          end = max(end, matchEnd(units, i, secret.json), matchEnd(units, i, secret.percent))
        }
      }
      if end > i {
        out.append(contentsOf: mark)
        i = end
      } else {
        out.append(units[i])
        i += 1
      }
    }
    return String(decoding: out, as: UTF16.self)
  }

  /// One character of a secret: the alternatives that match it (plain or escaped) and its case-insensitive hex escape.
  private struct Step {
    var fixed: [[UInt16]]
    var hex: [UInt16]
  }

  /// The steps of `secret` for the JSON or the percent family, built once per call instead of once per text position.
  private static func steps(_ secret: [UInt16], json: Bool) -> [Step] {
    var out: [Step] = []
    var k = 0
    while k < secret.count {
      var width = 1
      if !json, UTF16.isLeadSurrogate(secret[k]), k + 1 < secret.count, UTF16.isTrailSurrogate(secret[k + 1]) {
        width = 2
      }
      let unit = Array(secret[k..<(k + width)])
      out.append(Step(fixed: fixedAlternatives(unit, json: json), hex: hexAlternative(unit, json: json)))
      k += width
    }
    return out
  }

  /// The end of the longest match of a secret's steps that starts at `start`, or -1.
  private static func matchEnd(_ text: [UInt16], _ start: Int, _ steps: [Step]) -> Int {
    var positions = [start]
    var next: [Int] = []
    for step in steps {
      if positions.isEmpty { break }
      next.removeAll(keepingCapacity: true)
      for p in positions {
        for alt in step.fixed where hasPrefix(text, p, alt, foldCase: false) {
          if !next.contains(p + alt.count) { next.append(p + alt.count) }
        }
        if hasPrefix(text, p, step.hex, foldCase: true), !next.contains(p + step.hex.count) {
          next.append(p + step.hex.count)
        }
      }
      swap(&positions, &next)
    }
    return positions.max() ?? -1
  }

  private static func hasPrefix(_ text: [UInt16], _ at: Int, _ alt: [UInt16], foldCase: Bool) -> Bool {
    if at + alt.count > text.count { return false }
    for (j, a) in alt.enumerated() {
      let t = text[at + j]
      if t == a { continue }
      if foldCase, fold(t) == fold(a) { continue }
      return false
    }
    return true
  }

  private static func fold(_ u: UInt16) -> UInt16 { (u >= 0x41 && u <= 0x5A) ? u + 0x20 : u }

  private static func fixedAlternatives(_ unit: [UInt16], json: Bool) -> [[UInt16]] {
    let c = unit[0]
    if !json { return c == 0x20 ? [unit, [0x2B]] : [unit] }
    let named: Character?
    switch c {
    case 0x22: named = "\""
    case 0x5C: named = "\\"
    case 0x2F: named = "/"
    case 0x08: named = "b"
    case 0x0C: named = "f"
    case 0x0A: named = "n"
    case 0x0D: named = "r"
    case 0x09: named = "t"
    default: named = nil
    }
    guard let named else { return [unit] }
    return [unit, [0x5C] + Array(String(named).utf16)]
  }

  /// The escape whose hex digits compare without regard to case: `\uXXXX`, or `%XX` per UTF-8 byte.
  private static func hexAlternative(_ unit: [UInt16], json: Bool) -> [UInt16] {
    let digits = Array("0123456789abcdef".utf16)
    if json {
      let u = unit[0]
      return [0x5C, 0x75] + [12, 8, 4, 0].map { digits[Int((u >> UInt16($0)) & 0xF)] }
    }
    var alt: [UInt16] = []
    for byte in String(decoding: unit, as: UTF16.self).utf8 {
      alt.append(0x25)
      alt.append(digits[Int(byte >> 4)])
      alt.append(digits[Int(byte & 0xF)])
    }
    return alt
  }

  /// A parsed refresh response for the `authorization` event: every string under a token-like key (a key whose letters
  /// and digits, in lower case, contain token, jwt, secret, password or authorization) becomes the marker, at any
  /// depth below it; any other string has the `secrets` masked.
  public static func redactResponse(_ json: RuntimePayload, secrets: [String], underSecretKey: Bool = false)
    -> RuntimePayload
  {
    switch json {
    case .string(let s):
      return .string(underSecretKey ? marker : redact(s, secrets: secrets))
    case .object(let dict):
      return .object(
        dict.reduce(into: [String: RuntimePayload]()) { out, entry in
          out[entry.key] = redactResponse(
            entry.value, secrets: secrets, underSecretKey: underSecretKey || isSecretKey(entry.key))
        })
    case .array(let items):
      return .array(items.map { redactResponse($0, secrets: secrets, underSecretKey: underSecretKey) })
    default:
      return json
    }
  }

  private static func isSecretKey(_ key: String) -> Bool {
    let plain = key.lowercased().unicodeScalars.filter { ($0.value >= 0x61 && $0.value <= 0x7A) || ($0.value >= 0x30 && $0.value <= 0x39) }
    let text = String(String.UnicodeScalarView(plain))
    return ["token", "jwt", "secret", "password", "authorization"].contains { text.contains($0) }
  }
}
