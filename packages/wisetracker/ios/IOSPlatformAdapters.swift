import BackgroundTasks
import CoreMotion
import Foundation
import UIKit

/// `CMMotionActivityManager` adapter for `IOSMotionActivityPort` (Slice 6.2).
@MainActor
public final class IOSMotionActivityAdapter: IOSMotionActivityPort {
  private let manager = CMMotionActivityManager()
  private let queue: OperationQueue = {
    let q = OperationQueue()
    q.name = "wisetracker.motion.activity"
    q.maxConcurrentOperationCount = 1
    return q
  }()
  private var isRunning = false

  public init() {}

  public var isAuthorized: Bool {
    guard CMMotionActivityManager.isActivityAvailable() else { return false }
    return CMMotionActivityManager.authorizationStatus() == .authorized
  }

  public func startUpdates(_ handler: @escaping @MainActor (MotionActivity) -> Void) {
    guard CMMotionActivityManager.isActivityAvailable(), !isRunning else { return }
    let status = CMMotionActivityManager.authorizationStatus()
    guard status == .authorized || status == .notDetermined else { return }
    isRunning = true
    manager.startActivityUpdates(to: queue) { activity in
      guard let activity else { return }
      let mapped = Self.map(activity)
      Task { @MainActor in
        handler(mapped)
      }
    }
  }

  public func stopUpdates() {
    guard isRunning else { return }
    isRunning = false
    manager.stopActivityUpdates()
  }

  public nonisolated static func map(_ activity: CMMotionActivity) -> MotionActivity {
    let type: MotionActivityType
    if activity.automotive {
      type = .inVehicle
    } else if activity.cycling {
      type = .onBicycle
    } else if activity.running {
      type = .running
    } else if activity.walking {
      type = .walking
    } else if activity.stationary {
      type = .still
    } else {
      type = .unknown
    }

    let confidence: Int
    switch activity.confidence {
    case .high: confidence = 100
    case .medium: confidence = 75
    case .low: confidence = 25
    @unknown default: confidence = 0
    }

    let tsMs = Int64(activity.startDate.timeIntervalSince1970 * 1000.0)
    return MotionActivity(type: type, confidence: confidence, timestampMs: tsMs)
  }
}

/// UIKit background task adapter for `IOSBackgroundTaskPort` (Slices 6.1 & 6.3).
@MainActor
public final class UIKitBackgroundTaskAdapter: IOSBackgroundTaskPort {
  private var tasksById: [Int: UIBackgroundTaskIdentifier] = [:]
  private var nextId = 1

  public init() {}

  public var backgroundTimeRemaining: Double {
    UIApplication.shared.backgroundTimeRemaining
  }

  public func beginTask(name: String, expirationHandler: @escaping @MainActor () -> Void) -> Int? {
    let id = nextId
    nextId += 1
    var uiId: UIBackgroundTaskIdentifier = .invalid
    uiId = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self] in
      // End the OS background task synchronously inside UIKit's expiration callback so the OS
      // never terminates the process before the MainActor Task runs.
      if uiId != .invalid {
        let toEnd = uiId
        uiId = .invalid
        UIApplication.shared.endBackgroundTask(toEnd)
      }
      Task { @MainActor in
        self?.tasksById.removeValue(forKey: id)
        expirationHandler()
      }
    }
    guard uiId != .invalid else { return nil }
    tasksById[id] = uiId
    return id
  }

  public func endTask(_ taskId: Int) {
    guard let uiId = tasksById.removeValue(forKey: taskId), uiId != .invalid else { return }
    UIApplication.shared.endBackgroundTask(uiId)
  }
}

/// Wrapper around `BGAppRefreshTask` implementing `BackgroundFetchTaskHandle` (Slice 6.3).
public final class BGAppRefreshTaskHandle: BackgroundFetchTaskHandle, @unchecked Sendable {
  private let task: BGAppRefreshTask

  public init(_ task: BGAppRefreshTask) {
    self.task = task
  }

  public func setTaskCompleted(success: Bool) {
    task.setTaskCompleted(success: success)
  }

  public func setExpirationHandler(_ handler: (@Sendable () -> Void)?) {
    task.expirationHandler = handler
  }
}

/// `BGTaskScheduler` adapter for `IOSBackgroundFetchPort` (Slices 6.1 & 6.3).
@MainActor
public final class IOSBackgroundFetchAdapter: IOSBackgroundFetchPort {
  public let taskIdentifier: String

  public init(taskIdentifier: String? = nil) {
    if let explicit = taskIdentifier, !explicit.isEmpty {
      self.taskIdentifier = explicit
    } else if let ids = Bundle.main.object(forInfoDictionaryKey: "BGTaskSchedulerPermittedIdentifiers")
      as? [String],
      let first = ids.first(where: { $0.contains("wisetracker") })
    {
      self.taskIdentifier = first
    } else {
      let bundleId = Bundle.main.bundleIdentifier ?? "test.invalid.wisetracker"
      self.taskIdentifier = "\(bundleId).fetch"
    }
  }

  @discardableResult
  public func registerHandler(_ handler: @escaping @MainActor (BackgroundFetchTaskHandle) -> Void) -> Bool {
    BGTaskScheduler.shared.register(forTaskWithIdentifier: taskIdentifier, using: nil) { task in
      guard let refresh = task as? BGAppRefreshTask else {
        task.setTaskCompleted(success: false)
        return
      }
      let handle = BGAppRefreshTaskHandle(refresh)
      Task { @MainActor in
        handler(handle)
      }
    }
  }

  public func scheduleNext(earliestBeginDate: Date?) {
    let request = BGAppRefreshTaskRequest(identifier: taskIdentifier)
    request.earliestBeginDate = earliestBeginDate ?? Date(timeIntervalSinceNow: 15 * 60)
    try? BGTaskScheduler.shared.submit(request)
  }
}

/// UIKit application state adapter (UIScene-safe, never accesses `UIWindow`).
@MainActor
public final class UIKitAppStateAdapter: IOSAppStatePort {
  public init() {}

  public var isBackground: Bool {
    UIApplication.shared.applicationState == .background
  }

  public var isProtectedDataAvailable: Bool {
    UIApplication.shared.isProtectedDataAvailable
  }
}

/// Persists last handled boot ID in `UserDefaults`.
public final class UserDefaultsBootStore: IOSBootStorePort, @unchecked Sendable {
  private let defaults: UserDefaults
  private let key: String

  public init(defaults: UserDefaults = .standard, key: String = "wisetracker.ios.savedBootId") {
    self.defaults = defaults
    self.key = key
  }

  public func loadSavedBootId() -> String? {
    defaults.string(forKey: key)
  }

  public func saveBootId(_ bootId: String) {
    defaults.set(bootId, forKey: key)
  }
}

/// Subscribes to `UIApplication` lifecycle notifications (UIScene-safe, never requires a `UIWindow`).
@MainActor
public final class IOSNotificationLifecycleObserver {
  private let center: NotificationCenter
  private var tokens: [NSObjectProtocol] = []

  public init(center: NotificationCenter = .default) {
    self.center = center
  }

  public func start(coordinator: IOSSurvivalCoordinator) {
    guard tokens.isEmpty else { return }

    tokens.append(
      center.addObserver(
        forName: UIApplication.didEnterBackgroundNotification,
        object: nil,
        queue: .main
      ) { _ in
        Task { @MainActor in
          coordinator.didEnterBackground()
        }
      }
    )

    tokens.append(
      center.addObserver(
        forName: UIApplication.willEnterForegroundNotification,
        object: nil,
        queue: .main
      ) { _ in
        Task { @MainActor in
          coordinator.willEnterForeground()
        }
      }
    )

    tokens.append(
      center.addObserver(
        forName: UIApplication.didBecomeActiveNotification,
        object: nil,
        queue: .main
      ) { _ in
        Task { @MainActor in
          coordinator.didBecomeActive()
        }
      }
    )

    tokens.append(
      center.addObserver(
        forName: UIApplication.willTerminateNotification,
        object: nil,
        queue: .main
      ) { _ in
        MainActor.assumeIsolated {
          coordinator.willTerminate()
        }
      }
    )

    tokens.append(
      center.addObserver(
        forName: UIApplication.protectedDataDidBecomeAvailableNotification,
        object: nil,
        queue: .main
      ) { _ in
        Task { @MainActor in
          coordinator.protectedDataDidBecomeAvailable()
        }
      }
    )
  }

  public func stop() {
    for token in tokens {
      center.removeObserver(token)
    }
    tokens.removeAll()
  }
}
