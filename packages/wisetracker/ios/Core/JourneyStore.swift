import Foundation

public enum AccessLevel: String {
  case always, whileUsing, approximate
  case noAccess = "none"
}

public enum Mode: String { case full, limited }

public enum Status: String { case starting, active, paused, needsResume, ending, ended }

/// Why a journey is paused, or why a gap started.
public enum Reason: String { case accessReduced, locationServicesOff, processEnded, saveFailed }

public enum EndReason: String { case user, timeLimit }

public enum Offer: String { case end, resume }

public enum JourneyError: String {
  case alreadyActive = "ALREADY_ACTIVE"
  case idConflict = "ID_CONFLICT"
  case invalidTimeLimit = "INVALID_TIME_LIMIT"
  case notFound = "NOT_FOUND"
  case noSpace = "NO_SPACE"
  case accessDenied = "ACCESS_DENIED"
  case devTimeSourceInRelease = "DEV_TIME_SOURCE_IN_RELEASE"
  case startFailed = "START_FAILED"
  case endFailed = "END_FAILED"
  case notResumable = "NOT_RESUMABLE"
  case storeUnreadable = "STORE_UNREADABLE"
}

public struct Gap: Equatable {
  public var fromMs: Int64
  public var toMs: Int64?
  public var reason: Reason
}

/// The saved journey state. All times are protected-clock milliseconds.
public struct JourneyRecord {
  public var id: String
  public var owner: String
  public var timeLimitMs: Int64
  public var maxLimitMs: Int64
  public var timeSource: String
  public var access: AccessLevel
  public var status: Status
  public var mode: Mode?
  public var pauseReason: Reason?
  public var needsResume: Bool
  public var startedAtMs: Int64
  public var deadlineMs: Int64
  public var lastLocationAtMs: Int64?
  public var gaps: [Gap]
  public var endReason: EndReason?
  /// True while a tracking stop has failed and still has to be retried.
  public var stopPending: Bool = false
  /// True while Location Services is back on but continuing failed; retried until it works.
  public var continuePending: Bool = false

  /// What the host app may offer the user.
  public var offers: [Offer] {
    switch status {
    case .active, .ending, .needsResume: return [.end]
    case .paused: return needsResume || continuePending ? [.end, .resume] : [.end]
    default: return []
    }
  }
}

public struct JourneyResult {
  public let error: JourneyError?
  public let state: JourneyRecord?
  public var ok: Bool { return error == nil }
}

/// A port call that failed.
public struct PortFailure: Error {
  public init() {}
}

public protocol ProtectedClock {
  /// Monotonic milliseconds that include sleep.
  func nowMs() -> Int64
}

/// Ports below throw PortFailure when they fail.
public protocol JourneyStore {
  func save(_ record: JourneyRecord) throws
  func load() throws -> JourneyRecord?
  func clear() throws
}

public protocol KeyPort {
  func createKey(journeyId: String) throws
  func destroyKey(journeyId: String) throws
}

public protocol TrackingPort {
  func requestTracking(mode: Mode) throws
  func stopTracking() throws
}

public protocol SpaceCheck {
  /// True when space for saving this journey's end is reserved.
  func endSpaceReserved() -> Bool
}
