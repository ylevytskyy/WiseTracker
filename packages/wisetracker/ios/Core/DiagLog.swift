import Foundation

/// Where diagnostics lines go. Nil in release builds, so nothing is formatted or written.
public protocol DiagSink: AnyObject {
  func log(_ line: String)
}

/// One diagnostics line per event, key=value, for reading a real-phone test afterwards.
/// Safe by construction: no function takes or prints a latitude, longitude, altitude or distance
/// (a fix is reduced to its age and an accuracy bucket). Same lines as the Kotlin DiagLine.
public enum DiagLine {
  public static func processStart(pid: Int32) -> String { return "event=processStart pid=\(pid)" }

  public static func journeyStart(
    id: String, timeLimitMs: Int64, deadlineMs: Int64, access: AccessLevel, mode: Mode?
  ) -> String {
    return
      "event=journeyStart id=\(id) timeLimitMs=\(timeLimitMs) deadlineMs=\(deadlineMs) access=\(access.rawValue) mode=\(mode?.rawValue ?? "none")"
  }

  /// reason: user, limit, access, services, process (or saveFailed).
  public static func status(id: String, from: Status?, to: Status, reason: String) -> String {
    return "event=status id=\(id) from=\(from?.rawValue ?? "none") to=\(to.rawValue) reason=\(reason)"
  }

  /// source: callback (Core Location delegate) or receiver (Android broadcast).
  public static func delivery(source: String, batch: Int) -> String {
    return "event=delivery source=\(source) batch=\(batch)"
  }

  /// save: the save reason (first, moved, stillInterval, last), skipped or failed.
  public static func fixAccepted(_ fix: RawFix, save: String, movement: Movement, saved: Int) -> String {
    return "event=fix result=accepted save=\(save) \(fixFields(fix, movement, saved))"
  }

  public static func fixRejected(_ fix: RawFix, reason: String, movement: Movement, saved: Int) -> String {
    return "event=fix result=rejected reason=\(reason) \(fixFields(fix, movement, saved))"
  }

  private static func fixFields(_ fix: RawFix, _ movement: Movement, _ saved: Int) -> String {
    return
      "ageMs=\(fix.receivedProtectedMs - fix.recordedProtectedMs) acc=\(bucket(fix.accuracyM)) movement=\(movement.rawValue) saved=\(saved)"
  }

  private static func bucket(_ accuracyM: Double) -> String {
    if accuracyM <= 10 { return "<=10" }
    if accuracyM <= 50 { return "<=50" }
    return ">50"
  }

  public static func limitAlarm(nowMs: Int64, deadlineMs: Int64) -> String {
    return "event=limitAlarm nowMs=\(nowMs) deadlineMs=\(deadlineMs)"
  }

  /// result: due or notDue.
  public static func deadlineCheck(where place: String, nowMs: Int64, deadlineMs: Int64, result: String) -> String {
    return "event=deadlineCheck where=\(place) nowMs=\(nowMs) deadlineMs=\(deadlineMs) result=\(result)"
  }

  /// state: start or stop.
  public static func service(state: String) -> String { return "event=service state=\(state)" }

  public static func locationRequest(state: String, mode: Mode?) -> String {
    return "event=locationRequest state=\(state)" + (mode.map { " mode=\($0.rawValue)" } ?? "")
  }

  public static func error(journeyId: String?, code: String) -> String {
    return "event=error id=\(journeyId ?? "none") code=\(code)"
  }

  /// Why the journey changed status, from the new record (and the old one when it recovered).
  public static func statusReason(before: JourneyRecord?, after: JourneyRecord) -> String {
    if after.endReason == .timeLimit { return "limit" }
    if after.endReason == .user { return "user" }
    if let r = after.pauseReason ?? before?.pauseReason { return reasonWire(r) }
    return "user"
  }

  private static func reasonWire(_ r: Reason) -> String {
    switch r {
    case .accessReduced: return "access"
    case .locationServicesOff: return "services"
    case .processEnded: return "process"
    case .saveFailed: return "saveFailed"
    }
  }
}
