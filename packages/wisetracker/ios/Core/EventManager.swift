import Foundation

/// A single event emitted from native core toward the JS bridge.
public struct TrackingEvent<Payload> {
  public let name: String
  public let payload: Payload
  public let watchId: String?

  public init(name: String, payload: Payload, watchId: String? = nil) {
    self.name = name
    self.payload = payload
    self.watchId = watchId
  }
}

/// Pre-`ready` event gate with a bounded per-type ring buffer (default 100 events per event name).
/// Overflow drops the oldest buffered event of that same type while preserving cross-type order.
/// Uses a `flushing` gate so concurrent live emits cannot overtake buffered events or interleave
/// `location` -> `motionchange` transitions while keeping sink invocations outside the lock.
public final class EventManager<Payload>: @unchecked Sendable {
  public typealias Sink = (TrackingEvent<Payload>) -> Void

  public let maxBufferedPerType: Int

  private let lock = NSLock()
  private var currentBridgeId: String?
  private var sink: Sink?
  private var ready: Bool = false
  private var flushing: Bool = false
  private var buffer: [TrackingEvent<Payload>] = []
  private var countsByType: [String: Int] = [:]
  private var droppedByType: [String: Int] = [:]

  public init(maxBufferedPerType: Int = 100) {
    self.maxBufferedPerType = max(0, maxBufferedPerType)
  }

  public var isReady: Bool {
    lock.withLock { ready && sink != nil }
  }

  public var activeBridgeId: String? {
    lock.withLock { currentBridgeId }
  }

  public var bufferedCount: Int {
    lock.withLock { buffer.count }
  }

  public func bufferedCount(for name: String) -> Int {
    lock.withLock { countsByType[name, default: 0] }
  }

  public func droppedCount(for name: String) -> Int {
    lock.withLock { droppedByType[name, default: 0] }
  }

  public func attach(bridgeId: String, ready: Bool = false, sink: @escaping Sink) {
    let shouldDrain: Bool = lock.withLock {
      self.currentBridgeId = bridgeId
      self.sink = sink
      self.ready = ready
      guard ready, !self.flushing else { return false }
      self.flushing = true
      return true
    }
    if shouldDrain {
      drainLoop()
    }
  }

  public func markReady(bridgeId: String) {
    let shouldDrain: Bool = lock.withLock {
      guard self.currentBridgeId == bridgeId, self.sink != nil else { return false }
      self.ready = true
      guard !self.flushing else { return false }
      self.flushing = true
      return true
    }
    if shouldDrain {
      drainLoop()
    }
  }

  public func detach(bridgeId: String) {
    lock.withLock {
      guard self.currentBridgeId == bridgeId else { return }
      self.currentBridgeId = nil
      self.sink = nil
      self.ready = false
    }
  }

  public func emit(_ event: TrackingEvent<Payload>) {
    let shouldDrain: Bool = lock.withLock {
      let live = self.ready && self.sink != nil
      enqueueLocked(event, enforceCap: !live)
      guard live, !self.flushing else { return false }
      self.flushing = true
      return true
    }
    if shouldDrain {
      drainLoop()
    }
  }

  /// Emits `location` strictly before `motionchange` (both live and when buffered).
  public func emitMotionTransition(location: Payload, motionChange: Payload) {
    let locEvent = TrackingEvent(name: "location", payload: location)
    let mcEvent = TrackingEvent(name: "motionchange", payload: motionChange)
    let shouldDrain: Bool = lock.withLock {
      let live = self.ready && self.sink != nil
      enqueueLocked(locEvent, enforceCap: !live)
      enqueueLocked(mcEvent, enforceCap: !live)
      guard live, !self.flushing else { return false }
      self.flushing = true
      return true
    }
    if shouldDrain {
      drainLoop()
    }
  }

  private func drainLoop() {
    while true {
      let next: (Sink, TrackingEvent<Payload>)? = lock.withLock {
        guard self.ready, let activeSink = self.sink, !self.buffer.isEmpty else {
          self.flushing = false
          return nil
        }
        let event = self.buffer.removeFirst()
        let remaining = (self.countsByType[event.name] ?? 1) - 1
        if remaining <= 0 {
          self.countsByType.removeValue(forKey: event.name)
        } else {
          self.countsByType[event.name] = remaining
        }
        return (activeSink, event)
      }
      guard let (activeSink, event) = next else { return }
      activeSink(event)
    }
  }

  private func enqueueLocked(_ event: TrackingEvent<Payload>, enforceCap: Bool) {
    if enforceCap {
      guard maxBufferedPerType > 0 else {
        droppedByType[event.name, default: 0] += 1
        return
      }
      let currentCount = countsByType[event.name, default: 0]
      if currentCount >= maxBufferedPerType {
        if let oldestIdx = buffer.firstIndex(where: { $0.name == event.name }) {
          buffer.remove(at: oldestIdx)
          countsByType[event.name] = currentCount - 1
          droppedByType[event.name, default: 0] += 1
        }
      }
    }
    buffer.append(event)
    countsByType[event.name, default: 0] += 1
  }
}
