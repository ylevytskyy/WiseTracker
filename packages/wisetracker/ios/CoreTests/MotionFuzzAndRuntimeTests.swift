import Foundation
import XCTest

@testable import WiseTrackerCore

private struct SplitMix64 {
  private var state: UInt64

  init(seed: UInt64) {
    self.state = seed
  }

  mutating func next() -> UInt64 {
    state &+= 0x9E37_79B9_7F4A_7C15
    var z = state
    z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
    z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
    return z ^ (z >> 31)
  }

  mutating func nextInt(_ upperBound: Int) -> Int {
    Int(next() % UInt64(upperBound))
  }

  mutating func nextBool() -> Bool {
    (next() & 1) == 1
  }
}

final class MotionFuzzAndRuntimeTests: XCTestCase {
  /// Mirrors the Kotlin test: a restarted Android process has no anchor, so the first usable fix becomes it.
  func testAfterARestartTheFirstUsableFixBecomesTheAnchorOnAndroid() {
    let config = MotionConfig(platform: .android)
    let env = MotionEnvironment(nowElapsedMs: 1_000)
    var state = MotionState(enabled: true, phase: .stationary, transitionId: 7)
    for (lat, accuracy) in [(10.0, 400.0), (10.0, 10.0), (10.01, 10.0)] {
      XCTAssertFalse(state.isMoving)
      state = MotionReducer.reduce(
        state: state, input: .stationaryExit(location: nil, isCurrentRegion: true), config: config, env: env
      ).state
      let fix = MotionAnchor(
        latitude: lat, longitude: 20.0, accuracy: accuracy, timestampMs: 1, elapsedRealtimeMs: 1)
      state = MotionReducer.reduce(
        state: state,
        input: .exitVerificationFixResult(transitionId: state.pendingExitVerificationTransitionId ?? -1, fix: fix),
        config: config, env: env
      ).state
    }
    XCTAssertTrue(state.isMoving)
  }

  func testAndroidSlcStopTimeoutFloorAndZeroOptOut() {
    var cfg = MotionConfig.defaults(platform: .android)
    cfg.useSignificantChangesOnly = true
    cfg.stopTimeoutMinutes = 5.0
    XCTAssertEqual(MotionEvaluators.effectiveStopTimeoutMs(config: cfg), 20 * 60_000)

    cfg.stopTimeoutMinutes = 25.0
    XCTAssertEqual(MotionEvaluators.effectiveStopTimeoutMs(config: cfg), 25 * 60_000)

    cfg.stopTimeoutMinutes = 0.0
    XCTAssertEqual(MotionEvaluators.effectiveStopTimeoutMs(config: cfg), 0)

    cfg.useSignificantChangesOnly = false
    cfg.stopTimeoutMinutes = 5.0
    XCTAssertEqual(MotionEvaluators.effectiveStopTimeoutMs(config: cfg), 5 * 60_000)
  }

  func testRandomizedTimerAndRaceFuzzInvariants() {
    var rng = SplitMix64(seed: 0x5EED_1234_ABCD_5678)
    let activities: [MotionActivityType] = [.still, .walking, .running, .inVehicle, .onBicycle, .unknown]

    for trial in 0..<80 {
      let platform: ConfigPlatform = (trial % 2 == 0) ? .ios : .android
      var config = MotionConfig.defaults(platform: platform)
      config.isMoving = rng.nextBool()
      config.stopTimeoutMinutes = Double([0, 1, 5][rng.nextInt(3)])
      config.stopDetectionDelayMinutes = Double([0, 1][rng.nextInt(2)])
      config.motionTriggerDelayMs = Int64([0, 5000][rng.nextInt(2)])
      config.stopOnStationary = rng.nextBool()
      config.disableStopDetection = rng.nextBool()
      config.stopAfterElapsedMinutes = Double([0, 10][rng.nextInt(2)])
      config.preventSuspend = rng.nextBool()

      var env = MotionEnvironment(
        authorization: [.always, .whenInUse, .denied][rng.nextInt(3)],
        isForeground: rng.nextBool(),
        motionPermissionGranted: rng.nextBool(),
        nowElapsedMs: 1_000,
        bootId: "boot-1"
      )
      var state = MotionState()

      for _ in 0..<60 {
        env.nowElapsedMs += Int64(rng.nextInt(120_000))
        if rng.nextInt(15) == 0 {
          env.authorization = [.always, .whenInUse, .denied][rng.nextInt(3)]
          env.isForeground = rng.nextBool()
          env.motionPermissionGranted = rng.nextBool()
        }

        let prevTid = state.transitionId
        let input: MotionInput
        switch rng.nextInt(19) {
        case 0: input = .start
        case 1: input = .startGeofences
        case 2: input = .stop
        case 3: input = .changePace(moving: rng.nextBool())
        case 4:
          let act = MotionActivity(
            type: activities[rng.nextInt(activities.count)],
            confidence: 100,
            timestampMs: env.nowElapsedMs
          )
          input = .activityUpdate(act)
        case 5:
          let token = rng.nextBool() ? (state.motionDelayToken ?? 9999) : 9999
          input = .motionTriggerDelayFired(token: token)
        case 6:
          let token = rng.nextBool() ? (state.stopTimerToken ?? 9999) : 9999
          input = .stopDelayFired(token: token)
        case 7:
          let token = rng.nextBool() ? (state.stopTimerToken ?? 9999) : 9999
          input = .stopTimeoutFired(token: token)
        case 8:
          let token = rng.nextBool() ? (state.elapsedLimitToken ?? 9999) : 9999
          input = .elapsedLimitFired(token: token)
        case 9:
          let tid = rng.nextBool() ? state.transitionId : max(0, state.transitionId - 1)
          let fix: MotionAnchor? = rng.nextBool()
            ? MotionAnchor(
              latitude: 37.33 + Double(rng.nextInt(100)) * 0.0001,
              longitude: -122.03,
              accuracy: Double(5 + rng.nextInt(40)),
              timestampMs: 1_700_000_000_000 + env.nowElapsedMs,
              elapsedRealtimeMs: env.nowElapsedMs
            )
            : nil
          input = .transitionFixResult(transitionId: tid, fix: fix)
        case 10:
          let tid = rng.nextBool() ? state.transitionId : max(0, state.transitionId - 1)
          input = .stationaryRegionArmed(transitionId: tid, success: rng.nextBool(), anchor: state.lastValidLocation)
        case 11:
          let loc = MotionAnchor(
            latitude: 37.33 + Double(rng.nextInt(200)) * 0.0001,
            longitude: -122.03,
            accuracy: Double(5 + rng.nextInt(30)),
            timestampMs: 1_700_000_000_000 + env.nowElapsedMs,
            elapsedRealtimeMs: env.nowElapsedMs
          )
          input = .stationaryExit(location: loc, isCurrentRegion: rng.nextBool())
        case 12:
          let loc = MotionAnchor(
            latitude: 37.33 + Double(rng.nextInt(100)) * 0.0001,
            longitude: -122.03,
            accuracy: Double(5 + rng.nextInt(20)),
            timestampMs: 1_700_000_000_000 + env.nowElapsedMs,
            elapsedRealtimeMs: env.nowElapsedMs
          )
          input = .streamLocation(loc)
        case 13: input = .foregroundReady(transitionId: rng.nextBool() ? state.transitionId : 0)
        case 14: input = .foregroundDenied(transitionId: rng.nextBool() ? state.transitionId : 0)
        case 15:
          let prevSlc = config.useSignificantChangesOnly
          config.useSignificantChangesOnly = !prevSlc
          input = .configChanged(previousUseSignificantChangesOnly: prevSlc)
        case 16:
          let verifyId = rng.nextBool() ? (state.pendingExitVerificationTransitionId ?? 9999) : 9999
          let fix = MotionAnchor(
            latitude: 37.33 + Double(rng.nextInt(200)) * 0.0001,
            longitude: -122.03,
            accuracy: Double(5 + rng.nextInt(25)),
            timestampMs: 1_700_000_000_000 + env.nowElapsedMs,
            elapsedRealtimeMs: env.nowElapsedMs
          )
          input = .exitVerificationFixResult(transitionId: verifyId, fix: rng.nextBool() ? fix : nil)
        case 17: input = .permissionRevoked
        default: input = .systemDidPauseLocationUpdates
        }

        let res = MotionReducer.reduce(state: state, input: input, config: config, env: env)
        state = res.state

        // Core invariants that must hold after EVERY step under arbitrary races:
        XCTAssertGreaterThanOrEqual(state.transitionId, prevTid)
        XCTAssertEqual(state.phase == .disabled, !state.enabled)
        if state.phase == .geofencesOnly {
          XCTAssertTrue(state.enabled)
          XCTAssertEqual(state.trackingMode, .geofences)
          XCTAssertFalse(state.isMoving)
        }
        switch state.phase {
        case .starting, .tracking, .stopDelay, .stopPending:
          XCTAssertTrue(state.isMoving, "Phase \(state.phase) must have isMoving=true")
        case .disabled, .settling, .stationary, .triggerPending, .geofencesOnly:
          XCTAssertFalse(state.isMoving, "Phase \(state.phase) must have isMoving=false")
        }
        if let pendingStop = state.pendingStopTransitionId {
          XCTAssertEqual(state.phase, .settling)
          XCTAssertEqual(pendingStop, state.transitionId)
        }

        // Stale transition fix must NEVER mutate state or emit effects.
        if state.transitionId > 0 {
          let stale = MotionReducer.reduce(
            state: state,
            input: .transitionFixResult(transitionId: state.transitionId - 1, fix: nil),
            config: config,
            env: env
          )
          XCTAssertEqual(stale.state, state)
          XCTAssertTrue(stale.effects.isEmpty)
        }
      }
    }
  }

  @MainActor
  func testRuntimeFeedsRawLocationToMotionBeforeLocationFilter() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios, clock: FakeClock(nowMs: 10_000))
    var delivered: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { delivered.append($0) }
    _ = try await runtime.ready(bridgeId: "b1", config: [
      "geolocation": .object([
        "stationaryRadius": .int(25),
        "filter": .object([
          "policy": .string("Conservative"),
          "trackingAccuracyThreshold": .int(50),
        ]),
      ]),
      "activity": .object(["stopTimeout": .int(5)]),
    ])
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)

    let anchorFix = MotionAnchor(latitude: 37.3318, longitude: -122.0312, accuracy: 5.0, timestampMs: 1_000, elapsedRealtimeMs: 1_000)
    let tid = await runtime.motionStateSnapshot().transitionId
    _ = try await runtime.submitMotionInput(.transitionFixResult(transitionId: tid, fix: anchorFix))
    let phaseAfterFix = await runtime.motionStateSnapshot().phase
    XCTAssertEqual(phaseAfterFix, .tracking)

    // Enter stopPending via still activity
    _ = try await runtime.submitMotionInput(.activityUpdate(MotionActivity(type: .still, confidence: 100, timestampMs: 2_000)))
    let phaseAfterStill = await runtime.motionStateSnapshot().phase
    XCTAssertEqual(phaseAfterStill, .stopPending)

    // Now deliver a raw location that LocationFilter REJECTS (accuracy 80 > threshold 50),
    // but whose displacement (distance ~150m - 80m = 70m > 25m) exceeds stationaryRadius.
    // Raw location must reach motion detection BEFORE LocationFilter and cancel stopPending -> tracking!
    let displacedRejectedFix = LocationFix(
      latitude: 37.3332,
      longitude: -122.0312,
      accuracy: 80.0,
      timestampMs: 10_000,
      elapsedRealtimeMs: 10_000
    )
    let decision = try await runtime.processTrackingFix(displacedRejectedFix)
    if case .reject = decision {
      // Expected rejection by LocationFilter
    } else {
      XCTFail("Expected LocationFilter to reject low-accuracy fix, got \(decision)")
    }
    let phaseAfterDisplaced = await runtime.motionStateSnapshot().phase
    XCTAssertEqual(phaseAfterDisplaced, .tracking)
  }

  @MainActor
  func testRuntimePreservesLocationBeforeMotionChangeAndAndroidWhenInUseGuard() async throws {
    let runtime = TrackingRuntimeCore(platform: .android)
    var delivered: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { delivered.append($0) }
    _ = try await runtime.ready(bridgeId: "b1", config: [:])
    runtime.setMotionEnvironment(MotionEnvironment(authorization: .whenInUse, isForeground: false, motionPermissionGranted: true, nowElapsedMs: 1_000, bootId: "boot-1"))

    _ = try await runtime.start()
    let refused = try await runtime.changePace(isMoving: true)
    XCTAssertFalse(refused.isMoving, "Android background WhenInUse must refuse changePace(true)")

    // Foreground WhenInUse allows changePace(true)
    runtime.setMotionEnvironment(MotionEnvironment(authorization: .whenInUse, isForeground: true, motionPermissionGranted: true, nowElapsedMs: 2_000, bootId: "boot-1"))
    let allowed = try await runtime.changePace(isMoving: true)
    XCTAssertTrue(allowed.isMoving)

    // Runtime useSignificantChangesOnly swap must NOT emit enabledchange
    delivered.removeAll()
    _ = try await runtime.setConfig(["geolocation": .object(["useSignificantChangesOnly": .bool(true)])])
    XCTAssertFalse(delivered.contains { $0.name == "enabledchange" })
    let slcActive = await runtime.motionStateSnapshot().significantChangesActive
    XCTAssertTrue(slcActive)
  }

  @MainActor
  func testReviewRegressionsIsMovingConfigStopOnStationaryOdometerAndModeSwitching() async throws {
    let runtime = TrackingRuntimeCore(platform: .ios)
    var delivered: [TrackingEvent<RuntimePayload>] = []
    runtime.attachBridge(bridgeId: "b1") { delivered.append($0) }
    _ = try await runtime.ready(bridgeId: "b1", config: [
      "isMoving": .bool(true),
      "activity": .object(["stopTimeout": .int(5), "stopOnStationary": .bool(true)]),
    ])

    // 1. ready({ isMoving: true }) + start() starts directly in .starting (moving)
    let started = try await runtime.start()
    XCTAssertTrue(started.isMoving)
    let phaseAfterStart = await runtime.motionStateSnapshot().phase
    XCTAssertEqual(phaseAfterStart, .starting)

    let tid1 = await runtime.motionStateSnapshot().transitionId
    let fix1 = MotionAnchor(latitude: 37.3318, longitude: -122.0312, accuracy: 5.0, timestampMs: 1_000, elapsedRealtimeMs: 1_000)
    _ = try await runtime.submitMotionInput(.transitionFixResult(transitionId: tid1, fix: fix1))

    // 2. stopOnStationary final leg must update odometer AND emit location -> motionchange -> enabledchange(false)
    delivered.removeAll()
    runtime.setMotionEnvironment(MotionEnvironment(authorization: .always, isForeground: true, motionPermissionGranted: true, nowElapsedMs: 2_000, bootId: "boot-1"))
    _ = try await runtime.submitMotionInput(.activityUpdate(MotionActivity(type: .still, confidence: 100, timestampMs: 2_000)))
    let stopToken = await runtime.motionStateSnapshot().stopTimerToken ?? -1
    runtime.setMotionEnvironment(MotionEnvironment(authorization: .always, isForeground: true, motionPermissionGranted: true, nowElapsedMs: 310_000, bootId: "boot-1"))
    _ = try await runtime.submitMotionInput(.stopTimeoutFired(token: stopToken))
    let tidStop = await runtime.motionStateSnapshot().transitionId
    let fix2 = MotionAnchor(latitude: 37.3328, longitude: -122.0312, accuracy: 5.0, timestampMs: 311_000, elapsedRealtimeMs: 311_000)
    _ = try await runtime.submitMotionInput(.transitionFixResult(transitionId: tidStop, fix: fix2))

    let finalOdo = try await runtime.getOdometer()
    XCTAssertGreaterThan(finalOdo, 50.0, "Final-leg stopOnStationary fix must update odometer")
    let names = delivered.map(\.name)
    guard let locIdx = names.firstIndex(of: "location"),
      let mcIdx = names.firstIndex(of: "motionchange"),
      let ecIdx = names.firstIndex(of: "enabledchange")
    else {
      return XCTFail("Expected location, motionchange, enabledchange; got \(names)")
    }
    XCTAssertLessThan(locIdx, mcIdx)
    XCTAssertLessThan(mcIdx, ecIdx)

    // 3. startGeofences() -> start() switches cleanly to location mode without duplicate enabledchange
    delivered.removeAll()
    _ = try await runtime.startGeofences()
    let geoPhase = await runtime.motionStateSnapshot().phase
    XCTAssertEqual(geoPhase, .geofencesOnly)
    delivered.removeAll()
    _ = try await runtime.start()
    let locPhase = await runtime.motionStateSnapshot().phase
    XCTAssertEqual(locPhase, .starting)
    XCTAssertFalse(delivered.contains { $0.name == "enabledchange" })

    // 4. MotionConfig post-init coercion and saturating duration conversion
    var cfg = MotionConfig.defaults(platform: .ios)
    cfg.pausesLocationUpdatesAutomatically = false
    XCTAssertTrue(cfg.effectiveDisableStopDetection)
    XCTAssertFalse(cfg.effectivePreventSuspend)
    cfg.stopTimeoutMinutes = 1e20
    XCTAssertGreaterThan(MotionEvaluators.effectiveStopTimeoutMs(config: cfg), 0)
  }
}
