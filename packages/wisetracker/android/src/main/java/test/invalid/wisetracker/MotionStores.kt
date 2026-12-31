package test.invalid.wisetracker

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import wisetracker.core.AlarmKind
import wisetracker.core.AlarmStore
import wisetracker.core.BootIdStore
import wisetracker.core.InboxEntry
import wisetracker.core.InboxKind
import wisetracker.core.InboxStore
import wisetracker.core.MotionActivityType
import wisetracker.core.SavedAlarm

/** Saved alarms in SharedPreferences: kind, token, deadline and boot id, nothing else (no coordinates). */
class SharedPrefsAlarmStore(private val prefs: SharedPreferences) : AlarmStore {
  @Synchronized
  override fun save(alarm: SavedAlarm) {
    val body = JSONObject().put("token", alarm.token).put("deadline", alarm.deadlineElapsedMs).put("boot", alarm.bootId)
    // commit(): the entry must be on disk before the OS alarm is set, so a death in between still restores it.
    prefs.edit().putString(alarm.kind.name, body.toString()).commit()
  }

  @Synchronized
  override fun delete(kind: AlarmKind) {
    prefs.edit().remove(kind.name).commit()
  }

  @Synchronized
  override fun all(): List<SavedAlarm> =
    prefs.all.mapNotNull { (key, value) ->
      try {
        val kind = AlarmKind.valueOf(key)
        val o = JSONObject(value as String)
        SavedAlarm(kind, o.getLong("token"), o.getLong("deadline"), o.getString("boot"))
      } catch (_: Exception) {
        null
      }
    }

  companion object {
    const val FILE = "wisetracker_alarms"
  }
}

/** The durable inbox in SharedPreferences. Holds kinds, ids, tokens and times only, never a coordinate. */
class SharedPrefsInboxStore(private val prefs: SharedPreferences) : InboxStore {
  @Synchronized
  override fun append(entry: InboxEntry) {
    save(readAll().filter { it.id != entry.id } + entry)
  }

  @Synchronized
  override fun delete(id: String) {
    val before = readAll()
    val after = before.filter { it.id != id }
    if (after.size != before.size) save(after)
  }

  @Synchronized
  override fun all(): List<InboxEntry> = readAll()

  private fun readAll(): List<InboxEntry> {
    val raw = prefs.getString(KEY, null) ?: return emptyList()
    return try {
      val array = JSONArray(raw)
      (0 until array.length()).mapNotNull { i ->
        try {
          val o = array.getJSONObject(i)
          InboxEntry(
            id = o.getString("id"),
            kind = InboxKind.valueOf(o.getString("kind")),
            receivedAtMs = o.getLong("at"),
            regionId = o.optString("region").ifEmpty { null },
            alarmKind = o.optString("alarm").ifEmpty { null }?.let { AlarmKind.valueOf(it) },
            token = if (o.has("token")) o.getLong("token") else null,
            activityType = o.optString("activity").ifEmpty { null }?.let { MotionActivityType.valueOf(it) },
            activityEnter = if (o.has("enter")) o.getBoolean("enter") else null,
          )
        } catch (_: Exception) {
          null
        }
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  private fun save(items: List<InboxEntry>) {
    val array = JSONArray()
    for (e in items) {
      val o = JSONObject().put("id", e.id).put("kind", e.kind.name).put("at", e.receivedAtMs)
      e.regionId?.let { o.put("region", it) }
      e.alarmKind?.let { o.put("alarm", it.name) }
      e.token?.let { o.put("token", it) }
      e.activityType?.let { o.put("activity", it.name) }
      e.activityEnter?.let { o.put("enter", it) }
      array.put(o)
    }
    prefs.edit().putString(KEY, array.toString()).commit()
  }

  companion object {
    const val FILE = "wisetracker_inbox"
    private const val KEY = "entries"

    /** Every key a saved entry can have. There is deliberately no place for a coordinate. */
    val FIELDS = setOf("id", "kind", "at", "region", "alarm", "token", "activity", "enter")
  }
}

/** The boot id the last accepted restore saw. */
class SharedPrefsBootIdStore(private val prefs: SharedPreferences) : BootIdStore {
  override fun load(): String? = prefs.getString(KEY, null)

  override fun save(bootId: String) {
    prefs.edit().putString(KEY, bootId).commit()
  }

  companion object {
    const val FILE = "wisetracker_restore"
    private const val KEY = "bootId"
  }
}
