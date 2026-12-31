import CryptoKit
import Foundation
import Security

public enum ConfigStoreError: Error, Equatable {
  case keyUnavailable
  case storage
}

/// AES-256-GCM encrypted configuration store on iOS using Keychain
/// (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`, never synchronized), plus a separate
/// plaintext `runtime-flags.json` file so minimal runtime flags remain readable before first unlock
/// or if config decryption fails.
public final class EncryptedConfigStore: ConfigStorePort, @unchecked Sendable {
  private static let aad = Data("wisetracker.config.v1".utf8)

  public let directory: URL
  private let service: String
  private let account: String
  private let keyProvider: (() throws -> SymmetricKey)?
  private let lock = NSLock()

  public var configURL: URL { directory.appendingPathComponent("config.enc") }
  public var runtimeFlagsURL: URL { directory.appendingPathComponent("runtime-flags.json") }

  public init(
    directory: URL,
    service: String = "wisetracker.config",
    account: String = "default"
  ) {
    self.directory = directory
    self.service = service
    self.account = account
    self.keyProvider = nil
  }

  /// Injectable key provider for tests (e.g., simulating Keychain locked before first unlock).
  init(
    directory: URL,
    keyProvider: @escaping () throws -> SymmetricKey
  ) {
    self.directory = directory
    self.service = "wisetracker.config.test"
    self.account = "test"
    self.keyProvider = keyProvider
  }

  public func loadConfig() -> ConfigLoadResult {
    lock.lock()
    defer { lock.unlock() }
    guard FileManager.default.fileExists(atPath: configURL.path) else {
      return .notFound
    }
    guard let blob = try? Data(contentsOf: configURL) else {
      return .unreadable("failed to read config file")
    }
    let key: SymmetricKey
    do {
      key = try loadOrCreateKey(createIfMissing: false)
    } catch {
      return .unreadable("config key unavailable: \(error)")
    }
    guard let box = try? AES.GCM.SealedBox(combined: blob),
      let plain = try? AES.GCM.open(box, using: key, authenticating: Self.aad),
      let obj = try? JSONSerialization.jsonObject(with: plain) as? [String: Any],
      let config = NormalizedConfig.fromPersistenceDictionary(obj)
    else {
      return .unreadable("config authentication or decoding failed")
    }
    return .loaded(config)
  }

  public func saveConfig(_ config: NormalizedConfig) throws {
    lock.lock()
    defer { lock.unlock() }
    try ensureDirectory()
    let key = try loadOrCreateKey(createIfMissing: true)
    let plain: Data
    do {
      plain = try JSONSerialization.data(
        withJSONObject: config.toPersistenceDictionary(), options: [.sortedKeys])
    } catch {
      throw ConfigStoreError.storage
    }
    let sealed: Data
    do {
      let box = try AES.GCM.seal(plain, using: key, authenticating: Self.aad)
      guard let combined = box.combined else { throw ConfigStoreError.storage }
      sealed = combined
    } catch {
      throw ConfigStoreError.storage
    }
    do {
      try sealed.write(to: configURL, options: .atomic)
      try Self.mark(configURL)
    } catch {
      throw ConfigStoreError.storage
    }
  }

  public func loadRuntimeFlags() -> RuntimeFlags? {
    lock.lock()
    defer { lock.unlock() }
    guard FileManager.default.fileExists(atPath: runtimeFlagsURL.path),
      let data = try? Data(contentsOf: runtimeFlagsURL),
      let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
    else { return nil }
    return RuntimeFlags.fromDictionary(obj)
  }

  public func saveRuntimeFlags(_ flags: RuntimeFlags) throws {
    lock.lock()
    defer { lock.unlock() }
    try ensureDirectory()
    let data: Data
    do {
      data = try JSONSerialization.data(withJSONObject: flags.toDictionary(), options: [.sortedKeys])
      try data.write(to: runtimeFlagsURL, options: .atomic)
      try Self.mark(runtimeFlagsURL)
    } catch {
      throw ConfigStoreError.storage
    }
  }

  /// For tests: reads Keychain attributes of the config key.
  public func keychainAttributes() throws -> (accessible: String, synchronizable: Bool) {
    var q = baseQuery()
    q[kSecReturnAttributes as String] = true
    q[kSecMatchLimit as String] = kSecMatchLimitOne
    var out: CFTypeRef?
    guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess,
      let attrs = out as? [String: Any]
    else { throw ConfigStoreError.keyUnavailable }
    let sync = (attrs[kSecAttrSynchronizable as String] as? Bool) ?? false
    return (attrs[kSecAttrAccessible as String] as? String ?? "", sync)
  }

  /// For tests: deletes the Keychain key.
  public func destroyKey() {
    SecItemDelete(baseQuery() as CFDictionary)
  }

  // MARK: - Internals

  private func baseQuery() -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account,
      kSecAttrSynchronizable as String: false,
    ]
  }

  private func loadOrCreateKey(createIfMissing: Bool) throws -> SymmetricKey {
    if let keyProvider {
      return try keyProvider()
    }
    var q = baseQuery()
    q[kSecReturnData as String] = true
    q[kSecMatchLimit as String] = kSecMatchLimitOne
    var out: CFTypeRef?
    let status = SecItemCopyMatching(q as CFDictionary, &out)
    if status == errSecSuccess, let data = out as? Data, data.count == 32 {
      return SymmetricKey(data: data)
    }
    if status == errSecItemNotFound && createIfMissing {
      var bytes = [UInt8](repeating: 0, count: 32)
      guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else {
        throw ConfigStoreError.keyUnavailable
      }
      defer { for i in bytes.indices { bytes[i] = 0 } }
      var add = baseQuery()
      add[kSecValueData as String] = Data(bytes)
      add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
      let addStatus = SecItemAdd(add as CFDictionary, nil)
      if addStatus == errSecSuccess {
        return SymmetricKey(data: Data(bytes))
      }
      if addStatus == errSecDuplicateItem {
        // Race with another writer: re-read.
        var retryOut: CFTypeRef?
        if SecItemCopyMatching(q as CFDictionary, &retryOut) == errSecSuccess,
          let data = retryOut as? Data, data.count == 32
        {
          return SymmetricKey(data: data)
        }
      }
      throw ConfigStoreError.keyUnavailable
    }
    throw ConfigStoreError.keyUnavailable
  }

  private func ensureDirectory() throws {
    try FileManager.default.createDirectory(
      at: directory, withIntermediateDirectories: true,
      attributes: [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication])
    try Self.mark(directory)
  }

  private static func mark(_ url: URL) throws {
    var u = url
    var v = URLResourceValues()
    v.isExcludedFromBackup = true
    try u.setResourceValues(v)
    try FileManager.default.setAttributes(
      [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
      ofItemAtPath: url.path)
  }
}
