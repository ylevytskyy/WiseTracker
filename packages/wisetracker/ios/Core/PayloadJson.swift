import Foundation

/// Strict JSON reading and writing for upload payloads. Same rules as the Kotlin PayloadJson.kt.
/// Errors carry only a position, never any of the text being read.
struct PayloadJsonError: Error {
  let reason: String
}

enum StrictJson {
  static let maxDepth = 100

  /// Objects become [String: RuntimePayload], integers .int, other numbers .double.
  /// Positions are UTF-16 offsets, like the Kotlin parser.
  static func parse(_ text: [UInt16]) throws -> RuntimePayload {
    var p = Parser(s: text)
    p.skipWs()
    let value = try p.value(0)
    p.skipWs()
    if p.i != text.count { throw p.fail() }
    return value
  }

  private struct Parser {
    let s: [UInt16]
    var i = 0

    init(s: [UInt16]) { self.s = s }

    func fail() -> PayloadJsonError { PayloadJsonError(reason: "invalid JSON at position \(i)") }

    mutating func skipWs() {
      while i < s.count, s[i] == 0x20 || s[i] == 0x09 || s[i] == 0x0A || s[i] == 0x0D { i += 1 }
    }

    static func isDigit(_ c: UInt16) -> Bool { c >= 0x30 && c <= 0x39 }

    mutating func value(_ depth: Int) throws -> RuntimePayload {
      if depth > StrictJson.maxDepth {
        throw PayloadJsonError(reason: "JSON nested deeper than \(StrictJson.maxDepth) at position \(i)")
      }
      guard i < s.count else { throw fail() }
      let c = s[i]
      switch c {
      case 0x7B: return try obj(depth)
      case 0x5B: return try arr(depth)
      case 0x22: return .string(try str())
      case 0x74: return try literal("true", .bool(true))
      case 0x66: return try literal("false", .bool(false))
      case 0x6E: return try literal("null", .null)
      default:
        if c == 0x2D || Parser.isDigit(c) { return try num() }
        throw fail()
      }
    }

    mutating func literal(_ word: String, _ v: RuntimePayload) throws -> RuntimePayload {
      let units = Array(word.utf16)
      guard i + units.count <= s.count, Array(s[i..<(i + units.count)]) == units else { throw fail() }
      i += units.count
      return v
    }

    mutating func num() throws -> RuntimePayload {
      let start = i
      if s[i] == 0x2D { i += 1 }
      guard i < s.count else { throw fail() }
      if s[i] == 0x30 {
        i += 1
      } else if s[i] >= 0x31 && s[i] <= 0x39 {
        while i < s.count, Parser.isDigit(s[i]) { i += 1 }
      } else {
        throw fail()
      }
      var integral = true
      if i < s.count, s[i] == 0x2E {
        integral = false
        i += 1
        guard i < s.count, Parser.isDigit(s[i]) else { throw fail() }
        while i < s.count, Parser.isDigit(s[i]) { i += 1 }
      }
      if i < s.count, s[i] == 0x65 || s[i] == 0x45 {
        integral = false
        i += 1
        if i < s.count, s[i] == 0x2B || s[i] == 0x2D { i += 1 }
        guard i < s.count, Parser.isDigit(s[i]) else { throw fail() }
        while i < s.count, Parser.isDigit(s[i]) { i += 1 }
      }
      let text = String(decoding: s[start..<i], as: UTF16.self)
      if integral, let n = Int(text) { return .int(n) }
      guard let d = Double(text), d.isFinite else {
        i = start
        throw fail()
      }
      return .double(d)
    }

    mutating func hex4() throws -> UInt16 {
      guard i + 4 <= s.count else { throw fail() }
      var v: UInt16 = 0
      for k in 0..<4 {
        let c = s[i + k]
        let d: UInt16
        switch c {
        case 0x30...0x39: d = c - 0x30
        case 0x41...0x46: d = c - 0x41 + 10
        case 0x61...0x66: d = c - 0x61 + 10
        default:
          i += k
          throw fail()
        }
        v = v * 16 + d
      }
      i += 4
      return v
    }

    mutating func str() throws -> String {
      i += 1
      var units: [UInt16] = []
      while true {
        guard i < s.count else { throw fail() }
        let c = s[i]
        if c == 0x22 {
          i += 1
          return String(decoding: units, as: UTF16.self)
        }
        if c < 0x20 { throw fail() }
        if c == 0x5C {
          i += 1
          guard i < s.count else { throw fail() }
          switch s[i] {
          case 0x22: units.append(0x22)
          case 0x5C: units.append(0x5C)
          case 0x2F: units.append(0x2F)
          case 0x62: units.append(0x08)
          case 0x66: units.append(0x0C)
          case 0x6E: units.append(0x0A)
          case 0x72: units.append(0x0D)
          case 0x74: units.append(0x09)
          case 0x75:
            i += 1
            units.append(try hex4())
            continue
          default: throw fail()
          }
          i += 1
        } else {
          units.append(c)
          i += 1
        }
      }
    }

    mutating func arr(_ depth: Int) throws -> RuntimePayload {
      i += 1
      var out: [RuntimePayload] = []
      skipWs()
      if i < s.count, s[i] == 0x5D {
        i += 1
        return .array(out)
      }
      while true {
        skipWs()
        out.append(try value(depth + 1))
        skipWs()
        guard i < s.count else { throw fail() }
        let c = s[i]
        i += 1
        if c == 0x2C { continue }
        if c == 0x5D { return .array(out) }
        i -= 1
        throw fail()
      }
    }

    mutating func obj(_ depth: Int) throws -> RuntimePayload {
      i += 1
      var out: [String: RuntimePayload] = [:]
      skipWs()
      if i < s.count, s[i] == 0x7D {
        i += 1
        return .object(out)
      }
      while true {
        skipWs()
        guard i < s.count, s[i] == 0x22 else { throw fail() }
        let key = try str()
        skipWs()
        guard i < s.count, s[i] == 0x3A else { throw fail() }
        i += 1
        skipWs()
        out[key] = try value(depth + 1)
        skipWs()
        guard i < s.count else { throw fail() }
        let c = s[i]
        i += 1
        if c == 0x2C { continue }
        if c == 0x7D { return .object(out) }
        i -= 1
        throw fail()
      }
    }
  }
}

enum JsonText {
  /// Compact JSON with object keys sorted by UTF-16 code units. NaN and infinite numbers become null.
  static func write(_ value: RuntimePayload) throws -> String {
    var out = ""
    try write(value, into: &out, depth: 0)
    return out
  }

  /// ECMAScript Number::toString: shortest round-trip digits, plain notation for 1e-7 <= |x| < 1e21.
  static func number(_ d: Double) -> String {
    if !d.isFinite { return "null" }
    if d == 0 { return "0" }
    // Swift's description gives the shortest round-trip digits; split them from the exponent.
    var text = "\(abs(d))"
    var exp10 = 0
    if let eIndex = text.firstIndex(where: { $0 == "e" || $0 == "E" }) {
      exp10 = Int(text[text.index(after: eIndex)...]) ?? 0
      text = String(text[..<eIndex])
    }
    var intPart = text
    var fracPart = ""
    if let dot = text.firstIndex(of: ".") {
      intPart = String(text[..<dot])
      fracPart = String(text[text.index(after: dot)...])
    }
    var digits = intPart + fracPart
    var n = intPart.count + exp10  // value = 0.DIGITS x 10^n
    while digits.hasPrefix("0") {
      digits.removeFirst()
      n -= 1
    }
    while digits.hasSuffix("0") { digits.removeLast() }
    let k = digits.count
    let body: String
    if k <= n && n <= 21 {
      body = digits + String(repeating: "0", count: n - k)
    } else if 0 < n && n <= 21 {
      let split = digits.index(digits.startIndex, offsetBy: n)
      body = digits[..<split] + "." + digits[split...]
    } else if -6 < n && n <= 0 {
      body = "0." + String(repeating: "0", count: -n) + digits
    } else {
      let e = n - 1
      let mantissa = k == 1 ? digits : String(digits.prefix(1)) + "." + digits.dropFirst()
      body = mantissa + "e" + (e < 0 ? "-" : "+") + String(abs(e))
    }
    return (d < 0 ? "-" : "") + body
  }

  /// The string's JSON-escaped contents, without the outer quotes.
  static func escapeContents(_ s: String) -> String {
    var out = ""
    out.reserveCapacity(s.utf8.count + 8)
    for scalar in s.unicodeScalars {
      switch scalar.value {
      case 0x22: out += "\\\""
      case 0x5C: out += "\\\\"
      case 0x08: out += "\\b"
      case 0x0C: out += "\\f"
      case 0x0A: out += "\\n"
      case 0x0D: out += "\\r"
      case 0x09: out += "\\t"
      case 0..<0x20:
        let hex = Array("0123456789abcdef")
        out += "\\u00"
        out.append(hex[Int(scalar.value >> 4)])
        out.append(hex[Int(scalar.value & 15)])
      default: out.unicodeScalars.append(scalar)
      }
    }
    return out
  }

  private static func write(_ value: RuntimePayload, into out: inout String, depth: Int) throws {
    if depth > StrictJson.maxDepth {
      throw PayloadJsonError(reason: "value nested deeper than \(StrictJson.maxDepth)")
    }
    switch value {
    case .null: out += "null"
    case .bool(let b): out += b ? "true" : "false"
    case .int(let n): out += String(n)
    case .double(let d): out += number(d)
    case .string(let s):
      out += "\""
      out += escapeContents(s)
      out += "\""
    case .array(let items):
      out += "["
      for (index, item) in items.enumerated() {
        if index > 0 { out += "," }
        try write(item, into: &out, depth: depth + 1)
      }
      out += "]"
    case .object(let dict):
      out += "{"
      let keys = dict.keys.sorted { $0.utf16.lexicographicallyPrecedes($1.utf16) }
      for (index, key) in keys.enumerated() {
        if index > 0 { out += "," }
        out += "\""
        out += escapeContents(key)
        out += "\":"
        try write(dict[key] ?? .null, into: &out, depth: depth + 1)
      }
      out += "}"
    }
  }
}
