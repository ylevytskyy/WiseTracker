import ExpoModulesCore
import UIKit

/// Early-launch AppDelegate subscriber (Milestone 6, Slice 6.1).
/// Registers `BGTaskScheduler` (`BGAppRefreshTask`), creates `CLLocationManager`s + delegates
/// on the main thread before `didFinishLaunching` returns, subscribes to UIScene-safe
/// `UIApplication` lifecycle notifications (never touching `UIWindow`), and restores native
/// tracking immediately without waiting for JS.
public final class WiseTrackerAppDelegateSubscriber: ExpoAppDelegateSubscriber {
  public func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
  ) -> Bool {
    MainActor.assumeIsolated {
      RuntimeHost.startLifecycleObservers()
      _ = RuntimeHost.survivalCoordinator.didFinishLaunching(
        isBackground: application.applicationState == .background,
        launchedByLocationKey: launchOptions?[.location] != nil
      )
    }
    return true
  }
}
