import CoreLocation
import Foundation

/// Pure mapping from `DesiredAccuracy` to Core Location `CLLocationAccuracy`.
public enum IOSAccuracyMapper {
  public static func clAccuracy(for accuracy: DesiredAccuracy) -> CLLocationAccuracy {
    switch accuracy {
    case .navigation: return kCLLocationAccuracyBestForNavigation
    case .high: return kCLLocationAccuracyBest
    case .medium: return kCLLocationAccuracyNearestTenMeters
    case .low: return kCLLocationAccuracyHundredMeters
    case .veryLow: return kCLLocationAccuracyKilometer
    case .lowest: return kCLLocationAccuracyThreeKilometers
    }
  }
}

/// Core Location adapter for `LocationHub` (Slice 3.1) and iOS survival/motion monitoring
/// (Milestone 6, Slices 6.1–6.2).
/// Maintains two separate `CLLocationManager` instances:
/// - `streamManager`: continuous tracking, `getCurrentPosition`, `watchPosition`, transition fixes
/// - `monitoringManager`: stationary regions, geofences, and significant location changes
@MainActor
public final class IOSLocationProvider: NSObject, LocationProviderPort, IOSLocationSurvivalPort,
  CLLocationManagerDelegate
{
  public let streamManager: CLLocationManager
  public let monitoringManager: CLLocationManager
  private let clock: ProtectedClock
  public weak var hub: LocationHub?
  public private(set) var isStreaming = false
  /// The stream's distance filter, applied to its fixes here: Core Location's own stays off (SoftwareDistanceFilter).
  private var streamDistanceFilterMeters: Double = 0
  private var softwareDistanceFilter = SoftwareDistanceFilter()

  public var onSystemDidPauseLocationUpdates: (@MainActor () -> Void)?
  public var onDidExitStationaryRegion: (@MainActor (MonitoredRegionSnapshot, LocationFix?) -> Void)?
  public var onSignificantLocationUpdate: (@MainActor ([LocationFix]) -> Void)?
  public var onAuthorizationChanged: (@MainActor (LocationAuthLevel) -> Void)?
  public var geofenceLog: GeofenceLog?
  /// A user geofence ENTER or EXIT (request id, action, wall ms). Callbacks that come before this is set are kept
  /// (newest 32, ids and actions only) and delivered when it is set: a region event can relaunch the app first.
  public var onGeofenceTransition: (@MainActor (String, TAction, Int64) -> Void)? {
    didSet {
      guard let handler = onGeofenceTransition else { return }
      for entry in pendingGeofenceCallbacks.drain() { handler(entry.requestId, entry.action, entry.receivedAtMs) }
    }
  }
  /// The answer to `requestGeofenceState` (user geofence ids only).
  public var onGeofenceState: (@MainActor (String, GeofenceInitialState) -> Void)?
  private var pendingGeofenceCallbacks = PendingGeofenceCallbacks()
  /// Regions started by this process, so `requestState` never reads `monitoredRegions` on the main thread.
  private var geofenceRegionsById: [String: CLCircularRegion] = [:]

  private var pendingArmCompletions: [String: [@MainActor (Bool) -> Void]] = [:]
  private var armedRegionsById: [String: CLCircularRegion] = [:]

  public init(
    streamManager: CLLocationManager = CLLocationManager(),
    monitoringManager: CLLocationManager = CLLocationManager(),
    clock: ProtectedClock = MonotonicClock()
  ) {
    self.streamManager = streamManager
    self.monitoringManager = monitoringManager
    self.clock = clock
    super.init()
    self.streamManager.delegate = self
    self.monitoringManager.delegate = self
    self.streamManager.pausesLocationUpdatesAutomatically = false
  }

  public var hasForegroundPermission: Bool {
    switch streamManager.authorizationStatus {
    case .authorizedAlways, .authorizedWhenInUse:
      return true
    default:
      return false
    }
  }

  public var authorizationLevel: LocationAuthLevel {
    switch streamManager.authorizationStatus {
    case .authorizedAlways:
      return .always
    case .authorizedWhenInUse:
      return .whenInUse
    default:
      return .denied
    }
  }

  public var isApproximateOnly: Bool {
    hasForegroundPermission && streamManager.accuracyAuthorization == .reducedAccuracy
  }

  public var hasBackgroundLocationMode: Bool {
    let modes = Bundle.main.object(forInfoDictionaryKey: "UIBackgroundModes") as? [String]
    return modes?.contains("location") ?? false
  }

  // MARK: - IOSLocationSurvivalPort

  public func createManagersAndSetDelegates() {
    if streamManager.delegate !== self {
      streamManager.delegate = self
    }
    if monitoringManager.delegate !== self {
      monitoringManager.delegate = self
    }
  }

  /// Reads `monitoringManager.monitoredRegions` off the main thread (can block up to 16 s at launch).
  public func fetchMonitoredRegionsOffMainThread(
    _ completion: @escaping @MainActor ([MonitoredRegionSnapshot]) -> Void
  ) {
    let manager = monitoringManager
    DispatchQueue.global(qos: .utility).async {
      let snapshots: [MonitoredRegionSnapshot] = manager.monitoredRegions.compactMap { region in
        guard let circular = region as? CLCircularRegion else { return nil }
        return MonitoredRegionSnapshot(
          identifier: circular.identifier,
          latitude: circular.center.latitude,
          longitude: circular.center.longitude,
          radiusMeters: circular.radius
        )
      }
      Task { @MainActor in
        completion(snapshots)
      }
    }
  }

  public func armStationaryRegion(
    identifier: String,
    anchor: MotionAnchor,
    radiusMeters: Double,
    completion: @escaping @MainActor (Bool) -> Void
  ) {
    guard CLLocationManager.isMonitoringAvailable(for: CLCircularRegion.self) else {
      completion(false)
      return
    }
    let clampedRadius = min(
      max(MotionEvaluators.iosMinStationaryRadiusMeters, radiusMeters),
      monitoringManager.maximumRegionMonitoringDistance > 0
        ? monitoringManager.maximumRegionMonitoringDistance
        : max(MotionEvaluators.iosMinStationaryRadiusMeters, radiusMeters)
    )
    let region = CLCircularRegion(
      center: CLLocationCoordinate2D(latitude: anchor.latitude, longitude: anchor.longitude),
      radius: clampedRadius,
      identifier: identifier
    )
    region.notifyOnExit = true
    region.notifyOnEntry = false
    armedRegionsById[identifier] = region
    pendingArmCompletions[identifier, default: []].append(completion)
    monitoringManager.startMonitoring(for: region)
  }

  public func removeStationaryRegion(identifier: String) {
    pendingArmCompletions.removeValue(forKey: identifier)
    if let cached = armedRegionsById.removeValue(forKey: identifier) {
      monitoringManager.stopMonitoring(for: cached)
      return
    }
    // Fall back to off-main-thread lookup so we never block the main thread reading monitoredRegions.
    let manager = monitoringManager
    DispatchQueue.global(qos: .utility).async {
      let match = manager.monitoredRegions.first(where: { $0.identifier == identifier })
      if let match {
        DispatchQueue.main.async {
          manager.stopMonitoring(for: match)
        }
      }
    }
  }

  /// Largest radius Core Location monitors; nil when it reports none.
  public var maxRegionMonitoringDistance: Double? {
    let distance = monitoringManager.maximumRegionMonitoringDistance
    return distance > 0 ? distance : nil
  }

  /// Starts monitoring a user geofence (entry and exit). `completion` gets true from `didStartMonitoringFor` and
  /// false from `monitoringDidFailFor`; the caller owns the timeout. No availability pre-check: when monitoring is
  /// unavailable Core Location reports it through `monitoringDidFailFor`.
  public func startMonitoringGeofence(
    identifier: String, latitude: Double, longitude: Double, radius: Double,
    completion: @escaping @MainActor (Bool) -> Void
  ) {
    let region = CLCircularRegion(
      center: CLLocationCoordinate2D(latitude: latitude, longitude: longitude), radius: radius, identifier: identifier)
    region.notifyOnEntry = true
    region.notifyOnExit = true
    pendingArmCompletions[identifier, default: []].append(completion)
    geofenceRegionsById[identifier] = region
    monitoringManager.startMonitoring(for: region)
  }

  /// Asks Core Location for the state of one started geofence; the answer reaches `onGeofenceState`. A region that
  /// is not monitored answers UNKNOWN.
  public func requestGeofenceState(_ requestId: String) {
    if let region = geofenceRegionsById[requestId] {
      monitoringManager.requestState(for: region)
      return
    }
    let manager = monitoringManager
    DispatchQueue.global(qos: .utility).async {
      let match = manager.monitoredRegions.first { $0.identifier == requestId }
      DispatchQueue.main.async {
        MainActor.assumeIsolated {
          if let match { manager.requestState(for: match) } else { self.onGeofenceState?(requestId, .UNKNOWN) }
        }
      }
    }
  }

  private func deliverGeofenceTransition(_ requestId: String, _ action: TAction) {
    let receivedAtMs = Int64(Date().timeIntervalSince1970 * 1000.0)
    if let handler = onGeofenceTransition {
      handler(requestId, action, receivedAtMs)
    } else {
      pendingGeofenceCallbacks.append(
        PendingGeofenceCallbacks.Entry(requestId: requestId, action: action, receivedAtMs: receivedAtMs))
    }
  }

  /// Stops the monitored regions with these identifiers. The lookup reads `monitoredRegions` off the main thread
  /// (it can block at launch); the stops and `completion` run on the main thread.
  public func stopMonitoringRegions(identifiers: [String], completion: @escaping @MainActor () -> Void) {
    let manager = monitoringManager
    let wanted = Set(identifiers)
    for id in identifiers { geofenceRegionsById[id] = nil }
    DispatchQueue.global(qos: .utility).async {
      let matches = manager.monitoredRegions.filter { wanted.contains($0.identifier) }
      DispatchQueue.main.async {
        MainActor.assumeIsolated {
          for region in matches { manager.stopMonitoring(for: region) }
          completion()
        }
      }
    }
  }

  /// Motion and the geofence side share one significant-change monitor; it runs while either wants it.
  private var slcOwners = SignificantChangeOwners()

  public func startSignificantLocationChanges() { applySlc(slcOwners.setMotion(true)) }

  public func stopSignificantLocationChanges() { applySlc(slcOwners.setMotion(false)) }

  /// The geofence owner: on while geofences-only mode is over capacity (proximity wake source).
  public func setGeofenceSignificantChanges(_ on: Bool) { applySlc(slcOwners.setGeofence(on)) }

  private func applySlc(_ action: SignificantChangeOwners.Action?) {
    switch action {
    case .start:
      guard CLLocationManager.significantLocationChangeMonitoringAvailable() else { return }
      monitoringManager.startMonitoringSignificantLocationChanges()
    case .stop:
      monitoringManager.stopMonitoringSignificantLocationChanges()
    case nil:
      break
    }
  }

  public func setPausesLocationUpdatesAutomatically(_ pauses: Bool) {
    streamManager.pausesLocationUpdatesAutomatically = pauses
  }

  // MARK: - LocationProviderPort

  public func startOrUpdateStream(_ settings: MergedStreamSettings) {
    streamManager.desiredAccuracy = IOSAccuracyMapper.clAccuracy(for: settings.accuracy)
    // Never a Core Location distance filter: on iOS 27 it lets the system suspend the app in the background.
    streamDistanceFilterMeters = settings.distanceFilterMeters
    let osFilter = SoftwareDistanceFilter.osDistanceFilterMeters(for: settings.distanceFilterMeters)
    streamManager.distanceFilter = osFilter > 0 ? osFilter : kCLDistanceFilterNone
    if settings.allowsBackgroundUpdates && hasBackgroundLocationMode {
      streamManager.allowsBackgroundLocationUpdates = true
    } else if !settings.allowsBackgroundUpdates {
      streamManager.allowsBackgroundLocationUpdates = false
    }
    if !isStreaming {
      isStreaming = true
      softwareDistanceFilter.reset()
      streamManager.startUpdatingLocation()
    }
  }

  public func stopStream() {
    if isStreaming {
      isStreaming = false
      streamManager.stopUpdatingLocation()
    }
    streamManager.allowsBackgroundLocationUpdates = false
  }

  public func convert(_ location: CLLocation, receivedProtectedMs: Int64? = nil, receivedWallMs: Int64? = nil)
    -> LocationFix
  {
    let recvProtected = receivedProtectedMs ?? clock.nowMs()
    let recvWall = receivedWallMs ?? Int64(Date().timeIntervalSince1970 * 1000.0)
    let recordedWall = Int64(location.timestamp.timeIntervalSince1970 * 1000.0)
    let recordedProtected = FixTiming.recordedProtectedMs(
      receivedProtectedMs: recvProtected,
      receivedWallMs: recvWall,
      recordedWallMs: recordedWall
    )
    let isMock: Bool
    if let sourceInfo = location.sourceInformation {
      isMock = sourceInfo.isSimulatedBySoftware || sourceInfo.isProducedByAccessory
    } else {
      isMock = false
    }
    return LocationFix(
      latitude: location.coordinate.latitude,
      longitude: location.coordinate.longitude,
      accuracy: location.horizontalAccuracy,
      altitude: location.verticalAccuracy >= 0 ? location.altitude : nil,
      altitudeAccuracy: location.verticalAccuracy >= 0 ? location.verticalAccuracy : nil,
      speed: location.speed >= 0 ? location.speed : nil,
      speedAccuracy: location.speedAccuracy >= 0 ? location.speedAccuracy : nil,
      heading: location.course >= 0 ? location.course : nil,
      headingAccuracy: location.courseAccuracy >= 0 ? location.courseAccuracy : nil,
      timestampMs: recordedWall,
      elapsedRealtimeMs: recordedProtected,
      isMock: isMock
    )
  }

  // MARK: - CLLocationManagerDelegate

  public nonisolated func locationManager(
    _ manager: CLLocationManager,
    didUpdateLocations locations: [CLLocation]
  ) {
    Task { @MainActor [weak self] in
      guard let self else { return }
      let recvProtected = self.clock.nowMs()
      let recvWall = Int64(Date().timeIntervalSince1970 * 1000.0)
      let fixes = locations.map {
        self.convert($0, receivedProtectedMs: recvProtected, receivedWallMs: recvWall)
      }
      if manager === self.streamManager {
        let passed = self.softwareDistanceFilter.admit(
          fixes, distanceFilterMeters: self.streamDistanceFilterMeters)
        if !passed.isEmpty { self.hub?.deliverLocations(passed) }
      } else if manager === self.monitoringManager {
        self.onSignificantLocationUpdate?(fixes)
      }
    }
  }

  public nonisolated func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
    let nsError = error as NSError
    let code: LocationErrorCode
    if nsError.domain == kCLErrorDomain {
      switch CLError.Code(rawValue: nsError.code) {
      case .denied:
        code = .permissionDenied
      case .network:
        code = .networkError
      default:
        code = .locationUnknown
      }
    } else {
      code = .locationUnknown
    }
    Task { @MainActor [weak self] in
      guard let self, manager === self.streamManager else { return }
      self.hub?.deliverError(code)
    }
  }

  public nonisolated func locationManagerDidPauseLocationUpdates(_ manager: CLLocationManager) {
    Task { @MainActor [weak self] in
      guard let self, manager === self.streamManager else { return }
      // Core Location paused updates: clear isStreaming so subsequent settlement / transition-fix
      // leases call startUpdatingLocation() again.
      self.isStreaming = false
      self.onSystemDidPauseLocationUpdates?()
    }
  }

  public nonisolated func locationManager(
    _ manager: CLLocationManager,
    didStartMonitoringFor region: CLRegion
  ) {
    let id = region.identifier
    Task { @MainActor [weak self] in
      guard let self, manager === self.monitoringManager else { return }
      if let completions = self.pendingArmCompletions.removeValue(forKey: id) {
        for completion in completions {
          completion(true)
        }
      }
    }
  }

  public nonisolated func locationManager(
    _ manager: CLLocationManager,
    monitoringDidFailFor region: CLRegion?,
    withError error: Error
  ) {
    let id = region?.identifier
    Task { @MainActor [weak self] in
      guard let self, manager === self.monitoringManager else { return }
      guard let id else {
        // Core Location gave no region (e.g. the 20-region limit): every pending geofence start failed. Stationary
        // arms keep waiting, as before.
        for pendingId in Array(self.pendingArmCompletions.keys) where GeofenceRequestId.parse(pendingId) != nil {
          for completion in self.pendingArmCompletions.removeValue(forKey: pendingId) ?? [] { completion(false) }
        }
        return
      }
      self.armedRegionsById.removeValue(forKey: id)
      self.geofenceRegionsById[id] = nil
      if let completions = self.pendingArmCompletions.removeValue(forKey: id) {
        for completion in completions {
          completion(false)
        }
      }
    }
  }

  public nonisolated func locationManager(
    _ manager: CLLocationManager,
    didExitRegion region: CLRegion
  ) {
    let snapshot: MonitoredRegionSnapshot
    if let circular = region as? CLCircularRegion {
      snapshot = MonitoredRegionSnapshot(
        identifier: circular.identifier,
        latitude: circular.center.latitude,
        longitude: circular.center.longitude,
        radiusMeters: circular.radius
      )
    } else {
      snapshot = MonitoredRegionSnapshot(
        identifier: region.identifier,
        latitude: 0,
        longitude: 0,
        radiusMeters: MotionEvaluators.iosMinStationaryRadiusMeters
      )
    }
    Task { @MainActor [weak self] in
      guard let self, manager === self.monitoringManager else { return }
      // A user geofence goes to the geofence side; only a stationary region reaches the stationary callback.
      if GeofenceRequestId.parse(snapshot.identifier) != nil {
        self.deliverGeofenceTransition(snapshot.identifier, .EXIT)
        return
      }
      let lastFix = manager.location.map { self.convert($0) }
      self.onDidExitStationaryRegion?(snapshot, lastFix)
    }
  }

  public nonisolated func locationManager(_ manager: CLLocationManager, didEnterRegion region: CLRegion) {
    let id = region.identifier
    Task { @MainActor [weak self] in
      guard let self, manager === self.monitoringManager, GeofenceRequestId.parse(id) != nil else { return }
      self.deliverGeofenceTransition(id, .ENTER)
    }
  }

  public nonisolated func locationManager(_ manager: CLLocationManager, didDetermineState state: CLRegionState, for region: CLRegion) {
    let id = region.identifier
    let mapped: GeofenceInitialState
    switch state {
    case .inside: mapped = .INSIDE
    case .outside: mapped = .OUTSIDE
    default: mapped = .UNKNOWN
    }
    Task { @MainActor [weak self] in
      guard let self, manager === self.monitoringManager, GeofenceRequestId.parse(id) != nil else { return }
      self.onGeofenceState?(id, mapped)
    }
  }

  public nonisolated func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
    Task { @MainActor [weak self] in
      guard let self, manager === self.streamManager else { return }
      self.onAuthorizationChanged?(self.authorizationLevel)
    }
  }
}
