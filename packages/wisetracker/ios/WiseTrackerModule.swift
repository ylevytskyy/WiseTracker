import ExpoModulesCore
import Foundation

public class WiseTrackerModule: Module {
  private let bridgeId = UUID().uuidString

  public func definition() -> ModuleDefinition {
    Name("WiseTracker")

    Events("status", "location", "gap", "delayed", "error", "nativeEvent")

    // The module is created once per JavaScript runtime; the tracker and runtime outlive it.
    OnCreate {
      let id = self.bridgeId
      let attach = { [weak self] in
        TrackerHost.shared.attach { name, body in self?.sendEvent(name, body) }
        MainActor.assumeIsolated {
          RuntimeHost.shared.attachBridge(bridgeId: id) { [weak self] event in
            self?.sendEvent(
              "nativeEvent",
              [
                "name": event.name,
                "payload": ["value": event.payload.toAny()],
                "watchId": event.watchId ?? NSNull(),
              ])
          }
          RuntimeHost.startLifecycleObservers()
          Task { @MainActor in
            await RuntimeHost.survivalCoordinator.performRestore(entryReason: .appLaunch)
          }
        }
      }
      if Thread.isMainThread { attach() } else { DispatchQueue.main.sync(execute: attach) }
    }

    OnDestroy {
      let id = self.bridgeId
      DispatchQueue.main.async {
        TrackerHost.shared.detach()
        MainActor.assumeIsolated {
          RuntimeHost.shared.detachBridge(bridgeId: id)
        }
      }
    }

    Function("getLibraryVersion") {
      return "\(WiseTrackerCore.libraryVersion())-ios"
    }

    // MARK: - Milestone 1 Runtime & Bridge Contract (v5/v4 surface)

    AsyncFunction("ready") { (config: [String: Any], promise: Promise) in
      let id = self.bridgeId
      let payload = RuntimePayload.fromDictionary(config)
      Task { @MainActor in
        do {
          let state = try await RuntimeHost.shared.ready(bridgeId: id, config: payload)
          promise.resolve(state.toDictionary())
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("setConfig") { (config: [String: Any], promise: Promise) in
      let payload = RuntimePayload.fromDictionary(config)
      Task { @MainActor in
        do {
          let state = try await RuntimeHost.shared.setConfig(payload)
          promise.resolve(state.toDictionary())
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("reset") { (config: [String: Any], promise: Promise) in
      let payload = RuntimePayload.fromDictionary(config)
      Task { @MainActor in
        do {
          let state = try await RuntimeHost.shared.reset(payload)
          promise.resolve(state.toDictionary())
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("getState") { (promise: Promise) in
      Task { @MainActor in
        do {
          let state = try await RuntimeHost.shared.getState()
          promise.resolve(state.toDictionary())
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("start") { (promise: Promise) in
      Task { @MainActor in
        do {
          let state = try await RuntimeHost.shared.start()
          promise.resolve(state.toDictionary())
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("stop") { (promise: Promise) in
      Task { @MainActor in
        do {
          let state = try await RuntimeHost.shared.stop()
          promise.resolve(state.toDictionary())
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("startGeofences") { (promise: Promise) in
      Task { @MainActor in
        do {
          let state = try await RuntimeHost.shared.startGeofences()
          promise.resolve(state.toDictionary())
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("changePace") { (isMoving: Bool, promise: Promise) in
      Task { @MainActor in
        do {
          let state = try await RuntimeHost.shared.changePace(isMoving: isMoving)
          promise.resolve(state.toDictionary())
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("getCurrentPosition") { (options: [String: Any], promise: Promise) in
      let payload = RuntimePayload.fromDictionary(options)
      Task { @MainActor in
        do {
          let location = try await RuntimeHost.shared.getCurrentPosition(options: payload)
          promise.resolve(location.toAny())
        } catch let code as LocationErrorCode {
          promise.reject(String(code.rawValue), "Location error \(code.rawValue)")
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("watchPosition") { (watchId: String, options: [String: Any], promise: Promise) in
      guard !watchId.isEmpty else {
        promise.reject(TrackerError("INVALID_ARGUMENT"))
        return
      }
      let id = self.bridgeId
      let payload = RuntimePayload.fromDictionary(options)
      Task { @MainActor in
        do {
          try await RuntimeHost.shared.watchPosition(
            bridgeId: id, watchId: watchId, options: payload)
          promise.resolve(nil)
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("stopWatchPosition") { (watchId: String, promise: Promise) in
      guard !watchId.isEmpty else {
        promise.reject(TrackerError("INVALID_ARGUMENT"))
        return
      }
      Task { @MainActor in
        do {
          let removed = try await RuntimeHost.shared.stopWatchPosition(watchId: watchId)
          promise.resolve(removed)
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("getOdometer") { (promise: Promise) in
      Task { @MainActor in
        do {
          let total = try await RuntimeHost.shared.getOdometer()
          promise.resolve(total)
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("setOdometer") { (value: Double, promise: Promise) in
      guard value.isFinite, value >= 0.0 else {
        promise.reject(TrackerError("INVALID_ARGUMENT"))
        return
      }
      Task { @MainActor in
        do {
          let location = try await RuntimeHost.shared.setOdometer(value)
          promise.resolve(location.toAny())
        } catch let code as LocationErrorCode {
          promise.reject(String(code.rawValue), "Location error \(code.rawValue)")
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("resetOdometer") { (promise: Promise) in
      Task { @MainActor in
        do {
          let location = try await RuntimeHost.shared.resetOdometer()
          promise.resolve(location.toAny())
        } catch let code as LocationErrorCode {
          promise.reject(String(code.rawValue), "Location error \(code.rawValue)")
        } catch {
          promise.reject(error)
        }
      }
    }.runOnQueue(.main)

    AsyncFunction("sync") { (promise: Promise) in
      guard let host = SyncRuntime.host else {
        promise.reject(SyncFailedError(status: 0))
        return
      }
      host.sync { result in SyncBridgeResult.settle(result, promise) }
    }

    // Public in every build (the RPC command destroyLocations runs the same deletion). Resolves the deleted row count.
    AsyncFunction("destroyLocations") { (promise: Promise) in
      guard let db = NativeStores.trackingDb else {
        promise.reject("UNKNOWN", "The location queue is not available")
        return
      }
      do {
        promise.resolve(try db.destroyLocations())
      } catch {
        promise.reject("UNKNOWN", "destroyLocations failed")
      }
    }

    // MARK: - Geofences (slice 10.1b)
    // No `.runOnQueue(.main)`: the database work stays off the main thread. The service's `changed` callback is a
    // no-op in 10.1b; slice 10.1c wires it to the geofence coordinator.

    AsyncFunction("addGeofence") { (geofence: [String: Any], promise: Promise) in
      let input = RuntimePayload.fromDictionary(geofence)
      settleGeofence(promise) { service in
        try await service.add(input)
        return true
      }
    }

    AsyncFunction("addGeofences") { (geofences: [[String: Any]], promise: Promise) in
      let inputs = geofences.map { RuntimePayload.fromDictionary($0) }
      settleGeofence(promise) { service in
        try await service.addAll(inputs)
        return true
      }
    }

    AsyncFunction("removeGeofence") { (identifier: String, promise: Promise) in
      settleGeofence(promise) { service in
        try await service.remove(identifier)
        return true
      }
    }

    AsyncFunction("removeGeofences") { (identifiers: [String], promise: Promise) in
      settleGeofence(promise) { service in
        try await service.removeMany(identifiers)
        return true
      }
    }

    AsyncFunction("removeAllGeofences") { (promise: Promise) in
      settleGeofence(promise) { service in
        try await service.removeMany(nil)
        return true
      }
    }

    AsyncFunction("getGeofences") { (promise: Promise) in
      settleGeofence(promise) { service in
        try await service.list().map { GeofencePayload.of($0).mapValues { $0.toAny() } }
      }
    }

    AsyncFunction("getGeofence") { (identifier: String, promise: Promise) in
      settleGeofence(promise) { service in
        GeofencePayload.of(try await service.get(identifier)).mapValues { $0.toAny() }
      }
    }

    AsyncFunction("geofenceExists") { (identifier: String, promise: Promise) in
      settleGeofence(promise) { service in try await service.exists(identifier) }
    }

    // Debug builds only: scripts/http-matrix.sh fills and reads the upload queue with this.
    AsyncFunction("debugQueue") { (op: String, count: Int, fire: Bool) -> [String: Any] in
      try DebugQueue.run(op: op, count: count, fire: fire)
    }

    // Debug builds only: scripts/geofence-matrix.sh injects a transition or a fix placed relative to a stored geofence
    // (counts only come back, never a coordinate).
    AsyncFunction("debugGeofence") {
      (op: String, identifier: String, action: String, distance: Double, accuracy: Double, promise: Promise) in
      guard DebugGeofence.available, let runtime = GeofenceRuntime.host, let db = NativeStores.trackingDb,
        let service = NativeStores.geofenceService
      else {
        promise.reject("UNKNOWN", "debugGeofence is not available")
        return
      }
      Task {
        let stored = try? await service.get(identifier)
        do {
          try DebugGeofenceInjection.run(
            available: DebugGeofence.available, op: op, action: action, distanceM: distance, accuracyM: accuracy,
            geofence: stored, target: DebugGeofence.Target(runtime: runtime, db: db),
            nowMs: Int64(Date().timeIntervalSince1970 * 1000.0), monotonicMs: MonotonicClock().nowMs(),
            done: { promise.resolve($0) })
        } catch {
          promise.reject("UNKNOWN", "debugGeofence failed")
        }
      }
    }

    // MARK: - Existing journey API (preserved during migration)

    AsyncFunction("requestAccess") { (level: String, promise: Promise) in
      guard level == "whileUsing" || level == "always" else { throw TrackerError("INVALID_ARGUMENT") }
      TrackerHost.shared.requestAccess(always: level == "always") { promise.resolve($0) }
    }.runOnQueue(.main)

    AsyncFunction("startJourney") { (options: [String: Any]) -> [String: Any] in
      guard let id = options["id"] as? String, let owner = options["owner"] as? String,
        let limit = (options["timeLimitMs"] as? NSNumber)?.int64Value
      else { throw TrackerError("INVALID_ARGUMENT") }
      return try TrackerHost.shared.start(id: id, owner: owner, timeLimitMs: limit)
    }.runOnQueue(.main)

    AsyncFunction("endJourney") { (id: String) -> [String: Any] in
      try TrackerHost.shared.end(id: id)
    }.runOnQueue(.main)

    AsyncFunction("resumeJourney") { (id: String) -> [String: Any] in
      try TrackerHost.shared.resume(id: id)
    }.runOnQueue(.main)

    AsyncFunction("getStatus") { () -> [String: Any]? in
      TrackerHost.shared.status()
    }.runOnQueue(.main)

    AsyncFunction("getLocations") { (options: [String: Any]) -> [[String: Any]] in
      guard let journeyId = options["journeyId"] as? String, let owner = options["owner"] as? String
      else { throw TrackerError("INVALID_ARGUMENT") }
      return try TrackerHost.shared.locations(owner: owner, journeyId: journeyId)
    }.runOnQueue(.main)
  }
}

/// Runs one geofence operation and settles the promise: a `GeofenceError` rejects with its code and message, any
/// other failure with `UNKNOWN` (no detail, so no identifier can leak into a JS error).
private func settleGeofence(_ promise: Promise, _ body: @escaping @Sendable (GeofenceService) async throws -> Any?) {
  guard let service = NativeStores.geofenceService else {
    promise.reject("UNKNOWN", "geofence store unavailable")
    return
  }
  Task {
    do {
      promise.resolve(try await body(service))
    } catch let error as GeofenceError {
      promise.reject(error.code.rawValue, error.message)
    } catch {
      promise.reject("UNKNOWN", "geofence operation failed")
    }
  }
}
