package test.invalid.wisetracker

import java.util.UUID
import wisetracker.core.ConfigNormalizer
import wisetracker.core.ConfigPlatform
import wisetracker.core.InsertSource
import wisetracker.core.LocationRecordInput

/** The debug-build queue hook of the HTTP matrix: made-up rows (no location), counts, clear. */
internal object DebugQueue {
  fun run(db: TrackingDatabase, op: String, count: Int): Map<String, Any> {
    when (op) {
      "insert" -> {
        val cfg = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)
        val now = System.currentTimeMillis()
        repeat(count) {
          val id = "mx-" + UUID.randomUUID()
          db.insertLocation(
            LocationRecordInput(
              uuid = id,
              source = InsertSource.TRACKING,
              occurredAtMs = now,
              insertedAtMs = now,
              recordJson = "{\"uuid\":\"$id\"}",
              payloadJson = "{\"uuid\":\"$id\"}",
            ),
            enabled = true,
            config = cfg,
            nowMs = now,
          )
        }
      }
      "clear" -> db.destroyLocations()
      "count" -> Unit
      else -> throw IllegalArgumentException("op")
    }
    val total = db.getCount()
    val uploadable = db.uploadableCount()
    return mapOf("total" to total, "uploadable" to uploadable, "claimed" to (total - uploadable))
  }
}
