import Foundation

/// Severity of an engine log line. `off` is only a configured level: no line is ever written at it.
/// The stored number (1 error ... 5 verbose) is the `level` column of logs.db.
public enum LogLevel: Int, Sendable, Comparable, CaseIterable {
  case off = 0
  case error = 1
  case warning = 2
  case info = 3
  case debug = 4
  case verbose = 5

  public static func < (a: LogLevel, b: LogLevel) -> Bool { a.rawValue < b.rawValue }

  /// `logger.logLevel` text: Off, Error, Warning, Info, Debug or Verbose, in any letter case. Anything else is Off.
  public static func parse(_ text: String?) -> LogLevel {
    switch text?.trimmingCharacters(in: .whitespaces).lowercased() {
    case "error": return .error
    case "warning": return .warning
    case "info": return .info
    case "debug": return .debug
    case "verbose": return .verbose
    default: return .off
    }
  }

  public var label: String {
    switch self {
    case .off: return "off"
    case .error: return "error"
    case .warning: return "warning"
    case .info: return "info"
    case .debug: return "debug"
    case .verbose: return "verbose"
    }
  }
}

/// What `logger.logLevel` and `logger.logMaxDays` may hold. The config is committed before it is applied and applied on
/// every launch, so a value that cannot be used must never reach `Int(_:)` (which traps) or the store.
public enum LoggerSettings {
  public static let defaultMaxDays = 3
  public static let maxDaysRange = 1...365

  /// Whole days within `maxDaysRange` from a number (a fraction is cut off, out of range values are clamped);
  /// nil for NaN, infinity and anything that is not a number.
  public static func maxDays(from payload: RuntimePayload?) -> Int? {
    switch payload {
    case .int(let days): return clamp(days)
    case .double(let days):
      guard days.isFinite else { return nil }
      let low = Double(maxDaysRange.lowerBound), high = Double(maxDaysRange.upperBound)
      return clamp(Int(exactly: min(max(days.rounded(.towardZero), low), high)) ?? defaultMaxDays)
    default: return nil
    }
  }

  /// The level name as the config keeps it, or nil when it is not one of the level names.
  public static func levelName(from payload: RuntimePayload?) -> String? {
    guard case .string(let text) = payload else { return nil }
    let trimmed = text.trimmingCharacters(in: .whitespaces)
    return LogLevel.allCases.contains { $0.label == trimmed.lowercased() } ? text : nil
  }

  private static func clamp(_ days: Int) -> Int { min(max(days, maxDaysRange.lowerBound), maxDaysRange.upperBound) }
}

/// The last level and retention the engine applied, kept in a small file next to logs.db so a fresh process can log
/// from its first line, before the encrypted config has been restored (a region exit or an authorization callback can
/// arrive earlier). The config stays the source of truth: every apply rewrites this copy and Off removes it. The file
/// holds no secret, but it gets the same file protection and backup exclusion as logs.db. Anything unreadable means Off.
public final class LogLevelStore: @unchecked Sendable {
  public struct Saved: Equatable, Sendable {
    public let level: LogLevel
    public let maxDays: Int
    public init(level: LogLevel, maxDays: Int) {
      self.level = level
      self.maxDays = maxDays
    }
  }

  public static let fileName = "logger-level.json"

  private let locate: () -> URL?
  private let lock = NSLock()
  /// Whether the last save marked the file excluded from backup and protected.
  public private(set) var protectionApplied = false

  /// `locate` is asked on every use, so a directory that is not available yet (before the first unlock) is found later.
  public init(locate: @escaping () -> URL?) { self.locate = locate }
  public convenience init(fileURL: URL) { self.init(locate: { fileURL }) }
  public convenience init(directory: @escaping () -> URL?, fileName: String = LogLevelStore.fileName) {
    self.init(locate: { directory()?.appendingPathComponent(fileName) })
  }

  public func load() -> Saved? {
    lock.withLock {
      guard let url = locate(), let data = try? Data(contentsOf: url),
        let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
        let name = object["level"] as? String
      else { return nil }
      let level = LogLevel.parse(name)
      guard level != .off else { return nil }
      let days = (object["maxDays"] as? NSNumber).flatMap { LoggerSettings.maxDays(from: .double($0.doubleValue)) }
      return Saved(level: level, maxDays: days ?? LoggerSettings.defaultMaxDays)
    }
  }

  /// nil (or Off) removes the file. A failed write only means the next launch starts at Off.
  public func save(_ saved: Saved?) {
    lock.withLock {
      guard let url = locate() else { return }
      guard let saved, saved.level != .off else {
        try? FileManager.default.removeItem(at: url)
        return
      }
      let dir = url.deletingLastPathComponent()
      try? FileManager.default.createDirectory(
        at: dir, withIntermediateDirectories: true, attributes: Self.protection)
      let body = "{\"level\":\"\(saved.level.label)\",\"maxDays\":\(saved.maxDays)}"
      guard (try? Data(body.utf8).write(to: url, options: .atomic)) != nil else { return }
      var target = url
      var values = URLResourceValues()
      values.isExcludedFromBackup = true
      let excluded = (try? target.setResourceValues(values)) != nil
      let protected = (try? FileManager.default.setAttributes(Self.protection, ofItemAtPath: url.path)) != nil
      protectionApplied = excluded && protected
    }
  }

  private static let protection: [FileAttributeKey: Any] = [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
}

/// A `LogStore` whose backing store is opened on first use and, when that fails (logs.db cannot be opened before the
/// first unlock), tried again on a later write, at most once per `retryIntervalMs`. Lines meanwhile are lost.
public final class LazyLogStore: LogStore, @unchecked Sendable {
  private let open: () -> LogStore?
  private let retryIntervalMs: Int64
  private let clock: @Sendable () -> Int64
  private let lock = NSLock()
  private var store: LogStore?
  private var lastAttemptMs: Int64?

  public init(
    retryIntervalMs: Int64 = 5_000,
    clock: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000.0) },
    open: @escaping () -> LogStore?
  ) {
    self.open = open
    self.retryIntervalMs = retryIntervalMs
    self.clock = clock
  }

  public func append(createdAtMs: Int64, level: Int, tag: String?, message: String) throws -> Int64 {
    guard let store = resolve() else { throw LazyLogStoreError.unavailable }
    return try store.append(createdAtMs: createdAtMs, level: level, tag: tag, message: message)
  }

  public func prune(nowMs: Int64, maxDays: Int) throws {
    guard let store = resolve() else { throw LazyLogStoreError.unavailable }
    try store.prune(nowMs: nowMs, maxDays: maxDays)
  }

  private func resolve() -> LogStore? {
    lock.withLock {
      if let store { return store }
      let now = clock()
      if let last = lastAttemptMs, now - last < retryIntervalMs { return nil }
      lastAttemptMs = now
      store = open()
      return store
    }
  }
}

enum LazyLogStoreError: Error { case unavailable }

/// Where the writer puts lines (`LogsDatabase` on a device). Called only from the queue's writer.
public protocol LogStore: AnyObject {
  func append(createdAtMs: Int64, level: Int, tag: String?, message: String) throws -> Int64
  func prune(nowMs: Int64, maxDays: Int) throws
}

/// Non-blocking, bounded hand-off from any thread to a background writer.
///
/// `enqueue` only takes a lock for a few instructions and never touches the store. When more than `capacity` lines wait
/// for the writer, Verbose then Debug lines go first (the lowest priority among the waiting lines and the new one, the
/// oldest on a tie); when only Info and above are left, the oldest line goes. The drops are counted and written as one
/// `log dropped=N` warning line. Every line is redacted by the writer right before it is stored. A failing store only
/// loses that line; nothing is thrown to the caller.
public final class BoundedLogQueue: @unchecked Sendable {
  public static let defaultCapacity = 1_000
  public static let defaultPruneIntervalMs: Int64 = 3_600_000

  private struct Entry {
    let createdAtMs: Int64
    let level: LogLevel
    let tag: String
    let message: String
  }

  private let store: LogStore
  private let capacity: Int
  private let pruneIntervalMs: Int64
  private let clock: @Sendable () -> Int64
  private let writer = DispatchQueue(label: "wisetracker.log.writer", qos: .utility)
  private let lock = NSLock()
  private var pending: [Entry] = []
  private var drainScheduled = false
  private var dropsToReport = 0
  private var dropped = 0
  private var retentionDays: Int?
  private var lastPruneMs: Int64?

  public init(
    store: LogStore, capacity: Int = BoundedLogQueue.defaultCapacity,
    pruneIntervalMs: Int64 = BoundedLogQueue.defaultPruneIntervalMs,
    clock: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000.0) }
  ) {
    self.store = store
    self.capacity = max(1, capacity)
    self.pruneIntervalMs = pruneIntervalMs
    self.clock = clock
  }

  /// Lines dropped because the queue was full, since creation.
  public var droppedTotal: Int { lock.withLock { dropped } }

  public func enqueue(_ level: LogLevel, tag: String, message: String) {
    guard level != .off else { return }
    let entry = Entry(createdAtMs: clock(), level: level, tag: tag, message: message)
    let schedule: Bool = lock.withLock {
      if pending.count >= capacity, !makeRoom(for: entry) { return false }
      pending.append(entry)
      if drainScheduled { return false }
      drainScheduled = true
      return true
    }
    if schedule { writer.async { [self] in drain() } }
  }

  /// Prunes lines older than `maxDays` now and then again after every interval of writing. A new value prunes at once.
  public func setRetention(maxDays: Int) {
    let changed: Bool = lock.withLock {
      defer { retentionDays = maxDays }
      return retentionDays != maxDays
    }
    guard changed else { return }
    let now = clock()
    writer.async { [self] in prune(nowMs: now, maxDays: maxDays) }
  }

  /// Waits until everything enqueued before this call has been written. For tests and orderly shutdown.
  public func flush() { writer.sync {} }

  /// Like `flush()` but gives up after `timeoutMs` when the writer is stuck. False means it gave up.
  @discardableResult public func flush(timeoutMs: Int) -> Bool {
    let done = DispatchSemaphore(value: 0)
    writer.async { done.signal() }
    return done.wait(timeout: .now() + .milliseconds(timeoutMs)) == .success
  }

  /// Called under the lock when full. False means the new line itself is the one dropped.
  private func makeRoom(for entry: Entry) -> Bool {
    dropped += 1
    dropsToReport += 1
    var worst: Int?
    for (index, queued) in pending.enumerated() where queued.level >= .debug {
      if worst == nil || queued.level > pending[worst!].level { worst = index }
    }
    let incomingIsLow = entry.level >= .debug
    if let worst, !incomingIsLow || pending[worst].level >= entry.level {
      pending.remove(at: worst)
      return true
    }
    if incomingIsLow { return false }
    pending.removeFirst()
    return true
  }

  private func drain() {
    while true {
      let batch: [Entry]
      let dropReport: Int
      lock.lock()
      if pending.isEmpty {
        drainScheduled = false
        lock.unlock()
        return
      }
      batch = pending
      pending.removeAll(keepingCapacity: true)
      dropReport = dropsToReport
      dropsToReport = 0
      lock.unlock()

      if dropReport > 0 {
        write(Entry(createdAtMs: clock(), level: .warning, tag: "log", message: "dropped=\(dropReport)"))
      }
      for entry in batch { write(entry) }
      let now = clock()
      if let days = lock.withLock({ retentionDays }), lock.withLock({ lastPruneMs }).map({ now - $0 >= pruneIntervalMs }) ?? true {
        prune(nowMs: now, maxDays: days)
      }
    }
  }

  private func write(_ entry: Entry) {
    _ = try? store.append(
      createdAtMs: entry.createdAtMs, level: entry.level.rawValue, tag: entry.tag,
      message: LogRedactor.redact(entry.message))
  }

  private func prune(nowMs: Int64, maxDays: Int) {
    lock.withLock { lastPruneMs = nowMs }
    try? store.prune(nowMs: nowMs, maxDays: maxDays)
  }
}

/// Level gate and config hook in front of a `BoundedLogQueue`. The level is read on every call, so a config change
/// takes effect at once. At Off a call costs one lock and a comparison; the message is never built.
public final class EngineLogger: @unchecked Sendable {
  /// Never writes and ignores config. The default of `EngineLog`.
  public static let disabled = EngineLogger(queue: nil)

  private let queue: BoundedLogQueue?
  private let levelStore: LogLevelStore?
  private let lock = NSLock()
  private var current: LogLevel = .off
  private var persisted: LogLevelStore.Saved?

  /// With a `levelStore` the logger starts at the level the last apply persisted, so lines that arrive before the config
  /// is restored are not lost.
  public init(queue: BoundedLogQueue?, levelStore: LogLevelStore? = nil) {
    self.queue = queue
    self.levelStore = queue == nil ? nil : levelStore
    if let saved = self.levelStore?.load() {
      current = saved.level
      persisted = saved
      queue?.setRetention(maxDays: saved.maxDays)
    }
  }

  public var level: LogLevel {
    get { lock.withLock { current } }
    set { if queue != nil { lock.withLock { current = newValue } } }
  }

  public func isEnabled(_ line: LogLevel) -> Bool {
    let configured = level
    return line != .off && line <= configured
  }

  public func log(_ line: LogLevel, _ tag: String, _ message: @autoclosure () -> String) {
    guard isEnabled(line) else { return }
    queue?.enqueue(line, tag: tag, message: message())
  }

  /// Reads `logger.logLevel` and `logger.logMaxDays` from the committed config.
  public func apply(config: NormalizedConfig) {
    guard let queue else { return }
    var text: String?
    if case .string(let value) = config.value(at: "logger.logLevel") { text = value }
    let next = LogLevel.parse(text)
    let previous = lock.withLock { () -> LogLevel in
      defer { current = next }
      return current
    }
    let days = LoggerSettings.maxDays(from: config.value(at: "logger.logMaxDays"))
    if let days { queue.setRetention(maxDays: days) }
    persist(next, days: days ?? LoggerSettings.defaultMaxDays)
    if previous != next { log(.info, "log", "level \(previous.label)->\(next.label)") }
  }

  public func flush() { queue?.flush() }

  /// Waits for the writer, at most `timeoutMs`. For the moment before the process ends.
  @discardableResult public func flush(timeoutMs: Int) -> Bool { queue?.flush(timeoutMs: timeoutMs) ?? true }

  private func persist(_ level: LogLevel, days: Int) {
    guard let levelStore else { return }
    let next = level == .off ? nil : LogLevelStore.Saved(level: level, maxDays: days)
    let changed = lock.withLock { () -> Bool in
      defer { persisted = next }
      return persisted != next
    }
    if changed { levelStore.save(next) }
  }
}

/// The process-wide logger the engine writes to. The host installs a logger that writes to logs.db; until then (and in
/// tests that do not install one) lines go nowhere.
public enum EngineLog {
  private static let lock = NSLock()
  private nonisolated(unsafe) static var logger: EngineLogger = .disabled

  public static var current: EngineLogger { lock.withLock { logger } }

  public static func install(_ next: EngineLogger) { lock.withLock { logger = next } }

  public static func error(_ tag: String, _ message: @autoclosure () -> String) { current.log(.error, tag, message()) }
  public static func warning(_ tag: String, _ message: @autoclosure () -> String) { current.log(.warning, tag, message()) }
  public static func info(_ tag: String, _ message: @autoclosure () -> String) { current.log(.info, tag, message()) }
  public static func debug(_ tag: String, _ message: @autoclosure () -> String) { current.log(.debug, tag, message()) }
  public static func verbose(_ tag: String, _ message: @autoclosure () -> String) { current.log(.verbose, tag, message()) }
}
