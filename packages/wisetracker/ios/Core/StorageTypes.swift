import Foundation

public enum InsertSource: String, Sendable, Equatable {
  case tracking
  case motionchange
  case providerchange
  case geofence
  case currentPosition
  case watch
  case manualInsert

  public var bucket: String {
    self == .geofence ? "geofence" : "location"
  }
}

public enum PersistencePolicy {
  /// Determines whether a record from `source` should be persisted to `tracking.db`.
  /// - `sample == true` is never persisted.
  /// - `maxRecordsToPersist == 0` disables all persistence, including explicit `persist: true` and manual inserts.
  public static func shouldPersist(
    source: InsertSource,
    sample: Bool = false,
    requestedPersist: Bool? = nil,
    enabled: Bool,
    config: NormalizedConfig
  ) -> Bool {
    if sample || config.maxRecordsToPersist == 0 {
      return false
    }
    let mode = config.persistMode
    switch source {
    case .tracking, .motionchange:
      return mode == .all || mode == .location
    case .providerchange:
      return !config.disableProviderChangeRecord && (mode == .all || mode == .location)
    case .geofence:
      return mode == .all || mode == .geofence
    case .currentPosition, .watch:
      if let requested = requestedPersist {
        return requested
      }
      return enabled && (mode == .all || mode == .location)
    case .manualInsert:
      return true
    }
  }
}

public struct LocationRecordInput: Sendable, Equatable {
  public let uuid: String
  public let source: InsertSource
  public let event: String?
  public let occurredAtMs: Int64
  public let insertedAtMs: Int64
  public let recordJson: String
  public let payloadJson: String?
  public let renderError: String?
  public let sample: Bool
  public let requestedPersist: Bool?

  public init(
    uuid: String = UUID().uuidString,
    source: InsertSource,
    event: String? = nil,
    occurredAtMs: Int64,
    insertedAtMs: Int64,
    recordJson: String,
    payloadJson: String?,
    renderError: String? = nil,
    sample: Bool = false,
    requestedPersist: Bool? = nil
  ) {
    self.uuid = uuid
    self.source = source
    self.event = event
    self.occurredAtMs = occurredAtMs
    self.insertedAtMs = insertedAtMs
    self.recordJson = recordJson
    self.payloadJson = payloadJson
    self.renderError = renderError
    self.sample = sample
    self.requestedPersist = requestedPersist
  }
}

public enum InsertLocationResult: Sendable, Equatable {
  case skipped
  case inserted(id: Int64, uuid: String)
}

public struct StoredTrackingLocation: Sendable, Equatable {
  public let id: Int64
  public let uuid: String
  public let bucket: String
  public let event: String?
  public let occurredAtMs: Int64
  public let insertedAtMs: Int64
  public let recordJson: String
  public let payloadJson: String?
  public let renderError: String?
  public let claimId: String?
  public let claimSession: String?
  public let claimedAtMs: Int64?
}

public struct ClaimedLocation: Sendable, Equatable {
  public let id: Int64
  public let uuid: String
  public let recordJson: String
  public let payloadJson: String
}

public struct UploadClaim: Sendable, Equatable {
  public let claimId: String
  public let sessionId: String
  public let records: [ClaimedLocation]
}

public struct OdometerSnapshot: Sendable, Equatable {
  public let stateJson: String
  public let updatedAtMs: Int64
}

public struct StoredLogEntry: Sendable, Equatable {
  public let id: Int64
  public let createdAtMs: Int64
  public let level: Int
  public let tag: String?
  public let message: String
}
