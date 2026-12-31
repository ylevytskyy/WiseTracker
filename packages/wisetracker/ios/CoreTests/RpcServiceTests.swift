import XCTest

@testable import WiseTrackerCore

/// Records every command; `behavior` decides each outcome (default done) and may suspend or throw.
private final class FakeRpcDispatcher: RpcDispatcher, @unchecked Sendable {
  private let lock = NSLock()
  private var _executed: [RpcCommand] = []
  private var running = 0
  private var _maxRunning = 0
  private var _behavior: @Sendable (RpcCommand) async throws -> RpcOutcome = { _ in .done }

  var executed: [RpcCommand] { lock.withLock { _executed } }
  var maxRunning: Int { lock.withLock { _maxRunning } }
  var behavior: @Sendable (RpcCommand) async throws -> RpcOutcome {
    get { lock.withLock { _behavior } }
    set { lock.withLock { _behavior = newValue } }
  }

  func execute(_ command: RpcCommand) async throws -> RpcOutcome {
    lock.withLock {
      running += 1
      _maxRunning = max(_maxRunning, running)
      _executed.append(command)
    }
    defer { lock.withLock { running -= 1 } }
    return try await behavior(command)
  }
}

private final class LockedDiag: DiagSink, @unchecked Sendable {
  private let lock = NSLock()
  private var _lines: [String] = []
  var lines: [String] { lock.withLock { _lines } }
  func log(_ line: String) { lock.withLock { _lines.append(line) } }
}

private struct Boom: Error {}

private final class QueueExecutor: SyncExecutor, @unchecked Sendable {
  private let queue: DispatchQueue
  init(_ label: String) { queue = DispatchQueue(label: label) }
  func execute(_ task: @escaping () -> Void) { queue.async(execute: task) }
}

final class RpcServiceTests: XCTestCase {
  private let dispatcher = FakeRpcDispatcher()
  private let diag = LockedDiag()
  private lazy var service = RpcService(dispatcher: dispatcher, diag: diag)

  private func body(_ commands: String) -> String { #"{"background_geolocation":\#(commands)}"# }
  private var names: [String] { dispatcher.executed.map { $0.name } }

  func testCommandsRunInOrderWithTheirTypedArguments() async {
    service.responseBody(
      status: 200,
      body: body(#"[["start"],["changePace",true],["setConfig",{"a":1}],["setOdometer",5],["stop"]]"#))
    await service.drain()
    XCTAssertEqual(
      dispatcher.executed,
      [.start, .changePace(isMoving: true), .setConfig(["a": .int(1)]), .setOdometer(5), .stop])
  }

  func testTheSingleCommandFormRunsOneCommand() async {
    service.responseBody(status: 200, body: body(#"["changePace",true]"#))
    await service.drain()
    XCTAssertEqual(dispatcher.executed, [.changePace(isMoving: true)])
  }

  func testAnInvalidEntryBeforeStopIsSkippedLoggedWithIndexAndStopStillRuns() async {
    service.responseBody(status: 200, body: body(#"[["bogus"],["stop"]]"#))
    await service.drain()
    XCTAssertEqual(names, ["stop"])
    XCTAssertEqual(diag.lines, ["RPC invalid: #0"])
  }

  func testAnInvalidEntryOfAKnownCommandIsLoggedWithItsName() async {
    service.responseBody(status: 200, body: body(#"[["start"],["setOdometer",-1]]"#))
    await service.drain()
    XCTAssertEqual(names, ["start"])
    XCTAssertEqual(diag.lines, ["RPC invalid: #1 setOdometer"])
  }

  func testInvalidEntriesAreLoggedBeforeResponseBodyReturns() async {
    let gate = AsyncGate()
    dispatcher.behavior = { _ in
      await gate.wait()
      return .done
    }
    service.responseBody(status: 200, body: body(#"[["start"]]"#))  // worker now busy
    service.responseBody(status: 200, body: body(#"[["nope"]]"#))
    XCTAssertEqual(diag.lines, ["RPC invalid: #0"])
    await gate.open()
    await service.drain()
  }

  func testAnUnsupportedCommandIsLoggedAndSkippedTheNextOneRuns() async {
    dispatcher.behavior = { $0 == .startSchedule ? .unsupported : .done }
    service.responseBody(status: 200, body: body(#"[["startSchedule"],["stop"]]"#))
    await service.drain()
    XCTAssertEqual(names, ["startSchedule", "stop"])
    XCTAssertEqual(diag.lines, ["RPC unsupported: startSchedule"])
  }

  func testEveryRunCommandIsLoggedByNameWithItsOutcomeAndNeverItsArguments() async {
    let store = MemoryLogStore()
    let logger = EngineLogger(queue: BoundedLogQueue(store: store, capacity: 100, clock: { 1 }))
    logger.level = .info
    EngineLog.install(logger)
    defer { EngineLog.install(.disabled) }
    dispatcher.behavior = { c in
      if c == .startSchedule { return .unsupported }
      if case .setConfig = c { throw Boom() }
      return .done
    }
    service.responseBody(
      status: 200, body: body(#"[["start"],["setConfig",{"accessToken":"abc123SECRETvalue"}],["startSchedule"],["stop"]]"#))
    await service.drain()
    logger.flush()
    XCTAssertEqual(
      store.lines,
      ["rpc run start", "rpc run setConfig failed", "rpc run startSchedule unsupported", "rpc run stop"])
  }

  func testAFailingCommandIsLoggedAndTheNextOneStillRuns() async {
    dispatcher.behavior = { c in
      if case .setConfig = c { throw Boom() }
      return .done
    }
    service.responseBody(status: 200, body: body(#"[["setConfig",{"a":1}],["stop"]]"#))
    await service.drain()
    XCTAssertEqual(names, ["setConfig", "stop"])
    XCTAssertEqual(diag.lines, ["RPC failed: setConfig"])
  }

  func testCommandsOfTwoBatchesRunInArrivalOrder() async {
    service.responseBody(status: 200, body: body(#"[["start"],["changePace",true]]"#))
    service.responseBody(status: 401, body: body(#"[["stop"],["resetOdometer"]]"#))
    await service.drain()
    XCTAssertEqual(names, ["start", "changePace", "stop", "resetOdometer"])
  }

  func testACommandStartsOnlyAfterThePreviousOneCompleted() async {
    dispatcher.behavior = { _ in
      try await Task.sleep(nanoseconds: 20_000_000)
      return .done
    }
    service.responseBody(status: 200, body: body(#"[["start"],["stop"],["resetOdometer"]]"#))
    service.responseBody(status: 200, body: body(#"[["destroyLocations"]]"#))
    await service.drain()
    XCTAssertEqual(dispatcher.executed.count, 4)
    XCTAssertEqual(dispatcher.maxRunning, 1)
  }

  func testResponseBodyReturnsWhileACommandIsStillRunning() async {
    let gate = AsyncGate()
    dispatcher.behavior = { _ in
      await gate.wait()
      return .done
    }
    service.responseBody(status: 200, body: body(#"[["start"]]"#))
    service.responseBody(status: 200, body: body(#"[["stop"]]"#))  // returns although "start" has not finished
    await gate.open()
    await service.drain()
    XCTAssertEqual(names, ["start", "stop"])
  }

  func testEveryStatusCarriesCommands() async {
    for status in [200, 201, 401, 404, 500] { service.responseBody(status: status, body: body(#"[["start"]]"#)) }
    await service.drain()
    XCTAssertEqual(dispatcher.executed.count, 5)
  }

  func testABodyThatCarriesNoCommandsLogsNothingAndRunsNothing() async {
    for text in ["", "not json", #"{"x":1}"#, body("[]"), body(#"{"stop":true}"#)] {
      service.responseBody(status: 200, body: text)
    }
    await service.drain()
    XCTAssertTrue(dispatcher.executed.isEmpty)
    XCTAssertTrue(diag.lines.isEmpty)
  }

  func testLogLinesNeverCarryAnArgumentOrTheBody() async {
    let secret = "rpc-leak-probe-value"
    dispatcher.behavior = { c in
      switch c {
      case .setConfig: throw Boom()
      case .uploadLog: return .unsupported
      default: return .done
      }
    }
    service.responseBody(
      status: 200,
      body: body(
        #"[["setConfig",{"http":{"headers":{"Authorization":"\#(secret)"}}}],["uploadLog","https://x.example.com/\#(secret)"],["changePace","\#(secret)"],["\#(secret)"]]"#
      ))
    await service.drain()
    XCTAssertEqual(
      diag.lines,
      ["RPC invalid: #2 changePace", "RPC invalid: #3", "RPC failed: setConfig", "RPC unsupported: uploadLog"])
    XCTAssertFalse(diag.lines.contains { $0.contains(secret) })
  }

  func testACommandThatStartsASyncAndWaitsDoesNotDeadlockWhenResponseBodyRunsOnTheSyncExecutor() async {
    let sync = QueueExecutor("sync-worker")
    dispatcher.behavior = { _ in
      await withCheckedContinuation { (k: CheckedContinuation<Void, Never>) in
        sync.execute { k.resume() }  // like sync(): queue a drain on the sync executor and wait for it
      }
      return .done
    }
    let finished = expectation(description: "responseBody returned")
    sync.execute {
      self.service.responseBody(status: 200, body: self.body(#"[["changePace",true]]"#))
      finished.fulfill()
    }
    await fulfillment(of: [finished], timeout: 5)
    await service.drain()
    XCTAssertEqual(names, ["changePace"])
    XCTAssertTrue(diag.lines.isEmpty, "command failed: \(diag.lines)")
  }

  func testACancelledCommandIsLoggedAsFailedAndTheNextOneRuns() async {
    dispatcher.behavior = { c in
      if c == .start { throw CancellationError() }
      return .done
    }
    service.responseBody(status: 200, body: body(#"[["start"],["stop"]]"#))
    await service.drain()
    XCTAssertEqual(names, ["start", "stop"])
    XCTAssertEqual(diag.lines, ["RPC failed: start"])
  }

  func testAServiceWithoutALoggerStillRunsCommands() async {
    let quiet = RpcService(dispatcher: dispatcher, diag: nil)
    quiet.responseBody(status: 200, body: body(#"[["bogus"],["stop"]]"#))
    await quiet.drain()
    XCTAssertEqual(names, ["stop"])
  }
}

private actor AsyncGate {
  private var isOpen = false
  private var waiters: [CheckedContinuation<Void, Never>] = []
  func wait() async {
    if isOpen { return }
    await withCheckedContinuation { waiters.append($0) }
  }
  func open() {
    isOpen = true
    waiters.forEach { $0.resume() }
    waiters = []
  }
}
