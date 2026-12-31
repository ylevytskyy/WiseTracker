import Foundation
import XCTest

@testable import WiseTrackerCore

func runAccuracyCase(_ json: [String: Any]) -> [String] {
  guard let cases = json["accuracyCases"] as? [[String: Any]] else {
    return ["missing accuracyCases"]
  }
  var failures: [String] = []
  for (idx, item) in cases.enumerated() {
    let id = item["id"] as? String ?? "case-\(idx)"
    let expectedRaw = item["expected"] as? String ?? ""
    let expectedRank = (item["rank"] as? NSNumber)?.intValue ?? -1
    let inputPayload = RuntimePayload.fromAny(item["input"])
    let actual = DesiredAccuracy.fromPluginValue(inputPayload)
    if actual.rawValue != expectedRaw {
      failures.append("\(id): expected \(expectedRaw), got \(actual.rawValue)")
    }
    if actual.rank != expectedRank {
      failures.append("\(id): expected rank \(expectedRank), got \(actual.rank)")
    }
  }
  return failures
}

@MainActor
final class FakeLocationProvider: LocationProviderPort {
  var startCalls: [MergedStreamSettings] = []
  var stopCount = 0
  var hasForegroundPermission = true
  var isApproximateOnly = false

  func startOrUpdateStream(_ settings: MergedStreamSettings) {
    startCalls.append(settings)
  }

  func stopStream() {
    stopCount += 1
  }
}

@MainActor
final class LocationAcquisitionTests: XCTestCase {
  func testSharedDesiredAccuracyCases() {
    XCTAssertEqual(DesiredAccuracy.fromPluginValue(.int(100)), .low)
    XCTAssertEqual(DesiredAccuracy.fromPluginValue(.int(-2)), .navigation)
    XCTAssertEqual(DesiredAccuracy.fromPluginValue(.int(-1)), .high)
    XCTAssertEqual(DesiredAccuracy.finest(.low, .navigation), .navigation)
    XCTAssertEqual(DesiredAccuracy.finest(.medium, .veryLow), .medium)
  }

  func testHubMergesFinestAccuracySmallestDistanceFilterAndImmediateDeferTime() {
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)

    let tracking = hub.acquire(
      owner: "tracking",
      settings: LocationStreamSettings(
        accuracy: .low,
        distanceFilterMeters: 50,
        intervalMs: 5000,
        fastestIntervalMs: 2000,
        deferTimeMs: 10_000,
        allowsBackgroundUpdates: true
      ),
      onLocation: { _ in },
      onError: { _ in }
    )

    XCTAssertEqual(provider.startCalls.count, 1)
    XCTAssertEqual(provider.startCalls[0].accuracy, .low)
    XCTAssertEqual(provider.startCalls[0].distanceFilterMeters, 50)
    XCTAssertEqual(provider.startCalls[0].deferTimeMs, 10_000)
    XCTAssertTrue(provider.startCalls[0].allowsBackgroundUpdates)

    let watch = hub.acquire(
      owner: "watch-1",
      settings: LocationStreamSettings(
        accuracy: .high,
        distanceFilterMeters: 0,
        intervalMs: 1000,
        fastestIntervalMs: -1,
        deferTimeMs: 0,
        allowsBackgroundUpdates: false
      ),
      onLocation: { _ in },
      onError: { _ in }
    )

    XCTAssertEqual(provider.startCalls.count, 2)
    XCTAssertEqual(provider.startCalls[1].accuracy, .high)
    XCTAssertEqual(provider.startCalls[1].distanceFilterMeters, 0)
    XCTAssertEqual(provider.startCalls[1].intervalMs, 1000)
    XCTAssertEqual(provider.startCalls[1].deferTimeMs, 0)
    XCTAssertTrue(provider.startCalls[1].allowsBackgroundUpdates)

    // Releasing one client never stops the other; stream downgrades back to tracking's settings.
    hub.release(watch.leaseId)
    XCTAssertEqual(provider.stopCount, 0)
    XCTAssertEqual(provider.startCalls.count, 3)
    XCTAssertEqual(provider.startCalls[2].accuracy, .low)
    XCTAssertEqual(provider.startCalls[2].distanceFilterMeters, 50)
    XCTAssertEqual(provider.startCalls[2].deferTimeMs, 10_000)

    // Releasing the last client stops the native stream.
    hub.release(tracking.leaseId)
    XCTAssertEqual(provider.stopCount, 1)
  }

  func testHubProcessesEveryFixInOrderAndAppliesPerClientDuplicateAndIntervalRules() {
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)

    var receivedStrict: [Int64] = []
    var receivedIdentical: [Int64] = []
    var receivedThrottled: [Int64] = []

    _ = hub.acquire(
      owner: "strict",
      settings: LocationStreamSettings(accuracy: .high, distanceFilterMeters: 0, allowIdenticalLocations: false),
      onLocation: { receivedStrict.append($0.elapsedRealtimeMs) },
      onError: { _ in }
    )
    _ = hub.acquire(
      owner: "allow-dup",
      settings: LocationStreamSettings(accuracy: .high, distanceFilterMeters: 0, allowIdenticalLocations: true),
      onLocation: { receivedIdentical.append($0.elapsedRealtimeMs) },
      onError: { _ in }
    )
    _ = hub.acquire(
      owner: "throttled",
      settings: LocationStreamSettings(accuracy: .high, distanceFilterMeters: 0, intervalMs: 5000, allowIdenticalLocations: false),
      onLocation: { receivedThrottled.append($0.elapsedRealtimeMs) },
      onError: { _ in }
    )

    let fix1 = LocationFix(
      latitude: 50.45,
      longitude: 30.52,
      accuracy: 8.0,
      timestampMs: 1_700_000_000_000,
      elapsedRealtimeMs: 10_000
    )
    let fix1Dup = LocationFix(
      latitude: 50.45,
      longitude: 30.52,
      accuracy: 8.0,
      timestampMs: 1_700_000_000_000,
      elapsedRealtimeMs: 11_000
    )
    let fix2SameCoordsNewTime = LocationFix(
      latitude: 50.45,
      longitude: 30.52,
      accuracy: 8.0,
      timestampMs: 1_700_000_002_000,
      elapsedRealtimeMs: 12_000
    )
    let fix3AfterInterval = LocationFix(
      latitude: 50.46,
      longitude: 30.53,
      accuracy: 6.0,
      timestampMs: 1_700_000_006_000,
      elapsedRealtimeMs: 16_000
    )

    hub.deliverLocations([fix1, fix1Dup, fix2SameCoordsNewTime, fix3AfterInterval])

    // Exact duplicate skipped for strict, kept for allow-dup; same coords with newer timestamp kept for strict.
    XCTAssertEqual(receivedStrict, [10_000, 12_000, 16_000])
    XCTAssertEqual(receivedIdentical, [10_000, 11_000, 12_000, 16_000])
    // Throttled client (5000ms) gets 10_000 and 16_000 only.
    XCTAssertEqual(receivedThrottled, [10_000, 16_000])
  }

  // MARK: - Slice 3.2: getCurrentPosition & watchPosition

  func testGetCurrentPositionCollectsSamplesEmitsNonPersistedIntermediatesAndReturnsBest() async throws {
    let clock = FakeClock(nowMs: 50_000)
    let timer = FakeTimerScheduler()
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let store = FakeLocationStore()
    let runtime = TrackingRuntimeCore(
      platform: .ios,
      locationHub: hub,
      locationStore: store,
      clock: clock,
      timerScheduler: timer
    )
    var emitted: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { emitted.append($0) }
    _ = try await runtime.ready(
      bridgeId: "b1",
      config: [
        "geolocation": .object(["stationaryRadius": .int(10)]),
        "persistence": .object(["extras": .object(["env": .string("cfg"), "shared": .string("cfg")])]),
      ]
    )
    _ = try await runtime.start()

    let task = Task { @MainActor in
      try await runtime.getCurrentPosition(options: [
        "samples": .int(3),
        "extras": .object(["shared": .string("call"), "req": .int(1)]),
      ])
    }

    // Wait until lease is acquired
    for _ in 0..<20 where hub.activeLeaseCount == 0 {
      await Task.yield()
    }
    XCTAssertEqual(hub.activeLeaseCount, 1)

    // Pre-request cached fix (elapsedRealtimeMs < 50_000) must be ignored
    hub.deliverLocations([
      LocationFix(latitude: 1.0, longitude: 1.0, accuracy: 5.0, timestampMs: 1_700_000_000_000, elapsedRealtimeMs: 49_000)
    ])
    XCTAssertEqual(hub.activeLeaseCount, 1)

    // 3 fresh samples (none <= 10m early-stop, so collects all 3 and picks best = 12m)
    hub.deliverLocations([
      LocationFix(latitude: 50.1, longitude: 30.1, accuracy: 30.0, timestampMs: 1_700_000_001_000, elapsedRealtimeMs: 50_100),
      LocationFix(latitude: 50.2, longitude: 30.2, accuracy: 12.0, timestampMs: 1_700_000_002_000, elapsedRealtimeMs: 50_200),
      LocationFix(latitude: 50.3, longitude: 30.3, accuracy: 18.0, timestampMs: 1_700_000_003_000, elapsedRealtimeMs: 50_300),
    ])

    let result = try await task.value
    XCTAssertEqual(hub.activeLeaseCount, 0)
    XCTAssertEqual(provider.stopCount, 1)

    // Best sample (12m at 50.2) returned with sample=false and merged extras (per-call wins)
    guard case .object(let obj) = result,
      case .object(let coords) = obj["coords"],
      case .object(let extras) = obj["extras"]
    else {
      return XCTFail("Expected object payload")
    }
    XCTAssertEqual(coords["accuracy"], .double(12.0))
    XCTAssertEqual(coords["latitude"], .double(50.2))
    XCTAssertEqual(obj["sample"], .bool(false))
    XCTAssertEqual(extras["env"], .string("cfg"))
    XCTAssertEqual(extras["shared"], .string("call"))
    XCTAssertEqual(extras["req"], .int(1))

    // 3 intermediate sample:true events + 1 final persisted location event
    let locEvents = emitted.filter { $0.name == "location" }
    XCTAssertEqual(locEvents.count, 4)
    let sampleFlags = locEvents.compactMap { ev -> Bool? in
      if case .object(let d) = ev.payload, case .bool(let s) = d["sample"] { return s }
      return nil
    }
    XCTAssertEqual(sampleFlags, [true, true, true, false])
    // Only final result is persisted (never intermediate samples)
    XCTAssertEqual(store.inserted.count, 1)
    XCTAssertEqual(store.inserted[0].source, .currentPosition)
    XCTAssertFalse(store.inserted[0].sample)
  }

  func testGetCurrentPositionStopsEarlyOnDesiredAccuracyAndUsesMonotonicCache() async throws {
    let clock = FakeClock(nowMs: 100_000)
    let timer = FakeTimerScheduler()
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let store = FakeLocationStore()
    let runtime = TrackingRuntimeCore(
      platform: .ios,
      locationHub: hub,
      locationStore: store,
      clock: clock,
      timerScheduler: timer
    )
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1")

    // Seed cache with a 15m fix at monotonic 95_000 (age = 5000ms)
    hub.deliverLocations([
      LocationFix(latitude: 40.0, longitude: -70.0, accuracy: 15.0, timestampMs: 1_700_000_000_000, elapsedRealtimeMs: 95_000)
    ])

    // maximumAge=10_000 & desiredAccuracy=20 -> immediate cache hit without acquiring stream
    let cached = try await runtime.getCurrentPosition(options: [
      "maximumAge": .int(10_000),
      "desiredAccuracy": .int(20),
    ])
    XCTAssertEqual(provider.startCalls.count, 0)
    if case .object(let obj) = cached, case .object(let coords) = obj["coords"] {
      XCTAssertEqual(coords["latitude"], .double(40.0))
    } else {
      XCTFail("Expected cached location")
    }

    // Explicit desiredAccuracy=10 fails cache gate (15 > 10), so must acquire stream and time out with 408
    let timeoutTask = Task { @MainActor in
      try await runtime.getCurrentPosition(options: [
        "maximumAge": .int(10_000),
        "desiredAccuracy": .int(10),
        "timeout": .double(0.1), // floored to 1s
      ])
    }
    for _ in 0..<20 where timer.scheduled.isEmpty {
      await Task.yield()
    }
    XCTAssertEqual(timer.scheduled.last?.delayMs, 1000)
    timer.fireAll()

    do {
      _ = try await timeoutTask.value
      XCTFail("Expected 408 timeout")
    } catch let err as LocationErrorCode {
      XCTAssertEqual(err, .timeout)
    }
    XCTAssertEqual(hub.activeLeaseCount, 0)
  }

  func testGetCurrentPositionApproximatePermissionReturnsFirstFixImmediately() async throws {
    let clock = FakeClock(nowMs: 10_000)
    let timer = FakeTimerScheduler()
    let provider = FakeLocationProvider()
    provider.isApproximateOnly = true
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, clock: clock, timerScheduler: timer)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1")

    let task = Task { @MainActor in
      try await runtime.getCurrentPosition(options: ["samples": .int(5), "desiredAccuracy": .int(5)])
    }
    for _ in 0..<20 where hub.activeLeaseCount == 0 {
      await Task.yield()
    }
    // Coarse 1500m fix still finishes immediately under approximate-only access
    hub.deliverLocations([
      LocationFix(latitude: 51.5, longitude: -0.1, accuracy: 1500.0, timestampMs: 1_700_000_000_000, elapsedRealtimeMs: 10_500)
    ])
    let res = try await task.value
    if case .object(let obj) = res, case .object(let coords) = obj["coords"] {
      XCTAssertEqual(coords["accuracy"], .double(1500.0))
    } else {
      XCTFail("Expected coarse fix")
    }
    XCTAssertEqual(hub.activeLeaseCount, 0)
  }

  func testWatchPositionEmitsPerFixTimeoutWithoutKillingStreamAndCleansUpPerBridge() async throws {
    let clock = FakeClock(nowMs: 20_000)
    let timer = FakeTimerScheduler()
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let store = FakeLocationStore()
    let runtime = TrackingRuntimeCore(
      platform: .ios,
      locationHub: hub,
      locationStore: store,
      clock: clock,
      timerScheduler: timer
    )
    var events: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { events.append($0) }
    _ = try await runtime.ready(bridgeId: "b1")

    try await runtime.watchPosition(
      bridgeId: "b1",
      watchId: "w-1",
      options: ["interval": .int(1000), "timeout": .int(5000), "persist": .bool(true)]
    )
    XCTAssertEqual(hub.activeLeaseCount, 1)

    // Per-fix timeout fires 408 watchpositionerror but MUST NOT kill the watch stream
    timer.fireAll()
    XCTAssertEqual(hub.activeLeaseCount, 1)
    XCTAssertTrue(events.contains { $0.name == "watchpositionerror" && $0.watchId == "w-1" && $0.payload == .int(408) })

    // Subsequent fix still arrives and persists
    hub.deliverLocations([
      LocationFix(latitude: 48.85, longitude: 2.35, accuracy: 9.0, timestampMs: 1_700_000_010_000, elapsedRealtimeMs: 26_000)
    ])
    XCTAssertTrue(events.contains { $0.name == "watchposition" && $0.watchId == "w-1" })
    XCTAssertEqual(store.inserted.count, 1)
    XCTAssertEqual(store.inserted[0].source, .watch)

    // Detaching bridge releases the watch lease cleanly
    runtime.detachBridge(bridgeId: "b1")
    XCTAssertEqual(hub.activeLeaseCount, 0)
    XCTAssertEqual(provider.stopCount, 1)
  }

  func testHubEnforcesDownstreamDistanceFilterPerClient() {
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)

    var trackingFixes: [Double] = []
    var watchFixes: [Double] = []

    _ = hub.acquire(
      owner: "tracking-50m",
      settings: LocationStreamSettings(accuracy: .high, distanceFilterMeters: 50),
      onLocation: { trackingFixes.append($0.latitude) },
      onError: { _ in }
    )
    _ = hub.acquire(
      owner: "watch-0m",
      settings: LocationStreamSettings(accuracy: .high, distanceFilterMeters: 0),
      onLocation: { watchFixes.append($0.latitude) },
      onError: { _ in }
    )

    // Move ~11m (0.0001 deg lat) -> watch gets it, 50m tracking skips it
    // Move ~111m (0.001 deg lat) -> both get it
    hub.deliverLocations([
      LocationFix(latitude: 50.0000, longitude: 30.0, accuracy: 5, timestampMs: 1000, elapsedRealtimeMs: 1000),
      LocationFix(latitude: 50.0001, longitude: 30.0, accuracy: 5, timestampMs: 2000, elapsedRealtimeMs: 2000),
      LocationFix(latitude: 50.0010, longitude: 30.0, accuracy: 5, timestampMs: 3000, elapsedRealtimeMs: 3000),
    ])

    XCTAssertEqual(watchFixes, [50.0000, 50.0001, 50.0010])
    XCTAssertEqual(trackingFixes, [50.0000, 50.0010])
  }

  func testGetCurrentPositionOverridesSlowIntervalClientAndReturnsBestPartialOnTimeout() async throws {
    let clock = FakeClock(nowMs: 10_000)
    let timer = FakeTimerScheduler()
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, clock: clock, timerScheduler: timer)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1")

    // Slow 30s time-based client already active
    let slow = hub.acquire(
      owner: "slow-watch",
      settings: LocationStreamSettings(accuracy: .low, distanceFilterMeters: 0, intervalMs: 30_000),
      onLocation: { _ in },
      onError: { _ in }
    )
    XCTAssertEqual(hub.activeMergedSettings?.intervalMs, 30_000)

    let task = Task { @MainActor in
      try await runtime.getCurrentPosition(options: ["samples": .int(5), "desiredAccuracy": .int(5)])
    }
    for _ in 0..<20 where hub.activeLeaseCount < 2 {
      await Task.yield()
    }
    // Merged interval drops to 1000ms so slow client cannot starve getCurrentPosition
    XCTAssertEqual(hub.activeMergedSettings?.intervalMs, 1000)

    // Deliver only 2 partial samples (neither hits 5m target), then fire timeout -> returns best partial (14m)
    hub.deliverLocations([
      LocationFix(latitude: 50.1, longitude: 30.1, accuracy: 25.0, timestampMs: 10_100, elapsedRealtimeMs: 10_100),
      LocationFix(latitude: 50.2, longitude: 30.2, accuracy: 14.0, timestampMs: 10_200, elapsedRealtimeMs: 10_200),
    ])
    timer.fireAll()

    let res = try await task.value
    if case .object(let obj) = res, case .object(let coords) = obj["coords"] {
      XCTAssertEqual(coords["accuracy"], .double(14.0))
    } else {
      XCTFail("Expected partial best sample")
    }
    XCTAssertEqual(hub.activeLeaseCount, 1)
    XCTAssertEqual(hub.activeMergedSettings?.intervalMs, 30_000)
    hub.release(slow.leaseId)
  }

  func testGetCurrentPositionTaskCancellationReleasesLeaseAndTimer() async throws {
    let clock = FakeClock(nowMs: 10_000)
    let timer = FakeTimerScheduler()
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, clock: clock, timerScheduler: timer)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1")

    let task = Task { @MainActor in
      try await runtime.getCurrentPosition(options: ["samples": .int(3)])
    }
    for _ in 0..<20 where hub.activeLeaseCount == 0 {
      await Task.yield()
    }
    XCTAssertEqual(hub.activeLeaseCount, 1)
    XCTAssertEqual(timer.scheduled.count, 1)

    task.cancel()
    for _ in 0..<20 where hub.activeLeaseCount > 0 {
      await Task.yield()
    }
    XCTAssertEqual(hub.activeLeaseCount, 0)
    XCTAssertEqual(timer.scheduled.count, 0)
    XCTAssertEqual(provider.stopCount, 1)
  }

  func testPermissionDeniedRejectsGetCurrentPositionAndPreventsZombieWatch() async throws {
    let timer = FakeTimerScheduler()
    let provider = FakeLocationProvider()
    provider.hasForegroundPermission = false
    let hub = LocationHub(provider: provider)
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, timerScheduler: timer)
    var events: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { events.append($0) }
    _ = try await runtime.ready(bridgeId: "b1")

    do {
      _ = try await runtime.getCurrentPosition()
      XCTFail("Expected permissionDenied")
    } catch let err as LocationErrorCode {
      XCTAssertEqual(err, .permissionDenied)
    }

    try await runtime.watchPosition(bridgeId: "b1", watchId: "w-denied", options: [:])
    XCTAssertEqual(hub.activeLeaseCount, 0)
    XCTAssertEqual(timer.scheduled.count, 0)
    XCTAssertTrue(events.contains { $0.name == "watchpositionerror" && $0.watchId == "w-denied" && $0.payload == .int(1) })
  }

  func testPersistFalseAndMaxRecordsZeroGatePersistence() async throws {
    let clock = FakeClock(nowMs: 10_000)
    let provider = FakeLocationProvider()
    let hub = LocationHub(provider: provider)
    let store = FakeLocationStore()
    let runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub, locationStore: store, clock: clock)
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1")
    _ = try await runtime.start()

    hub.deliverLocations([
      LocationFix(latitude: 50.0, longitude: 30.0, accuracy: 5.0, timestampMs: 10_000, elapsedRealtimeMs: 9_500)
    ])
    // persist: false prevents persisting even when enabled == true
    _ = try await runtime.getCurrentPosition(options: ["maximumAge": .int(5000), "persist": .bool(false)])
    XCTAssertEqual(store.inserted.count, 0)

    // maxRecordsToPersist: 0 prevents persisting even with explicit persist: true
    _ = try await runtime.setConfig(["persistence": .object(["maxRecordsToPersist": .int(0)])])
    _ = try await runtime.getCurrentPosition(options: ["maximumAge": .int(5000), "persist": .bool(true)])
    XCTAssertEqual(store.inserted.count, 0)
  }
}

final class FakeClock: ProtectedClock, @unchecked Sendable {
  var currentMs: Int64
  init(nowMs: Int64) { self.currentMs = nowMs }
  func nowMs() -> Int64 { currentMs }
}

@MainActor
final class FakeTimerScheduler: LocationTimerScheduler {
  struct ScheduledItem {
    let id: String
    let delayMs: Int64
    let block: () -> Void
  }
  var scheduled: [ScheduledItem] = []

  func schedule(delayMs: Int64, block: @escaping @MainActor () -> Void) -> CancellableTimer {
    let id = UUID().uuidString
    scheduled.append(ScheduledItem(id: id, delayMs: delayMs, block: block))
    return CancellableTimer { [weak self] in
      self?.scheduled.removeAll { $0.id == id }
    }
  }

  func fireAll() {
    let items = scheduled
    scheduled.removeAll()
    for item in items {
      item.block()
    }
  }
}

final class FakeLocationStore: TrackingLocationStorePort, @unchecked Sendable {
  var inserted: [LocationRecordInput] = []
  func insertLocation(
    _ input: LocationRecordInput,
    enabled: Bool,
    config: NormalizedConfig,
    nowMs: Int64
  ) throws -> InsertLocationResult {
    guard
      PersistencePolicy.shouldPersist(
        source: input.source,
        sample: input.sample,
        requestedPersist: input.requestedPersist,
        enabled: enabled,
        config: config
      )
    else { return .skipped }
    inserted.append(input)
    return .inserted(id: Int64(inserted.count), uuid: input.uuid)
  }
}
