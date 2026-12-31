import Foundation
import os

/// Diagnostics for a real-phone test: one line per event, Logger subsystem test.invalid.wisetracker,
/// category journey, every field public. Only exists in a debug build (#if DEBUG); a release build
/// has no sink, so nothing is formatted or written. Lines come from DiagLine, which cannot carry a
/// coordinate.
#if DEBUG
  final class IOSDiag: DiagSink {
    static let shared = IOSDiag()
    private let logger = Logger(subsystem: "test.invalid.wisetracker", category: "journey")

    func log(_ line: String) {
      logger.info("\(line, privacy: .public)")
    }
  }
#endif

/// `GeofenceLog` over the diagnostics sink: lines (ids, request ids and counts only) reach the logger in a debug
/// build; in a release build the sink is nil and nothing is written.
final class DiagGeofenceLog: GeofenceLog, @unchecked Sendable {
  private let sink: DiagSink?

  init(sink: DiagSink? = Diag.sink) { self.sink = sink }

  func line(_ text: String) { sink?.log(text) }
}

/// The sink to use: the logger in a debug build, nothing in a release build.
enum Diag {
  static var sink: DiagSink? {
    #if DEBUG
      return IOSDiag.shared
    #else
      return nil
    #endif
  }
}
