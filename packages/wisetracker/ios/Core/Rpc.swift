import Foundation

/// One server-to-device command (slice 9.1). `name` is the wire name. Arguments are already validated.
public enum RpcCommand: Sendable, Equatable {
  case start
  case stop
  case startGeofences
  case startSchedule
  case stopSchedule
  case resetOdometer
  case destroyLog
  case destroyLocations
  case changePace(isMoving: Bool)
  case setConfig([String: RuntimePayload])
  /// Finite and at least 0.
  case setOdometer(Double)
  case addGeofence([String: RuntimePayload])
  case addGeofences([[String: RuntimePayload]])
  /// Not empty.
  case removeGeofence(String)
  /// nil removes all geofences; an empty list removes none.
  case removeGeofences([String]?)
  /// An absolute https URL with a host.
  case uploadLog(String)

  public var name: String {
    switch self {
    case .start: return "start"
    case .stop: return "stop"
    case .startGeofences: return "startGeofences"
    case .startSchedule: return "startSchedule"
    case .stopSchedule: return "stopSchedule"
    case .resetOdometer: return "resetOdometer"
    case .destroyLog: return "destroyLog"
    case .destroyLocations: return "destroyLocations"
    case .changePace: return "changePace"
    case .setConfig: return "setConfig"
    case .setOdometer: return "setOdometer"
    case .addGeofence: return "addGeofence"
    case .addGeofences: return "addGeofences"
    case .removeGeofence: return "removeGeofence"
    case .removeGeofences: return "removeGeofences"
    case .uploadLog: return "uploadLog"
    }
  }
}

/// A skipped entry: its position in the batch and its name when that is a known command.
public struct RpcInvalid: Sendable, Equatable {
  public var index: Int
  public var name: String?

  public init(index: Int, name: String?) {
    self.index = index
    self.name = name
  }
}

public struct RpcParseResult: Sendable, Equatable {
  public var commands: [RpcCommand]
  public var invalid: [RpcInvalid]

  public init(commands: [RpcCommand], invalid: [RpcInvalid]) {
    self.commands = commands
    self.invalid = invalid
  }
}

/// Reads the `background_geolocation` commands of a response body (decisions 2 and 3 of slice 9.1). Pure.
public enum RpcParser {
  static let key = "background_geolocation"

  private static let noArgument: [String: RpcCommand] = [
    "start": .start, "stop": .stop, "startGeofences": .startGeofences, "startSchedule": .startSchedule,
    "stopSchedule": .stopSchedule, "resetOdometer": .resetOdometer, "destroyLog": .destroyLog,
    "destroyLocations": .destroyLocations,
  ]
  private static let withArgument: Set<String> = [
    "changePace", "setConfig", "setOdometer", "addGeofence", "addGeofences", "removeGeofence", "removeGeofences",
    "uploadLog",
  ]

  public static func parse(_ body: String) -> RpcParseResult {
    let empty = RpcParseResult(commands: [], invalid: [])
    guard let json = try? StrictJson.parse(Array(body.utf16)),
      case .object(let root) = json, case .array(let list)? = root[key]
    else { return empty }
    var entries = list
    if case .string? = list.first { entries = [.array(list)] }
    var commands: [RpcCommand] = []
    var invalid: [RpcInvalid] = []
    for (index, entry) in entries.enumerated() {
      if case .array(let items) = entry, let command = command(items) {
        commands.append(command)
      } else {
        invalid.append(RpcInvalid(index: index, name: knownName(entry)))
      }
    }
    return RpcParseResult(commands: commands, invalid: invalid)
  }

  private static func knownName(_ entry: RuntimePayload) -> String? {
    guard case .array(let items) = entry, case .string(let name)? = items.first else { return nil }
    return noArgument[name] != nil || withArgument.contains(name) ? name : nil
  }

  private static func command(_ entry: [RuntimePayload]) -> RpcCommand? {
    guard case .string(let name)? = entry.first else { return nil }
    let args = Array(entry.dropFirst())
    if args.count > 1 { return nil }
    if let simple = noArgument[name] { return args.isEmpty ? simple : nil }
    if name == "removeGeofences", args.isEmpty { return .removeGeofences(nil) }
    guard let arg = args.first else { return nil }
    switch (name, arg) {
    case ("changePace", .bool(let b)): return .changePace(isMoving: b)
    case ("setConfig", .object(let o)): return .setConfig(o)
    case ("setOdometer", .int(let n)): return Double(n) >= 0 ? .setOdometer(Double(n)) : nil
    case ("setOdometer", .double(let d)): return d.isFinite && d >= 0 ? .setOdometer(d) : nil
    case ("addGeofence", .object(let o)): return .addGeofence(o)
    case ("addGeofences", .array(let l)):
      var out: [[String: RuntimePayload]] = []
      for item in l {
        guard case .object(let o) = item else { return nil }
        out.append(o)
      }
      return .addGeofences(out)
    case ("removeGeofence", .string(let s)): return s.isEmpty ? nil : .removeGeofence(s)
    case ("removeGeofences", .array(let l)):
      var out: [String] = []
      for item in l {
        guard case .string(let s) = item else { return nil }
        out.append(s)
      }
      return .removeGeofences(out)
    case ("uploadLog", .string(let s)): return isAbsoluteHttps(s) ? .uploadLog(s) : nil
    default: return nil
    }
  }

  /// One rule, identical in the Kotlin core: printable ASCII, https, plain host[:port], well-formed percent escapes.
  private static func isAbsoluteHttps(_ text: String) -> Bool {
    let bytes = Array(text.utf8)
    let banned = Set("<>\"{}|\\^`".utf8)
    if bytes.contains(where: { $0 < 0x21 || $0 > 0x7E || banned.contains($0) }) { return false }
    let prefix = Array("https://".utf8)
    if bytes.count < prefix.count { return false }
    for (i, p) in prefix.enumerated() where lower(bytes[i]) != p { return false }
    let rest = Array(bytes[prefix.count...])
    let end = rest.firstIndex(where: { $0 == 0x2F || $0 == 0x3F || $0 == 0x23 }) ?? rest.count
    let authority = Array(rest[..<end])
    if authority.contains(0x40) { return false }
    var host = authority
    if let colon = authority.firstIndex(of: 0x3A) {
      host = Array(authority[..<colon])
      let port = authority[(colon + 1)...]
      if port.isEmpty || port.count > 5 || !port.allSatisfy({ $0 >= 0x30 && $0 <= 0x39 }) { return false }
      let value = port.reduce(0) { $0 * 10 + Int($1 - 0x30) }
      if value < 1 || value > 65535 { return false }
    }
    if host.isEmpty || host.count > 253 { return false }
    for label in host.split(separator: 0x2E, omittingEmptySubsequences: false) {
      if label.isEmpty || label.count > 63 || label.first == 0x2D || label.last == 0x2D { return false }
      if !label.allSatisfy({ isAlnum($0) || $0 == 0x2D }) { return false }
    }
    let tail = Array(rest[end...])
    var i = 0
    while i < tail.count {
      if tail[i] == 0x25 {
        if i + 2 >= tail.count || !isHex(tail[i + 1]) || !isHex(tail[i + 2]) { return false }
        i += 2
      }
      i += 1
    }
    return true
  }

  private static func lower(_ b: UInt8) -> UInt8 { b >= 0x41 && b <= 0x5A ? b + 32 : b }
  private static func isAlnum(_ b: UInt8) -> Bool {
    (b >= 0x30 && b <= 0x39) || (b >= 0x41 && b <= 0x5A) || (b >= 0x61 && b <= 0x7A)
  }
  private static func isHex(_ b: UInt8) -> Bool {
    (b >= 0x30 && b <= 0x39) || (b >= 0x41 && b <= 0x46) || (b >= 0x61 && b <= 0x66)
  }
}

public enum RpcOutcome: Sendable, Equatable { case done, unsupported }

/// Runs one command and returns when its operation completed. Returns `.unsupported` for a command whose feature
/// is not built yet; throwing means the operation failed. Called on the RPC worker, never on the sync executor.
/// `async` because the runtime operations (`TrackingRuntime`) are `async throws`.
public protocol RpcDispatcher: AnyObject, Sendable {
  func execute(_ command: RpcCommand) async throws -> RpcOutcome
}

/// Reads commands from upload responses and runs them one at a time on its own worker (decision 5 of slice 9.1):
/// a serial queue drained by one task at a time, never the sync executor. `responseBody` parses on the caller's
/// thread, queues the commands and returns at once. Log lines carry the command name and index only, never an
/// argument or the body. The status is ignored: every status carries commands.
public final class RpcService: RpcSink, @unchecked Sendable {
  private enum Item {
    case command(RpcCommand)
    case barrier(CheckedContinuation<Void, Never>)
  }

  private let dispatcher: RpcDispatcher
  private let diag: DiagSink?
  private let lock = NSLock()
  private var queue: [Item] = []
  private var workerRunning = false

  public init(dispatcher: RpcDispatcher, diag: DiagSink?) {
    self.dispatcher = dispatcher
    self.diag = diag
  }

  public func responseBody(status: Int, body: String) {
    let result = RpcParser.parse(body)
    for entry in result.invalid {
      diag?.log("RPC invalid: #\(entry.index)" + (entry.name.map { " \($0)" } ?? ""))
    }
    enqueue(result.commands.map { .command($0) })
  }

  /// Returns once everything queued before the call has run. For tests.
  func drain() async {
    await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in enqueue([.barrier(k)]) }
  }

  private func enqueue(_ items: [Item]) {
    if items.isEmpty { return }
    let start: Bool = lock.withLock {
      queue.append(contentsOf: items)
      if workerRunning { return false }
      workerRunning = true
      return true
    }
    if start { Task { await self.work() } }
  }

  private func work() async {
    while let item = next() {
      switch item {
      case .barrier(let k): k.resume()
      case .command(let command): await run(command)
      }
    }
  }

  private func next() -> Item? {
    lock.withLock {
      if queue.isEmpty {
        workerRunning = false
        return nil
      }
      return queue.removeFirst()
    }
  }

  private func run(_ command: RpcCommand) async {
    do {
      if try await dispatcher.execute(command) == .unsupported {
        diag?.log("RPC unsupported: \(command.name)")
        EngineLog.info("rpc", "run \(command.name) unsupported")
      } else {
        EngineLog.info("rpc", "run \(command.name)")
      }
    } catch {
      diag?.log("RPC failed: \(command.name)")
      EngineLog.warning("rpc", "run \(command.name) failed")
    }
  }
}

/// Runs RPC commands through the same runtime operations JS calls (slice 9.1b), so an RPC `setConfig`, `stop` or
/// `changePace` behaves and emits events exactly like the JS call. Returns once each operation completed; a failed
/// operation throws. `geofences` runs the four geofence commands. `destroyLocations` deletes every stored location
/// row. `runtime` is read on the main actor each time a command runs, so building the dispatcher never hops to the
/// main thread.
public final class RuntimeRpcDispatcher: RpcDispatcher, @unchecked Sendable {
  private let runtime: @MainActor @Sendable () -> TrackingRuntimeCore
  private let destroyLocations: @Sendable () throws -> Void
  private let geofences: GeofenceService

  public init(
    runtime: @escaping @MainActor @Sendable () -> TrackingRuntimeCore,
    destroyLocations: @escaping @Sendable () throws -> Void,
    geofences: GeofenceService
  ) {
    self.runtime = runtime
    self.destroyLocations = destroyLocations
    self.geofences = geofences
  }

  public func execute(_ command: RpcCommand) async throws -> RpcOutcome {
    let runtime = await self.runtime()
    switch command {
    case .start: _ = try await runtime.start()
    case .stop: _ = try await runtime.stop()
    case .startGeofences: _ = try await runtime.startGeofences()
    case .changePace(let isMoving): _ = try await runtime.changePace(isMoving: isMoving)
    case .setConfig(let config): _ = try await runtime.setConfig(config)
    case .setOdometer(let value): _ = try await runtime.setOdometer(value)
    case .resetOdometer: _ = try await runtime.resetOdometer()
    case .destroyLocations: try destroyLocations()
    // A `GeofenceError` propagates; `RpcService` logs `RPC failed: <name>`.
    case .addGeofence(let input): try await geofences.add(input)
    case .addGeofences(let inputs): try await geofences.addAll(inputs)
    case .removeGeofence(let identifier): try await geofences.remove(identifier)
    case .removeGeofences(let identifiers): try await geofences.removeMany(identifiers)
    // Built by later milestones (M11 schedules, M12 logger).
    case .startSchedule, .stopSchedule, .destroyLog, .uploadLog:
      return .unsupported
    }
    return .done
  }
}
