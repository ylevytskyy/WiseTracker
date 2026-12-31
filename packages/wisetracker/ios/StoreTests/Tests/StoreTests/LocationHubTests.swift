import CoreLocation
import XCTest

@testable import StoreTests

@MainActor
final class LocationHubTests: XCTestCase {
  private var dir: URL!

  override func setUpWithError() throws {
    dir = FileManager.default.temporaryDirectory.appendingPathComponent(
      "wt-loc-hub-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
  }

  override func tearDownWithError() throws {
    try? FileManager.default.removeItem(at: dir)
  }

  func testIOSProviderMaintainsSeparateStreamAndMonitoringManagersAndMapsAccuracy() {
    let provider = IOSLocationProvider()
    XCTAssertTrue(provider.streamManager !== provider.monitoringManager)
    XCTAssertEqual(IOSAccuracyMapper.clAccuracy(for: .navigation), kCLLocationAccuracyBestForNavigation)
    XCTAssertEqual(IOSAccuracyMapper.clAccuracy(for: .high), kCLLocationAccuracyBest)
    XCTAssertEqual(IOSAccuracyMapper.clAccuracy(for: .medium), kCLLocationAccuracyNearestTenMeters)
    XCTAssertEqual(IOSAccuracyMapper.clAccuracy(for: .low), kCLLocationAccuracyHundredMeters)
    XCTAssertEqual(IOSAccuracyMapper.clAccuracy(for: .veryLow), kCLLocationAccuracyKilometer)
    XCTAssertEqual(IOSAccuracyMapper.clAccuracy(for: .lowest), kCLLocationAccuracyThreeKilometers)
  }

  func testMultiClientLeasesOnIOSProviderNeverStopOtherClients() {
    let provider = IOSLocationProvider()
    let hub = LocationHub(provider: provider)
    provider.hub = hub

    var c1Count = 0
    var c2Count = 0
    let lease1 = hub.acquire(
      owner: "tracking",
      settings: LocationStreamSettings(accuracy: .low, distanceFilterMeters: 50),
      onLocation: { _ in c1Count += 1 },
      onError: { _ in }
    )
    let lease2 = hub.acquire(
      owner: "watch-1",
      settings: LocationStreamSettings(accuracy: .navigation, distanceFilterMeters: 0),
      onLocation: { _ in c2Count += 1 },
      onError: { _ in }
    )

    XCTAssertTrue(provider.isStreaming)
    XCTAssertEqual(provider.streamManager.desiredAccuracy, kCLLocationAccuracyBestForNavigation)
    XCTAssertEqual(provider.streamManager.distanceFilter, kCLDistanceFilterNone)

    // Stopping lease2 downgrades streamManager to lease1's settings and keeps streaming active.
    hub.release(lease2.leaseId)
    XCTAssertTrue(provider.isStreaming)
    XCTAssertEqual(provider.streamManager.desiredAccuracy, kCLLocationAccuracyHundredMeters)
    XCTAssertEqual(provider.streamManager.distanceFilter, 50)

    let fix = provider.convert(
      CLLocation(
        coordinate: CLLocationCoordinate2D(latitude: 50.45, longitude: 30.52),
        altitude: 100,
        horizontalAccuracy: 10,
        verticalAccuracy: 5,
        timestamp: Date()
      )
    )
    hub.deliverLocations([fix])
    XCTAssertEqual(c1Count, 1)
    XCTAssertEqual(c2Count, 0)

    hub.release(lease1.leaseId)
    XCTAssertFalse(provider.isStreaming)
  }

  func testGetCurrentPositionPersistsToTrackingDatabaseWhenEnabled() async throws {
    let db = try TrackingDatabase(directory: dir)
    defer { db.close() }

    final class PermittedProvider: LocationProviderPort {
      var hasForegroundPermission: Bool { true }
      var isApproximateOnly: Bool { false }
      var starts = 0
      var stops = 0
      func startOrUpdateStream(_ settings: MergedStreamSettings) { starts += 1 }
      func stopStream() { stops += 1 }
    }

    let provider = PermittedProvider()
    let hub = LocationHub(provider: provider)
    let clock = MonotonicClock()
    let runtime = TrackingRuntimeCore(
      platform: .ios,
      locationHub: hub,
      locationStore: db,
      clock: clock
    )
    runtime.attachBridge(bridgeId: "sim-b1") { _ in }
    _ = try await runtime.ready(bridgeId: "sim-b1")
    _ = try await runtime.start()

    let task = Task { @MainActor in
      try await runtime.getCurrentPosition(options: ["samples": .int(2), "desiredAccuracy": .int(15)])
    }
    for _ in 0..<20 where hub.activeLeaseCount == 0 {
      await Task.yield()
    }
    let nowMono = clock.nowMs()
    hub.deliverLocations([
      LocationFix(
        latitude: 50.4501,
        longitude: 30.5234,
        accuracy: 8.0,
        timestampMs: Int64(Date().timeIntervalSince1970 * 1000.0),
        elapsedRealtimeMs: nowMono + 10
      )
    ])

    _ = try await task.value
    XCTAssertEqual(try db.getCount(), 1)
    XCTAssertEqual(provider.stops, 1)
  }
}
