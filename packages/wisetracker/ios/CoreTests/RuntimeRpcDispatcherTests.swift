import XCTest

@testable import WiseTrackerCore

private struct Disk: Error {}

private final class Counter: @unchecked Sendable {
  private let lock = NSLock()
  private var _value = 0
  var value: Int { lock.withLock { _value } }
  func increment() { lock.withLock { _value += 1 } }
}

private final class Lines: DiagSink, @unchecked Sendable {
  private let lock = NSLock()
  private var _lines: [String] = []
  var lines: [String] { lock.withLock { _lines } }
  func log(_ line: String) { lock.withLock { _lines.append(line) } }
}

@MainActor
final class RuntimeRpcDispatcherTests: XCTestCase {
  private func readyRuntime() async throws -> TrackingRuntimeCore {
    let runtime = TrackingRuntimeCore()
    runtime.attachBridge(bridgeId: "b1") { _ in }
    _ = try await runtime.ready(bridgeId: "b1", config: [:])
    return runtime
  }

  private func dispatcher(_ runtime: TrackingRuntimeCore, store: FakeWriteStore = FakeWriteStore()) -> RuntimeRpcDispatcher {
    RuntimeRpcDispatcher(
      runtime: { runtime }, destroyLocations: {}, geofences: GeofenceService(store: store, changed: { _ in }))
  }

  private func geofenceInput(_ identifier: String) -> [String: RuntimePayload] {
    ["identifier": .string(identifier), "latitude": .double(1), "longitude": .double(2), "radius": .double(50)]
  }

  func testSetConfigFromAResponseBodyCommitsTheConfig() async throws {
    let runtime = try await readyRuntime()
    let commands = RpcParser.parse(#"{"background_geolocation":[["setConfig",{"distanceFilter":37}]]}"#).commands
    XCTAssertEqual(commands.count, 1)
    let outcome = try await dispatcher(runtime).execute(commands[0])
    XCTAssertEqual(outcome, .done)
    let value = try await runtime.getState().config["distanceFilter"]
    XCTAssertTrue(value == .int(37) || value == .double(37), "distanceFilter is \(String(describing: value))")
  }

  func testStartTurnsTrackingOn() async throws {
    let runtime = try await readyRuntime()
    let outcome = try await dispatcher(runtime).execute(.start)
    XCTAssertEqual(outcome, .done)
    let after = try await runtime.getState()
    XCTAssertTrue(after.enabled)
    XCTAssertEqual(after.trackingMode, "location")
  }

  func testStopTurnsTrackingOff() async throws {
    let runtime = try await readyRuntime()
    _ = try await runtime.start()
    let outcome = try await dispatcher(runtime).execute(.stop)
    XCTAssertEqual(outcome, .done)
    let enabled = try await runtime.getState().enabled
    XCTAssertFalse(enabled)
  }

  func testStartGeofencesSwitchesToGeofenceMode() async throws {
    let runtime = try await readyRuntime()
    let outcome = try await dispatcher(runtime).execute(.startGeofences)
    XCTAssertEqual(outcome, .done)
    let mode = try await runtime.getState().trackingMode
    XCTAssertEqual(mode, "geofences")
  }

  func testChangePaceSetsIsMoving() async throws {
    let runtime = try await readyRuntime()
    _ = try await runtime.start()
    let outcome = try await dispatcher(runtime).execute(.changePace(isMoving: true))
    XCTAssertEqual(outcome, .done)
    let moving = try await runtime.getState().isMoving
    XCTAssertTrue(moving)
  }

  func testChangePaceFalseMakesAMovingRuntimeStationary() async throws {
    let runtime = try await readyRuntime()
    _ = try await runtime.start()
    _ = try await runtime.changePace(isMoving: true)
    let outcome = try await dispatcher(runtime).execute(.changePace(isMoving: false))
    XCTAssertEqual(outcome, .done)
    let moving = try await runtime.getState().isMoving
    XCTAssertFalse(moving)
  }

  func testSetOdometerSetsTheOdometerWhileTrackingIsOff() async throws {
    let runtime = try await readyRuntime()
    let outcome = try await dispatcher(runtime).execute(.setOdometer(1234.5))
    XCTAssertEqual(outcome, .done)
    let odometer = try await runtime.getState().odometer
    XCTAssertEqual(odometer, 1234.5)
  }

  func testResetOdometerSetsTheOdometerToZero() async throws {
    let runtime = try await readyRuntime()
    _ = try await runtime.setOdometer(50)
    let outcome = try await dispatcher(runtime).execute(.resetOdometer)
    XCTAssertEqual(outcome, .done)
    let odometer = try await runtime.getState().odometer
    XCTAssertEqual(odometer, 0)
  }

  func testDestroyLocationsCallsTheDatabaseDeleteOnce() async throws {
    let runtime = try await readyRuntime()
    let calls = Counter()
    let outcome = try await RuntimeRpcDispatcher(
      runtime: { runtime }, destroyLocations: { calls.increment() },
      geofences: GeofenceService(store: FakeWriteStore(), changed: { _ in })
    ).execute(.destroyLocations)
    XCTAssertEqual(outcome, .done)
    XCTAssertEqual(calls.value, 1)
  }

  func testAFailingDestroyLocationsThrows() async throws {
    let runtime = try await readyRuntime()
    let subject = RuntimeRpcDispatcher(
      runtime: { runtime }, destroyLocations: { throw Disk() },
      geofences: GeofenceService(store: FakeWriteStore(), changed: { _ in }))
    do {
      _ = try await subject.execute(.destroyLocations)
      XCTFail("expected a throw")
    } catch is Disk {}
  }

  func testARejectedRuntimeOperationThrows() async throws {
    let runtime = try await readyRuntime()
    do {
      _ = try await dispatcher(runtime).execute(.setOdometer(-1))
      XCTFail("expected a throw")
    } catch {}
  }

  func testTheFourLaterMilestoneCommandsAreUnsupported() async throws {
    let runtime = try await readyRuntime()
    let calls = Counter()
    let store = FakeWriteStore()
    let subject = RuntimeRpcDispatcher(
      runtime: { runtime }, destroyLocations: { calls.increment() },
      geofences: GeofenceService(store: store, changed: { _ in }))
    let later: [RpcCommand] = [.startSchedule, .stopSchedule, .uploadLog("https://example.com/log"), .destroyLog]
    for command in later {
      let outcome = try await subject.execute(command)
      XCTAssertEqual(outcome, .unsupported, command.name)
    }
    XCTAssertEqual(calls.value, 0)
    XCTAssertEqual(store.events, [])
  }

  func testAddGeofenceStoresItAndIsDone() async throws {
    let store = FakeWriteStore()
    let outcome = try await dispatcher(try await readyRuntime(), store: store).execute(.addGeofence(geofenceInput("a")))
    XCTAssertEqual(outcome, .done)
    XCTAssertEqual(store.identifiers, ["a"])
  }

  func testAddGeofenceWithAnInvalidInputThrowsTheGeofenceError() async throws {
    let store = FakeWriteStore()
    do {
      _ = try await dispatcher(try await readyRuntime(), store: store).execute(.addGeofence(["identifier": .string("a")]))
      XCTFail("expected a throw")
    } catch let e as GeofenceError {
      XCTAssertEqual(e.code, .invalidArgument)
    }
    XCTAssertEqual(store.identifiers, [])
  }

  func testAddGeofencesStoresTheBatchAndRejectsAWholeBadBatch() async throws {
    let store = FakeWriteStore()
    let subject = dispatcher(try await readyRuntime(), store: store)
    let outcome = try await subject.execute(.addGeofences([geofenceInput("a"), geofenceInput("b")]))
    XCTAssertEqual(outcome, .done)
    XCTAssertEqual(store.identifiers, ["a", "b"])
    do {
      _ = try await subject.execute(.addGeofences([geofenceInput("c"), ["identifier": .string("d")]]))
      XCTFail("expected a throw")
    } catch let e as GeofenceError {
      XCTAssertTrue(e.message.hasPrefix("geofences[1]."), e.message)
    }
    XCTAssertEqual(store.identifiers, ["a", "b"])
  }

  func testRemoveGeofenceDeletesItAndAnUnknownOneThrowsNotFound() async throws {
    let store = FakeWriteStore()
    store.seed("a")
    let subject = dispatcher(try await readyRuntime(), store: store)
    let outcome = try await subject.execute(.removeGeofence("a"))
    XCTAssertEqual(outcome, .done)
    XCTAssertEqual(store.identifiers, [])
    do {
      _ = try await subject.execute(.removeGeofence("a"))
      XCTFail("expected a throw")
    } catch let e as GeofenceError {
      XCTAssertEqual(e.code, .notFound)
    }
  }

  func testRemoveGeofencesWithNilRemovesAllAndAnEmptyListRemovesNone() async throws {
    let store = FakeWriteStore()
    store.seed("a")
    store.seed("b")
    let subject = dispatcher(try await readyRuntime(), store: store)
    var outcome = try await subject.execute(.removeGeofences([]))
    XCTAssertEqual(outcome, .done)
    XCTAssertEqual(store.identifiers, ["a", "b"])
    outcome = try await subject.execute(.removeGeofences(nil))
    XCTAssertEqual(outcome, .done)
    XCTAssertEqual(store.identifiers, [])
  }

  func testRemoveGeofencesWithAListRemovesThoseAndReportsMissingOnes() async throws {
    let store = FakeWriteStore()
    store.seed("a")
    store.seed("b")
    let subject = dispatcher(try await readyRuntime(), store: store)
    do {
      _ = try await subject.execute(.removeGeofences(["a", "zz"]))
      XCTFail("expected a throw")
    } catch let e as GeofenceError {
      XCTAssertEqual(e.message, "deleted 1 of 2 geofences")
    }
    XCTAssertEqual(store.identifiers, ["b"])
  }

  func testAServiceWiredToTheRuntimeRunsInvalidBeforeStopEndToEnd() async throws {
    let runtime = try await readyRuntime()
    _ = try await runtime.start()
    let lines = Lines()
    let service = RpcService(dispatcher: dispatcher(runtime), diag: lines)
    service.responseBody(status: 401, body: #"{"background_geolocation":[["bogus"],["setConfig","x"],["stop"]]}"#)
    await service.drain()
    let enabled = try await runtime.getState().enabled
    XCTAssertFalse(enabled)
    XCTAssertEqual(lines.lines, ["RPC invalid: #0", "RPC invalid: #1 setConfig"])
  }
}
