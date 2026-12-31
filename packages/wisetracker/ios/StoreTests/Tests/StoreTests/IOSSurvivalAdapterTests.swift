import CoreLocation
import UIKit
import XCTest

@testable import StoreTests

@MainActor
final class IOSSurvivalAdapterTests: XCTestCase {
  func testIOSLocationProviderFetchesMonitoredRegionsOffMainThreadAndForwardsDelegates() async throws {
    final class SpyLocationManager: CLLocationManager {
      var recordedPausesValues: [Bool] = []
      var startUpdatingCount = 0
      override var pausesLocationUpdatesAutomatically: Bool {
        get { recordedPausesValues.last ?? false }
        set { recordedPausesValues.append(newValue) }
      }
      override func startUpdatingLocation() {
        startUpdatingCount += 1
      }
    }

    let spyStream = SpyLocationManager()
    let provider = IOSLocationProvider(streamManager: spyStream)
    provider.createManagersAndSetDelegates()
    XCTAssertTrue(provider.streamManager.delegate === provider)
    XCTAssertTrue(provider.monitoringManager.delegate === provider)

    let exp = expectation(description: "off-main-thread monitoredRegions callback on MainActor")
    provider.fetchMonitoredRegionsOffMainThread { regions in
      XCTAssertTrue(Thread.isMainThread)
      XCTAssertNotNil(regions)
      exp.fulfill()
    }
    await fulfillment(of: [exp], timeout: 5.0)

    // Verify pausesLocationUpdatesAutomatically toggle.
    provider.setPausesLocationUpdatesAutomatically(true)
    XCTAssertEqual(spyStream.recordedPausesValues.last, true)
    provider.setPausesLocationUpdatesAutomatically(false)
    XCTAssertEqual(spyStream.recordedPausesValues.last, false)

    // Verify locationManagerDidPauseLocationUpdates clears isStreaming so startOrUpdateStream
    // restarts startUpdatingLocation() for settlement / transition fix.
    let settings = MergedStreamSettings(
      accuracy: .high,
      distanceFilterMeters: 10,
      intervalMs: 1000,
      fastestIntervalMs: -1,
      deferTimeMs: 0,
      allowsBackgroundUpdates: false
    )
    provider.startOrUpdateStream(settings)
    XCTAssertTrue(provider.isStreaming)
    XCTAssertEqual(spyStream.startUpdatingCount, 1)

    let pauseExp = expectation(description: "didPauseLocationUpdates forwarded")
    provider.onSystemDidPauseLocationUpdates = {
      pauseExp.fulfill()
    }
    provider.locationManagerDidPauseLocationUpdates(provider.streamManager)
    await fulfillment(of: [pauseExp], timeout: 2.0)
    XCTAssertFalse(provider.isStreaming)

    provider.startOrUpdateStream(settings)
    XCTAssertTrue(provider.isStreaming)
    XCTAssertEqual(spyStream.startUpdatingCount, 2)

    // Verify didExitRegion forwarding preserves CLCircularRegion center & radius.
    let exitExp = expectation(description: "didExitRegion forwarded")
    var exitedRegion: MonitoredRegionSnapshot?
    provider.onDidExitStationaryRegion = { snapshot, _ in
      exitedRegion = snapshot
      exitExp.fulfill()
    }
    let region = CLCircularRegion(
      center: CLLocationCoordinate2D(latitude: 50.45, longitude: 30.52),
      radius: 50,
      identifier: StationaryRegionId.make(transitionId: 7)
    )
    provider.locationManager(provider.monitoringManager, didExitRegion: region)
    await fulfillment(of: [exitExp], timeout: 2.0)
    XCTAssertEqual(exitedRegion?.identifier, "wisetracker.stationary.7")
    XCTAssertEqual(exitedRegion?.latitude, 50.45)
    XCTAssertEqual(exitedRegion?.longitude, 30.52)
    XCTAssertEqual(exitedRegion?.radiusMeters, 50.0)
  }

  func testUISceneSafeNotificationObserverHandlesBackgroundAndForegroundWithoutWindow() async throws {
    let center = NotificationCenter()
    let observer = IOSNotificationLifecycleObserver(center: center)
    let runtime = TrackingRuntimeCore(platform: .ios)
    let locationProvider = IOSLocationProvider()
    let bootStore = UserDefaultsBootStore(key: "wisetracker.test.boot.\(UUID().uuidString)")
    let bgFetch = IOSBackgroundFetchAdapter(taskIdentifier: "test.invalid.wisetracker.fetch.test")

    let coordinator = IOSSurvivalCoordinator(
      runtime: runtime,
      locationPort: locationProvider,
      backgroundTaskPort: UIKitBackgroundTaskAdapter(),
      backgroundFetchPort: bgFetch,
      appStatePort: UIKitAppStateAdapter(),
      bootStore: bootStore
    )

    let bgExp = expectation(description: "didEnterBackground forwarded")
    let fgExp = expectation(description: "willEnterForeground forwarded")
    coordinator.onPrepareForSuspension = { bgExp.fulfill() }
    coordinator.onEnterForeground = { fgExp.fulfill() }

    observer.start(coordinator: coordinator)
    defer { observer.stop() }

    center.post(name: UIApplication.didEnterBackgroundNotification, object: nil)
    center.post(name: UIApplication.willEnterForegroundNotification, object: nil)
    await fulfillment(of: [bgExp, fgExp], timeout: 2.0)
  }

  func testUserDefaultsBootStoreRoundTripsBootId() {
    let key = "wisetracker.test.boot.\(UUID().uuidString)"
    defer { UserDefaults.standard.removeObject(forKey: key) }

    let store1 = UserDefaultsBootStore(key: key)
    XCTAssertNil(store1.loadSavedBootId())
    store1.saveBootId("boot-42")

    let store2 = UserDefaultsBootStore(key: key)
    XCTAssertEqual(store2.loadSavedBootId(), "boot-42")
  }
}
