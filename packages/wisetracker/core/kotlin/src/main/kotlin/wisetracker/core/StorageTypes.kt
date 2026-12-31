package wisetracker.core

import java.util.UUID

enum class InsertSource(val bucket: String) {
  TRACKING("location"),
  MOTIONCHANGE("location"),
  PROVIDERCHANGE("location"),
  GEOFENCE("geofence"),
  CURRENT_POSITION("location"),
  WATCH("location"),
  MANUAL_INSERT("location"),
}

object PersistencePolicy {
  /**
   * Determines whether a record from [source] should be persisted to `tracking.db`.
   * - `sample == true` is never persisted.
   * - `maxRecordsToPersist == 0` disables all persistence, including explicit `persist: true` and manual inserts.
   */
  fun shouldPersist(
    source: InsertSource,
    sample: Boolean = false,
    requestedPersist: Boolean? = null,
    enabled: Boolean,
    config: NormalizedConfig,
  ): Boolean {
    if (sample || config.maxRecordsToPersist == 0) return false
    val mode = config.persistMode
    return when (source) {
      InsertSource.TRACKING, InsertSource.MOTIONCHANGE -> mode == PersistMode.ALL || mode == PersistMode.LOCATION
      InsertSource.PROVIDERCHANGE ->
        !config.disableProviderChangeRecord && (mode == PersistMode.ALL || mode == PersistMode.LOCATION)
      InsertSource.GEOFENCE -> mode == PersistMode.ALL || mode == PersistMode.GEOFENCE
      InsertSource.CURRENT_POSITION, InsertSource.WATCH ->
        requestedPersist ?: (enabled && (mode == PersistMode.ALL || mode == PersistMode.LOCATION))
      InsertSource.MANUAL_INSERT -> true
    }
  }
}

data class LocationRecordInput(
  val uuid: String = UUID.randomUUID().toString(),
  val source: InsertSource,
  val event: String? = null,
  val occurredAtMs: Long,
  val insertedAtMs: Long,
  val recordJson: String,
  val payloadJson: String?,
  val renderError: String? = null,
  val sample: Boolean = false,
  val requestedPersist: Boolean? = null,
)

sealed interface InsertLocationResult {
  data object Skipped : InsertLocationResult
  data class Inserted(val id: Long, val uuid: String) : InsertLocationResult
}

data class StoredTrackingLocation(
  val id: Long,
  val uuid: String,
  val bucket: String,
  val event: String?,
  val occurredAtMs: Long,
  val insertedAtMs: Long,
  val recordJson: String,
  val payloadJson: String?,
  val renderError: String?,
  val claimId: String?,
  val claimSession: String?,
  val claimedAtMs: Long?,
)

data class ClaimedLocation(
  val id: Long,
  val uuid: String,
  val recordJson: String,
  val payloadJson: String,
)

data class UploadClaim(
  val claimId: String,
  val sessionId: String,
  val records: List<ClaimedLocation>,
)

data class OdometerSnapshot(
  val stateJson: String,
  val updatedAtMs: Long,
)

data class StoredLogEntry(
  val id: Long,
  val createdAtMs: Long,
  val level: Int,
  val tag: String?,
  val message: String,
)
