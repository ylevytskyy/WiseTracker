import CryptoKit
import Foundation
import Security

/// Per-journey AES-GCM 256 keys in the Keychain: available after first unlock, this device only,
/// never synchronized. Key bytes never leave this type except as a SymmetricKey for sealing.
///
/// Host apps: keys use this class's own service name and no access group, so they sit in the app's
/// default group. A host app that shares a Keychain access group with other apps or extensions must
/// not let them read this service, or those apps could decrypt saved locations.
/// Keychain items can outlive an app reinstall (the app's data is deleted, the Keychain may not
/// be), so a key can remain with no database. Journeys destroy their key on end; a leftover key
/// guards nothing and is harmless, but a later release should sweep keys with no journey.
public final class JourneyKeys: KeyPort {
  private let service: String

  public init(service: String = "wisetracker.journey") {
    self.service = service
  }

  private func query(_ journeyId: String) -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: journeyId,
      kSecAttrSynchronizable as String: false,
    ]
  }

  public func createKey(journeyId: String) throws {
    var bytes = [UInt8](repeating: 0, count: 32)
    guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else {
      throw PortFailure()
    }
    defer { for i in bytes.indices { bytes[i] = 0 } }
    var add = query(journeyId)
    add[kSecValueData as String] = Data(bytes)
    add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
    // A duplicate fails: replacing a key would make that journey's saved rows unreadable.
    guard SecItemAdd(add as CFDictionary, nil) == errSecSuccess else { throw PortFailure() }
  }

  public func destroyKey(journeyId: String) throws {
    let status = SecItemDelete(query(journeyId) as CFDictionary)
    guard status == errSecSuccess || status == errSecItemNotFound else { throw PortFailure() }
  }

  /// The journey's key, or LocationStoreError.keyUnavailable when it is missing or unreadable.
  func key(journeyId: String) throws -> SymmetricKey {
    var q = query(journeyId)
    q[kSecReturnData as String] = true
    q[kSecMatchLimit as String] = kSecMatchLimitOne
    var out: CFTypeRef?
    let status = SecItemCopyMatching(q as CFDictionary, &out)
    guard status == errSecSuccess else { throw LocationStore.classifyKeychain(status: status) }
    guard let data = out as? Data, data.count == 32 else { throw LocationStoreError.keyLost }
    return SymmetricKey(data: data)
  }

  /// For tests and diagnostics: the protection class and sync flag of a stored key.
  public func keychainAttributes(journeyId: String) throws -> (accessible: String, synchronizable: Bool) {
    var q = query(journeyId)
    q[kSecReturnAttributes as String] = true
    q[kSecMatchLimit as String] = kSecMatchLimitOne
    var out: CFTypeRef?
    guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess,
      let attrs = out as? [String: Any]
    else { throw LocationStoreError.keyLost }
    let sync = (attrs[kSecAttrSynchronizable as String] as? Bool) ?? false
    return (attrs[kSecAttrAccessible as String] as? String ?? "", sync)
  }
}
