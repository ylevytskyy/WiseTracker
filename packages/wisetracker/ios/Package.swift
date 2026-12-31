// swift-tools-version:5.9
import PackageDescription

let package = Package(
  name: "WiseTrackerCore",
  platforms: [.iOS("16.4"), .macOS("13.0")],
  products: [
    .library(name: "WiseTrackerCore", targets: ["WiseTrackerCore"])
  ],
  targets: [
    .target(name: "WiseTrackerCore", path: "Core"),
    .testTarget(
      name: "WiseTrackerCoreTests", dependencies: ["WiseTrackerCore"], path: "CoreTests"),
  ]
)
