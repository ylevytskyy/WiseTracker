import CryptoKit
import Foundation
import Security
import XCTest

@MainActor
final class EncryptedConfigStoreTests: XCTestCase {
  private var dir: URL!
  private var service: String!

  override func setUpWithError() throws {
    dir = FileManager.default.temporaryDirectory.appendingPathComponent("wt-cfg-\(UUID().uuidString)", isDirectory: true)
    service = "wisetracker.config.test.\(UUID().uuidString)"
  }

  override func tearDownWithError() throws {
    let store = EncryptedConfigStore(directory: dir, service: service)
    store.destroyKey()
    try? FileManager.default.removeItem(at: dir)
  }

  func testEncryptedConfigRoundTripUsesAfterFirstUnlockKeychainAndHidesPlaintextOnDisk() throws {
    let store = EncryptedConfigStore(directory: dir, service: service)
    let config = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: [
        "http": .object(["url": .string("https://secret-endpoint.invalid/upload")]),
        "authorization": .object(["accessToken": .string("tok-super-secret-value")]),
        "persistence": .object(["maxRecordsToPersist": .int(123)]),
      ],
      reset: true,
      platform: .ios
    ).current

    try store.saveConfig(config)
    try store.saveRuntimeFlags(RuntimeFlags(enabled: true, isMoving: true, trackingMode: "location"))

    let attrs = try store.keychainAttributes()
    XCTAssertEqual(attrs.accessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String)
    XCTAssertFalse(attrs.synchronizable)

    let rawBytes = try Data(contentsOf: store.configURL)
    let rawText = String(decoding: rawBytes, as: UTF8.self)
    XCTAssertFalse(rawText.contains("secret-endpoint.invalid"))
    XCTAssertFalse(rawText.contains("tok-super-secret-value"))

    guard case .loaded(let loaded) = store.loadConfig() else {
      return XCTFail("expected loaded config")
    }
    XCTAssertEqual(loaded, config)
    XCTAssertEqual(store.loadRuntimeFlags(), RuntimeFlags(enabled: true, isMoving: true, trackingMode: "location"))
  }

  func testTamperedOrLockedConfigReturnsUnreadableWithoutDestroyingFileAndRuntimeFallsBackSafely() async throws {
    let store = EncryptedConfigStore(directory: dir, service: service)
    let config = ConfigNormalizer.commit(
      current: ConfigNormalizer.defaults(platform: .ios),
      incoming: ["geolocation": .object(["distanceFilter": .int(77)])],
      reset: true,
      platform: .ios
    ).current
    try store.saveConfig(config)
    try store.saveRuntimeFlags(RuntimeFlags(enabled: true, isMoving: true, trackingMode: "location"))

    // Tamper with ciphertext
    var tampered = try Data(contentsOf: store.configURL)
    tampered[tampered.count - 1] ^= 0xFF
    try tampered.write(to: store.configURL, options: .atomic)

    if case .unreadable = store.loadConfig() {
      // expected
    } else {
      XCTFail("expected .unreadable for tampered ciphertext")
    }

    // Plaintext runtime flags are still readable
    XCTAssertEqual(store.loadRuntimeFlags()?.enabled, true)

    // Runtime restore falls back safely: stopped, defaults, isFirstBoot = true, file untouched
    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store)
    let restored = try await runtime.restore(.appLaunch)
    XCTAssertFalse(restored.enabled)
    XCTAssertFalse(restored.isMoving)
    XCTAssertTrue(restored.isFirstBoot)
    XCTAssertEqual(try Data(contentsOf: store.configURL), tampered)

    // Next ready() recovers cleanly
    runtime.attachBridge(bridgeId: "b1") { _ in }
    let recovered = try await runtime.ready(
      bridgeId: "b1",
      config: ["geolocation": .object(["distanceFilter": .int(42)])])
    XCTAssertFalse(recovered.isFirstBoot)
    XCTAssertEqual(recovered.normalizedConfig.value(at: "geolocation.distanceFilter"), .int(42))
  }

  func testMissingKeychainKeyWhileConfigFileExistsReturnsUnreadableWithoutTouchingFile() throws {
    let store = EncryptedConfigStore(directory: dir, service: service)
    let config = ConfigNormalizer.defaults(platform: .ios)
    try store.saveConfig(config)
    let originalBytes = try Data(contentsOf: store.configURL)

    store.destroyKey()
    if case .unreadable = store.loadConfig() {
      // expected
    } else {
      XCTFail("expected .unreadable when keychain key is missing")
    }
    XCTAssertEqual(try Data(contentsOf: store.configURL), originalBytes)
  }

  func testRuntimeAuthorizationCompareAndSwapIsSavedEncryptedAndKeepsAnAppChange() async throws {
    let store = EncryptedConfigStore(directory: dir, service: service)
    let runtime = TrackingRuntimeCore(platform: .ios, configStore: store)
    _ = try await runtime.setConfig([
      "authorization": .object(["accessToken": .string("AT-secret-one"), "refreshToken": .string("RT-secret-one")])
    ])

    let wrote = try await runtime.compareAndSwapAuthorization(
      expectedAccess: "AT-secret-one", expectedRefresh: "RT-secret-one", access: "AT-secret-two",
      refresh: "RT-secret-two", expires: 1_900_000_000)
    XCTAssertTrue(wrote)
    let rawText = String(decoding: try Data(contentsOf: store.configURL), as: UTF8.self)
    XCTAssertFalse(rawText.contains("AT-secret-two"))
    guard case .loaded(let loaded) = EncryptedConfigStore(directory: dir, service: service).loadConfig() else {
      return XCTFail("expected loaded config")
    }
    let saved = AuthState.from(config: loaded)
    XCTAssertEqual(saved.accessToken, "AT-secret-two")
    XCTAssertEqual(saved.refreshToken, "RT-secret-two")
    XCTAssertEqual(saved.expires, 1_900_000_000)

    _ = try await runtime.setConfig(["authorization": .object(["accessToken": .string("AT-from-app")])])
    let stale = try await runtime.compareAndSwapAuthorization(
      expectedAccess: "AT-secret-two", expectedRefresh: "RT-secret-two", access: "AT-x", refresh: "RT-x", expires: 1)
    XCTAssertFalse(stale)
    guard case .loaded(let after) = EncryptedConfigStore(directory: dir, service: service).loadConfig() else {
      return XCTFail("expected loaded config")
    }
    XCTAssertEqual(AuthState.from(config: after).accessToken, "AT-from-app")
  }
}
