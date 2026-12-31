import Foundation

@testable import WiseTrackerCore

/// Runs the shared cases in shared-tests/rpc/. A command becomes {name, arg}; arg is null when the command has none.
enum RpcCases {
  static let functions: Set<String> = ["parseRpc"]

  static func run(function: String, args: [Any]) throws -> Any {
    guard function == "parseRpc", let a = args.first as? [String: Any], let body = a["body"] as? String
    else { throw CaseError.malformed("parseRpc args") }
    let result = RpcParser.parse(body)
    let commands: [[String: Any]] = result.commands.map { ["name": $0.name, "arg": argOf($0)] }
    let invalid: [[String: Any]] = result.invalid.map {
      ["index": Double($0.index), "name": $0.name.map { $0 as Any } ?? NSNull()]
    }
    return ["commands": commands, "invalid": invalid] as [String: Any]
  }

  private static func argOf(_ c: RpcCommand) -> Any {
    switch c {
    case .changePace(let m): return m
    case .setConfig(let m): return RuntimePayload.object(m).toAny()
    case .setOdometer(let v): return v
    case .addGeofence(let m): return RuntimePayload.object(m).toAny()
    case .addGeofences(let l): return RuntimePayload.array(l.map { .object($0) }).toAny()
    case .removeGeofence(let s): return s
    case .removeGeofences(let l): return l.map { $0 as Any } ?? NSNull()
    case .uploadLog(let u): return u
    default: return NSNull()
    }
  }
}
