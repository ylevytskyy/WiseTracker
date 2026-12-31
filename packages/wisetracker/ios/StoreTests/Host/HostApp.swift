import SwiftUI

// Empty app that only hosts the test bundle (the Keychain needs an app host).
@main
struct StoreHostApp: App {
  var body: some Scene { WindowGroup { Text("store tests") } }
}
