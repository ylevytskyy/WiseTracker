import XCTest
@testable import WiseTrackerCore

/// iOS may refuse to keep a backgrounded app running when it stops location updates and starts them again:
/// the stream that keeps the app alive must stay on while the motion executor swaps one lease for another.
@MainActor
final class IOSStreamHandoverTests: XCTestCase {
  private var provider: FakeLocationProviderForMotion!
  private var runtime: TrackingRuntimeCore!
  private var executor: IOSMotionEffectExecutor!

  override func setUp() async throws {
    provider = FakeLocationProviderForMotion()
    let hub = LocationHub(provider: provider)
    runtime = TrackingRuntimeCore(platform: .ios, locationHub: hub)
    executor = IOSMotionEffectExecutor(
      runtime: runtime,
      locationHub: hub,
      locationPort: FakeIOSLocationSurvivalPort(),
      activityPort: FakeIOSMotionActivityPort(),
      timerScheduler: ManualMotionTimerScheduler()
    )
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
  }

  private func run(_ effects: [MotionEffect]) {
    executor.execute(effects: effects, motionState: runtime.currentMotionState, config: runtime.currentConfig)
  }

  func testResumingFullTrackingFromLowPrecisionNeverStopsTheStream() {
    run([.startTrackingStream(holdRegularDelivery: false)])
    run([.keepUpdatesAtLowPrecision])
    let stopsBefore = provider.stopCount

    run([.applyTrackingConfig])

    XCTAssertEqual(provider.stopCount, stopsBefore, "the stream was stopped between the low-precision and the tracking lease")
    XCTAssertTrue(provider.isStreaming)
  }

  /// A pending stop ends when a fix is further than the stationary radius (25 m) plus its own accuracy from where the
  /// phone stopped. With 100 m fixes that needs a 125 m walk; a short walk was missed on 2026-12-15 08:32-08:37.
  func testWhileAStopIsPendingTheStreamAsksForFixesFineEnoughToSeeAShortWalk() {
    run([.startTrackingStream(holdRegularDelivery: false)])
    run([.keepUpdatesAtLowPrecision])

    let accuracy = try? XCTUnwrap(provider.lastMergedSettings?.accuracy)
    XCTAssertNotNil(accuracy)
    XCTAssertLessThanOrEqual(accuracy?.rank ?? Int.max, DesiredAccuracy.high.rank)
  }

  func testDroppingToLowPrecisionWhileTrackingNeverStopsTheStream() {
    run([.startTrackingStream(holdRegularDelivery: false)])
    let stopsBefore = provider.stopCount

    run([.keepUpdatesAtLowPrecision])

    XCTAssertEqual(provider.stopCount, stopsBefore, "the stream was stopped between the tracking and the low-precision lease")
    XCTAssertTrue(provider.isStreaming)
  }

  func testStartingTrackingFromLowPrecisionNeverStopsTheStream() {
    run([.keepUpdatesAtLowPrecision])
    let stopsBefore = provider.stopCount

    run([.startTrackingStream(holdRegularDelivery: false)])

    XCTAssertEqual(provider.stopCount, stopsBefore, "the stream was stopped between the low-precision and the tracking lease")
    XCTAssertTrue(provider.isStreaming)
  }

  func testStartingTrackingFromTheSettlementLeaseNeverStopsTheStream() {
    run([.keepAliveForSettlement])
    let stopsBefore = provider.stopCount

    run([.startTrackingStream(holdRegularDelivery: false)])

    XCTAssertEqual(provider.stopCount, stopsBefore, "the stream was stopped between the settlement and the tracking lease")
    XCTAssertTrue(provider.isStreaming)
  }
}
