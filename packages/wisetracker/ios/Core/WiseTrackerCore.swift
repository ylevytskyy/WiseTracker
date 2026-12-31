import Foundation

/// Platform-neutral journey core. Foundation only: no UIKit, no CoreLocation.
public enum WiseTrackerCore {
  public static func libraryVersion() -> String {
    return "0.0.1"
  }
}
