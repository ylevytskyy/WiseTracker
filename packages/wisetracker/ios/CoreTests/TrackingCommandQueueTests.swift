import XCTest

@testable import WiseTrackerCore

private struct TestFailure: Error, Equatable {
  let code: String
}

@MainActor
final class TrackingCommandQueueTests: XCTestCase {
  func testRunsCommandsSeriallyInFifoOrderEvenAcrossSuspension() async throws {
    let queue = TrackingCommandQueue()
    var log: [String] = []

    let firstTask = Task { @MainActor in
      try await queue.enqueue {
        XCTAssertTrue(Thread.isMainThread)
        log.append("first:start")
        try await Task.sleep(nanoseconds: 30_000_000)
        log.append("first:end")
        return 1
      }
    }

    // Yield once so firstTask enters enqueue before secondTask does.
    await Task.yield()

    let secondTask = Task { @MainActor in
      try await queue.enqueue {
        XCTAssertTrue(Thread.isMainThread)
        log.append("second:start")
        log.append("second:end")
        return 2
      }
    }

    let first = try await firstTask.value
    let second = try await secondTask.value
    XCTAssertEqual([first, second], [1, 2])
    XCTAssertEqual(log, ["first:start", "first:end", "second:start", "second:end"])
  }

  func testFailedCommandPropagatesErrorWithoutStallingSubsequentCommands() async throws {
    let queue = TrackingCommandQueue()

    let failing = Task { @MainActor in
      try await queue.enqueue { () -> Int in
        throw TestFailure(code: "BOOM")
      }
    }
    await Task.yield()
    let following = Task { @MainActor in
      try await queue.enqueue { () -> Int in
        42
      }
    }

    do {
      _ = try await failing.value
      XCTFail("Expected failure")
    } catch let error as TestFailure {
      XCTAssertEqual(error, TestFailure(code: "BOOM"))
    }

    let value = try await following.value
    XCTAssertEqual(value, 42)
  }

  func testRuntimeShellSerializesRepeatedAndConcurrentRestoreCalls() async throws {
    var activeRestores = 0
    var maxConcurrentRestores = 0
    var seenReasons: [EntryReason] = []

    let shell = TrackingRuntimeShell<String>(queue: TrackingCommandQueue()) { reason in
      activeRestores += 1
      maxConcurrentRestores = max(maxConcurrentRestores, activeRestores)
      seenReasons.append(reason)
      try await Task.sleep(nanoseconds: 20_000_000)
      activeRestores -= 1
      return "restored:\(reason.rawValue)"
    }

    XCTAssertFalse(shell.isRestored)
    XCTAssertNil(shell.lastEntryReason)

    let r1 = Task { @MainActor in try await shell.restore(.appLaunch) }
    await Task.yield()
    let r2 = Task { @MainActor in try await shell.restore(.jsReady) }

    let v1 = try await r1.value
    let v2 = try await r2.value

    XCTAssertEqual(v1, "restored:appLaunch")
    XCTAssertEqual(v2, "restored:jsReady")
    XCTAssertEqual(maxConcurrentRestores, 1)
    XCTAssertEqual(seenReasons, [.appLaunch, .jsReady])
    XCTAssertTrue(shell.isRestored)
    XCTAssertEqual(shell.lastEntryReason, .jsReady)
  }
}
