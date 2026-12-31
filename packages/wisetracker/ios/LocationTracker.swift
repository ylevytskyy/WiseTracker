import CoreLocation
import Foundation
import UIKit

/// The Core Location side of tracking: starts and stops updates, and passes fixes and access
/// changes upward. Main thread only. Never logs, prints or stores a location.
final class LocationTracker: NSObject, CLLocationManagerDelegate, TrackingPort {
  private let manager = CLLocationManager()
  /// Every delivery of fixes, in order, as the system reports it.
  var onFixes: (([CLLocation]) -> Void)?
  /// Diagnostics lines; nil in a release build.
  var diag: DiagSink?
  /// Authorization, accuracy or Location Services may have changed.
  var onAuthorizationChange: (() -> Void)?
  private var pendingRequest: ((AccessLevel, Bool) -> Void)?
  private var statusWhenAsked: CLAuthorizationStatus = .notDetermined
  private var requestTimeout: DispatchWorkItem?

  override init() {
    super.init()
    manager.delegate = self
    manager.desiredAccuracy = kCLLocationAccuracyBest
    manager.distanceFilter = kCLDistanceFilterNone
    manager.pausesLocationUpdatesAutomatically = false
    manager.showsBackgroundLocationIndicator = true
  }

  var precise: Bool { return manager.accuracyAuthorization == .fullAccuracy }

  var accessLevel: AccessLevel {
    return AccessMapper.level(manager.authorizationStatus, precise: precise)
  }

  /// True when the app's Info.plist lists the location background mode. Without it, turning on
  /// background updates crashes, so tracking refuses to start instead.
  static var hasBackgroundMode: Bool {
    let modes = Bundle.main.object(forInfoDictionaryKey: "UIBackgroundModes") as? [String]
    return modes?.contains("location") ?? false
  }

  // MARK: TrackingPort

  func requestTracking(mode: Mode) throws {
    let level = accessLevel
    guard level == .always || level == .whileUsing, Self.hasBackgroundMode else { throw PortFailure() }
    // Under While Using, wait until the app is open (the core retries); never start from the background.
    guard TrackingGate.allows(mode: mode, appIsActive: UIApplication.shared.applicationState == .active)
    else { throw PortFailure() }
    manager.allowsBackgroundLocationUpdates = true
    manager.showsBackgroundLocationIndicator = true
    manager.startUpdatingLocation()
    diag?.log(DiagLine.locationRequest(state: "start", mode: mode))
  }

  func stopTracking() throws {
    manager.stopUpdatingLocation()
    manager.allowsBackgroundLocationUpdates = false
    diag?.log(DiagLine.locationRequest(state: "stop", mode: nil))
  }

  // MARK: Access requests

  /// Asks the system for access when it can be asked; answers with the level and whether it is
  /// precise once the user has chosen (or after 60 s, when no prompt can appear).
  func requestAccess(always: Bool, completion: @escaping (AccessLevel, Bool) -> Void) {
    let status = manager.authorizationStatus
    switch (status, always) {
    case (.notDetermined, false): manager.requestWhenInUseAuthorization()
    case (.notDetermined, true), (.authorizedWhenInUse, true): manager.requestAlwaysAuthorization()
    default:
      completion(accessLevel, precise)
      return
    }
    finishRequest()
    statusWhenAsked = status
    pendingRequest = completion
    let timeout = DispatchWorkItem { [weak self] in self?.finishRequest() }
    requestTimeout = timeout
    DispatchQueue.main.asyncAfter(deadline: .now() + 60, execute: timeout)
  }

  private func finishRequest() {
    requestTimeout?.cancel()
    requestTimeout = nil
    guard let done = pendingRequest else { return }
    pendingRequest = nil
    done(accessLevel, precise)
  }

  /// Whether Location Services is on. The system warns when this is read on the main thread, so it
  /// is read on a background queue and the answer comes back on the main thread.
  private static let servicesQueue = DispatchQueue(label: "wisetracker.location-services", qos: .utility)

  static func readLocationServices(_ completion: @escaping (Bool) -> Void) {
    // One serial queue, so answers come back in the order they were asked.
    servicesQueue.async {
      let on = CLLocationManager.locationServicesEnabled()
      DispatchQueue.main.async { completion(on) }
    }
  }

  // MARK: CLLocationManagerDelegate

  func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
    onFixes?(locations)
  }

  func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
    if pendingRequest != nil && manager.authorizationStatus != statusWhenAsked { finishRequest() }
    onAuthorizationChange?()
  }

  func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
    // A denied error is handled through the authorization callback. Other errors (no fix yet)
    // are normal and are seen as a delayed location if they last.
    diag?.log(DiagLine.error(journeyId: nil, code: "CL_\((error as NSError).code)"))
  }
}
