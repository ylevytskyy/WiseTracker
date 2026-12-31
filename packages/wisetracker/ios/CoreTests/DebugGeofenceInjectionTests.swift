import XCTest

@testable import WiseTrackerCore

private final class RecordingTarget: DebugGeofenceTarget, @unchecked Sendable {
  private let lock = NSLock()
  private var _transitions: [GeofenceNativeTransition] = []
  private var _fixes: [GeofenceFix] = []
  var pending = 0
  var transitions: [GeofenceNativeTransition] { lock.withLock { _transitions } }
  var fixes: [GeofenceFix] { lock.withLock { _fixes } }

  func transition(_ t: GeofenceNativeTransition, done: @escaping @Sendable () -> Void) {
    lock.withLock { _transitions.append(t) }
    done()
  }

  func fix(_ fix: GeofenceFix) { lock.withLock { _fixes.append(fix) } }
  func pendingCount() -> Int { pending }
}

private final class Box: @unchecked Sendable { var value: [String: Int]? }

final class DebugGeofenceInjectionTests: XCTestCase {
  private let geofence = sg(7, lat: -20.0, lon: -30.0, radius: 100)

  private func run(
    _ target: RecordingTarget, available: Bool = true, op: String = "transition", action: String = "EXIT", distance: Double = 110,
    accuracy: Double = 200, stored: StoredGeofence? = nil, useNil: Bool = false
  ) throws -> [String: Int]? {
    let box = Box()
    try DebugGeofenceInjection.run(
      available: available, op: op, action: action, distanceM: distance, accuracyM: accuracy, geofence: useNil ? nil : (stored ?? geofence),
      target: target, nowMs: 1_000_000, monotonicMs: 5_000, done: { box.value = $0 })
    return box.value
  }

  func testAReleaseBuildRejectsAndTouchesNothing() {
    let target = RecordingTarget()
    XCTAssertThrowsError(try run(target, available: false))
    XCTAssertThrowsError(try run(target, available: false, op: "fix"))
    XCTAssertTrue(target.transitions.isEmpty && target.fixes.isEmpty)
  }

  func testATransitionCarriesTheRowRequestIdTheActionAndAFixAtTheAskedDistanceAndAccuracy() throws {
    let target = RecordingTarget()
    target.pending = 1
    let result = try run(target)
    let t = try XCTUnwrap(target.transitions.first)
    XCTAssertEqual(t.requestIds, [GeofenceRequestId.of(7)])
    XCTAssertEqual(t.action, .EXIT)
    let fix = try XCTUnwrap(t.fix)
    XCTAssertEqual(fix.accuracy, 200)
    XCTAssertEqual(fix.timeMs, 1_000_000)
    XCTAssertEqual(GeoMath.haversineMeters(-20.0, -30.0, fix.lat, fix.lon), 110, accuracy: 0.01)
    XCTAssertEqual(result, ["ok": 1, "pending": 1])
  }

  func testAFixIsFedToTheRuntimeThenAnEmptyTransitionSettlesAfterIt() throws {
    let target = RecordingTarget()
    let result = try run(target, op: "fix", action: "", distance: 0, accuracy: 10)
    let fix = try XCTUnwrap(target.fixes.first)
    XCTAssertEqual(fix.monotonicMs, 5_000)
    XCTAssertEqual(fix.timeMs, 1_000_000)
    XCTAssertEqual(GeoMath.haversineMeters(-20.0, -30.0, fix.lat, fix.lon), 0, accuracy: 0.01)
    XCTAssertEqual(target.transitions.first?.requestIds, [])
    XCTAssertEqual(result, ["ok": 1, "pending": 0])
  }

  func testBadInputIsRejected() {
    let target = RecordingTarget()
    XCTAssertThrowsError(try run(target, op: "nope"))
    XCTAssertThrowsError(try run(target, action: "ENTER_SILENT"))
    XCTAssertThrowsError(try run(target, action: "jump"))
    XCTAssertThrowsError(try run(target, accuracy: 0))
    XCTAssertThrowsError(try run(target, distance: .nan))
    XCTAssertThrowsError(try run(target, useNil: true))
    XCTAssertTrue(target.transitions.isEmpty && target.fixes.isEmpty)
  }
}
