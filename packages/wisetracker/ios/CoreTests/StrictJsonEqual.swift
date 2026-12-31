import Foundation

/// Strict structural equality for parsed JSON. A boolean equals only a boolean (1 != true),
/// numbers compare by value (1 == 1.0), objects key-wise, arrays element-wise.
enum StrictJsonEqual {
  static func isBool(_ n: NSNumber) -> Bool { CFGetTypeID(n) == CFBooleanGetTypeID() }

  static func equal(_ a: Any, _ b: Any) -> Bool {
    if a is NSNull || b is NSNull { return a is NSNull && b is NSNull }
    if let x = a as? NSNumber {
      guard let y = b as? NSNumber else { return false }
      if isBool(x) || isBool(y) { return isBool(x) && isBool(y) && x.boolValue == y.boolValue }
      return x.doubleValue == y.doubleValue
    }
    if let x = a as? String {
      guard let y = b as? String else { return false }
      return x == y
    }
    if let x = a as? [String: Any] {
      guard let y = b as? [String: Any], x.count == y.count else { return false }
      for (k, v) in x {
        guard let w = y[k], equal(v, w) else { return false }
      }
      return true
    }
    if let x = a as? [Any] {
      guard let y = b as? [Any], x.count == y.count else { return false }
      return zip(x, y).allSatisfy { equal($0, $1) }
    }
    return false
  }
}
