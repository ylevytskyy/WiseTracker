import XCTest

@testable import WiseTrackerCore

@MainActor
final class EngineLoggerTests: XCTestCase {
  private var store: MemoryLogStore!
  private var logger: EngineLogger!

  override func setUp() {
    super.setUp()
    store = MemoryLogStore()
    logger = EngineLogger(queue: BoundedLogQueue(store: store, capacity: 100, clock: { 5_000 }))
    EngineLog.install(logger)
  }

  override func tearDown() {
    EngineLog.install(.disabled)
    super.tearDown()
  }

  func testLevelNamesParseCaseInsensitivelyAndAnythingElseIsOff() {
    XCTAssertEqual(LogLevel.parse("Off"), .off)
    XCTAssertEqual(LogLevel.parse("Error"), .error)
    XCTAssertEqual(LogLevel.parse("warning"), .warning)
    XCTAssertEqual(LogLevel.parse("INFO"), .info)
    XCTAssertEqual(LogLevel.parse(" Debug "), .debug)
    XCTAssertEqual(LogLevel.parse("Verbose"), .verbose)
    XCTAssertEqual(LogLevel.parse("loud"), .off)
    XCTAssertEqual(LogLevel.parse(nil), .off)
  }

  func testTheDefaultLevelIsOffAndOffWritesNothingAndNeverBuildsTheMessage() {
    XCTAssertEqual(logger.level, .off)
    var built = 0
    func build() -> String {
      built += 1
      return "never"
    }
    EngineLog.error("t", build())
    EngineLog.verbose("t", build())
    logger.flush()
    XCTAssertEqual(built, 0, "with the level Off the message must not even be formatted")
    XCTAssertTrue(store.rows.isEmpty)
  }

  func testALineIsWrittenOnlyWhenItsLevelIsAtOrBelowTheConfiguredLevel() {
    logger.level = .info
    EngineLog.error("t", "e")
    EngineLog.warning("t", "w")
    EngineLog.info("t", "i")
    EngineLog.debug("t", "d")
    EngineLog.verbose("t", "v")
    logger.flush()
    XCTAssertEqual(store.rows.map(\.message), ["e", "w", "i"])

    logger.level = .verbose
    EngineLog.debug("t", "d2")
    EngineLog.verbose("t", "v2")
    logger.flush()
    XCTAssertEqual(store.rows.map(\.message).suffix(2), ["d2", "v2"])
  }

  func testSetConfigChangesTheLevelLiveAndOffStopsWriting() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    _ = try await runtime.setConfig(["logLevel": .string("Debug")])
    XCTAssertEqual(logger.level, .debug)
    EngineLog.debug("t", "visible at debug")
    EngineLog.verbose("t", "hidden at debug")

    _ = try await runtime.setConfig(["logLevel": .string("Off")])
    XCTAssertEqual(logger.level, .off)
    EngineLog.error("t", "hidden when off")
    logger.flush()
    let messages = store.rows.map(\.message)
    XCTAssertTrue(messages.contains("visible at debug"))
    XCTAssertFalse(messages.contains("hidden at debug"))
    XCTAssertFalse(messages.contains("hidden when off"))
  }

  func testReadyWithALoggerConfigAppliesTheLevel() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    runtime.attachBridge(bridgeId: "bridge") { _ in }
    _ = try await runtime.ready(bridgeId: "bridge", config: ["logLevel": .string("Verbose")])
    XCTAssertEqual(logger.level, .verbose)
  }

  func testLogMaxDaysFromConfigPrunesTheStore() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    _ = try await runtime.setConfig(["logMaxDays": .int(2)])
    logger.flush()
    XCTAssertEqual(store.prunes.last?.maxDays, 2)
  }

  /// A bad `logMaxDays` (from JS or a server RPC) used to trap in `Int(days)`; it is committed before it is applied and
  /// restore applies it on every launch, so that was a crash loop.
  private func logMaxDaysAfterSetConfig(_ value: RuntimePayload) async throws -> (stored: RuntimePayload?, pruned: Int?) {
    let runtime = TrackingRuntimeCore(platform: .ios)
    _ = try await runtime.setConfig(["logMaxDays": value])
    logger.flush()
    let committed = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios), incoming: ["logMaxDays": value], reset: false, platform: .ios)
    return (committed.current.value(at: "logger.logMaxDays"), store.prunes.last?.maxDays)
  }

  func testAHugePositiveLogMaxDaysIsClampedToAYear() async throws {
    let result = try await logMaxDaysAfterSetConfig(.double(1e20))
    XCTAssertEqual(result.stored, .int(365))
    XCTAssertEqual(result.pruned, 365)
    let extreme = try await logMaxDaysAfterSetConfig(.int(Int.max))
    XCTAssertEqual(extreme.stored, .int(365))
  }

  func testAHugeNegativeLogMaxDaysIsClampedToOneDay() async throws {
    let result = try await logMaxDaysAfterSetConfig(.double(-1e20))
    XCTAssertEqual(result.stored, .int(1))
    XCTAssertEqual(result.pruned, 1)
    let extreme = try await logMaxDaysAfterSetConfig(.int(Int.min))
    XCTAssertEqual(extreme.stored, .int(1))
  }

  func testANonNumericOrNonFiniteLogMaxDaysFallsBackToTheDefaultThreeDays() async throws {
    for bad in [RuntimePayload.double(.nan), .double(.infinity), .double(-.infinity), .string("many"), .bool(true)] {
      let result = try await logMaxDaysAfterSetConfig(bad)
      XCTAssertEqual(result.stored, .int(3), "\(bad)")
    }
  }

  func testAFractionalLogMaxDaysIsCutToWholeDays() async throws {
    let result = try await logMaxDaysAfterSetConfig(.double(7.9))
    XCTAssertEqual(result.stored, .int(7))
    XCTAssertEqual(result.pruned, 7)
  }

  func testAStoredConfigWithAnOutOfRangeLogMaxDaysCannotCrashTheApply() {
    // A config saved before the sanitizer existed is applied as read from disk.
    var values = ConfigNormalizer.defaults(platform: .ios).values
    values["logger.logLevel"] = .string("Info")
    values["logger.logMaxDays"] = .double(1e20)
    logger.apply(config: NormalizedConfig(platform: .ios, values: values))
    logger.flush()
    XCTAssertEqual(store.prunes.last?.maxDays, 365)
    values["logger.logMaxDays"] = .double(.nan)
    logger.apply(config: NormalizedConfig(platform: .ios, values: values))
    values["logger.logMaxDays"] = .double(-1e20)
    logger.apply(config: NormalizedConfig(platform: .ios, values: values))
    logger.flush()
    XCTAssertEqual(store.prunes.last?.maxDays, 1)
  }

  func testALogLevelThatIsNotOneOfTheLevelNamesIsStoredAsOff() {
    for bad in [RuntimePayload.int(5), .bool(true), .string("loud"), .double(1e20)] {
      let committed = ConfigNormalizer.commit(
        current: ConfigNormalizer.defaults(platform: .ios), incoming: ["logLevel": bad], reset: false, platform: .ios)
      XCTAssertEqual(committed.current.value(at: "logger.logLevel"), .string("Off"), "\(bad)")
    }
    let ok = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios), incoming: ["logLevel": .string("verbose")], reset: false,
      platform: .ios)
    XCTAssertEqual(ok.current.value(at: "logger.logLevel"), .string("verbose"))
  }

  // MARK: the level survives the process, so the first lines of a launch are not lost

  private func levelFileURL() -> URL {
    FileManager.default.temporaryDirectory.appendingPathComponent("wt-level-\(UUID().uuidString)", isDirectory: true)
      .appendingPathComponent("logger-level.json")
  }

  private func loggerConfig(_ level: String, days: Int = 3) -> NormalizedConfig {
    ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["logLevel": .string(level), "logMaxDays": .int(days)], reset: false, platform: .ios
    ).current
  }

  func testAFreshLoggerStartsAtTheLevelAndRetentionTheLastApplyPersisted() {
    let file = levelFileURL()
    defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
    let first = EngineLogger(queue: BoundedLogQueue(store: MemoryLogStore()), levelStore: LogLevelStore(fileURL: file))
    first.apply(config: loggerConfig("Debug", days: 5))

    let freshStore = MemoryLogStore()
    let fresh = EngineLogger(
      queue: BoundedLogQueue(store: freshStore, capacity: 100, clock: { 1 }), levelStore: LogLevelStore(fileURL: file))
    XCTAssertEqual(fresh.level, .debug)
    fresh.log(.debug, "region", "exit event before any restore")
    fresh.log(.verbose, "region", "too detailed")
    fresh.flush()
    XCTAssertEqual(freshStore.lines, ["region exit event before any restore"])
    XCTAssertEqual(freshStore.prunes.last?.maxDays, 5)
  }

  func testApplyingOffForgetsThePersistedLevel() {
    let file = levelFileURL()
    defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
    let first = EngineLogger(queue: BoundedLogQueue(store: MemoryLogStore()), levelStore: LogLevelStore(fileURL: file))
    first.apply(config: loggerConfig("Info"))
    XCTAssertTrue(FileManager.default.fileExists(atPath: file.path))
    first.apply(config: loggerConfig("Off"))
    let fresh = EngineLogger(queue: BoundedLogQueue(store: MemoryLogStore()), levelStore: LogLevelStore(fileURL: file))
    XCTAssertEqual(fresh.level, .off)
    XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
  }

  func testAnUnreadablePersistedLevelMeansOff() throws {
    let file = levelFileURL()
    defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
    try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
    try Data("not json".utf8).write(to: file)
    let fresh = EngineLogger(queue: BoundedLogQueue(store: MemoryLogStore()), levelStore: LogLevelStore(fileURL: file))
    XCTAssertEqual(fresh.level, .off)
    try Data(#"{"level":"loud","maxDays":1e20}"#.utf8).write(to: file)
    XCTAssertEqual(
      EngineLogger(queue: BoundedLogQueue(store: MemoryLogStore()), levelStore: LogLevelStore(fileURL: file)).level, .off)
    try Data(#"{"level":"info","maxDays":1e20}"#.utf8).write(to: file)
    let huge = MemoryLogStore()
    let clamped = EngineLogger(queue: BoundedLogQueue(store: huge), levelStore: LogLevelStore(fileURL: file))
    clamped.flush()
    XCTAssertEqual(clamped.level, .info)
    XCTAssertEqual(huge.prunes.last?.maxDays, 365)
  }

  func testAPersistedLevelOnADisabledLoggerChangesNothing() {
    let file = levelFileURL()
    defer { try? FileManager.default.removeItem(at: file.deletingLastPathComponent()) }
    LogLevelStore(fileURL: file).save(LogLevelStore.Saved(level: .debug, maxDays: 3))
    XCTAssertEqual(EngineLogger(queue: nil, levelStore: LogLevelStore(fileURL: file)).level, .off)
  }

  // MARK: a logs.db that could not be opened is retried later

  func testALogStoreThatCouldNotBeOpenedIsRetriedOnALaterWriteButNotOnEveryLine() {
    let memory = MemoryLogStore()
    let clock = TestWallClock(1_000)
    var opens = 0
    let lazy = LazyLogStore(retryIntervalMs: 5_000, clock: { clock.now }) { () -> LogStore? in
      opens += 1
      return opens >= 2 ? memory : nil
    }
    let queue = BoundedLogQueue(store: lazy, capacity: 100, clock: { clock.now })
    queue.enqueue(.info, tag: "t", message: "lost: nothing to write to yet")
    queue.flush()
    XCTAssertEqual(opens, 1)
    queue.enqueue(.info, tag: "t", message: "lost: too soon to retry")
    queue.flush()
    XCTAssertEqual(opens, 1, "a failing open must not be retried for every line")
    XCTAssertTrue(memory.rows.isEmpty)

    clock.now = 7_000
    queue.enqueue(.info, tag: "t", message: "kept")
    queue.flush()
    XCTAssertEqual(opens, 2)
    XCTAssertEqual(memory.rows.map(\.message), ["kept"])
    queue.enqueue(.info, tag: "t", message: "and again")
    queue.flush()
    XCTAssertEqual(opens, 2, "an open store is kept")
    XCTAssertEqual(memory.rows.map(\.message), ["kept", "and again"])
  }

  func testFlushWithABoundReturnsFalseWhileTheWriterIsStuckAndTrueOnceItIsFree() {
    let store = GateLogStore()
    let queue = BoundedLogQueue(store: store, capacity: 10, clock: { 1 })
    queue.enqueue(.info, tag: "t", message: "stuck")
    XCTAssertEqual(store.entered.wait(timeout: .now() + 2), .success)
    let started = Date()
    XCTAssertFalse(queue.flush(timeoutMs: 100))
    XCTAssertLessThan(Date().timeIntervalSince(started), 1.5)
    store.release()
    XCTAssertTrue(queue.flush(timeoutMs: 2_000))
    XCTAssertEqual(store.inner.rows.map(\.message), ["stuck"])
  }

  func testTheDisabledLoggerIgnoresConfigSoItCanNeverStartWriting() async throws {
    EngineLog.install(.disabled)
    let runtime = TrackingRuntimeCore(platform: .ios)
    _ = try await runtime.setConfig(["logLevel": .string("Verbose")])
    XCTAssertEqual(EngineLog.current.level, .off)
  }
}
