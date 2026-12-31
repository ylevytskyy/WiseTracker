import Foundation

/// The protected clock: milliseconds from CLOCK_MONOTONIC_RAW, which Apple documents as a monotonic
/// clock that keeps counting while the phone sleeps (only CLOCK_UPTIME_RAW stops in sleep). It is
/// not the wall clock, so changing the date or time settings cannot move it. It restarts from an
/// arbitrary point at every reboot, so it can't measure time across one (milestone 6 handles that).
public struct MonotonicClock: ProtectedClock {
  public init() {}

  public func nowMs() -> Int64 {
    return Int64(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) / 1_000_000)
  }
}

/// Puts a fix's recorded time on the protected clock, from how old it was on arrival by the
/// wall clock. Only the fix's age comes from the wall clock, so a wrong date setting can't shift a
/// journey's limit; at worst it makes a fix look too old or invalid, and the gate rejects it.
public enum FixTiming {
  /// Recording times up to 2 s in the future count as "just now" (clock jitter between sources).
  static let jitterToleranceMs: Int64 = 2000

  public static func recordedProtectedMs(
    receivedProtectedMs: Int64, receivedWallMs: Int64, recordedWallMs: Int64
  ) -> Int64 {
    var age = receivedWallMs - recordedWallMs
    if age < 0 && age > -jitterToleranceMs { age = 0 }
    return receivedProtectedMs - age
  }
}
