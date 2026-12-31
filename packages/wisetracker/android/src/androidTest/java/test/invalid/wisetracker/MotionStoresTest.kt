package test.invalid.wisetracker

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wisetracker.core.AlarmKind
import wisetracker.core.DurableInbox
import wisetracker.core.InboxEntry
import wisetracker.core.InboxKind
import wisetracker.core.MotionActivityType
import wisetracker.core.SavedAlarm

class MotionStoresTest {
  private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
  private val files = mutableListOf<String>()

  private fun prefs(): android.content.SharedPreferences {
    val name = "wisetracker.test." + UUID.randomUUID()
    files.add(name)
    return ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
  }

  @After
  fun tearDown() {
    files.forEach { ctx.deleteSharedPreferences(it) }
  }

  private val coordinateWords = listOf("lat", "lon", "coord", "accuracy", "altitude", "place", "location")

  private fun fullEntry(id: String, at: Long) =
    InboxEntry(
      id = id, kind = InboxKind.ACTIVITY_TRANSITION, receivedAtMs = at,
      regionId = "wisetracker.stationary.7", alarmKind = AlarmKind.STOP_TIMEOUT, token = 42L,
      activityType = MotionActivityType.IN_VEHICLE, activityEnter = true,
    )

  @Test
  fun aSavedAlarmComesBackWithKindTokenDeadlineAndBootIdAndAReplacementKeepsOnePerKind() {
    val p = prefs()
    val store = SharedPrefsAlarmStore(p)
    val first = SavedAlarm(AlarmKind.STOP_TIMEOUT, 7L, 123_456L, "12")
    store.save(first)
    store.save(SavedAlarm(AlarmKind.HEARTBEAT, 8L, 999L, "12"))
    // A new instance on the same file sees what the first one wrote, as a restarted process does.
    assertEquals(setOf(first, SavedAlarm(AlarmKind.HEARTBEAT, 8L, 999L, "12")), SharedPrefsAlarmStore(p).all().toSet())
    val replaced = SavedAlarm(AlarmKind.STOP_TIMEOUT, 9L, 200_000L, "13")
    store.save(replaced)
    assertEquals(listOf(replaced), store.all().filter { it.kind == AlarmKind.STOP_TIMEOUT })
    store.delete(AlarmKind.STOP_TIMEOUT)
    assertEquals(listOf(AlarmKind.HEARTBEAT), store.all().map { it.kind })
  }

  @Test
  fun theAlarmStoreWritesOnlyKindTokenDeadlineAndBootIdNeverACoordinate() {
    val p = prefs()
    SharedPrefsAlarmStore(p).save(SavedAlarm(AlarmKind.ELAPSED_LIMIT, 1L, 2L, "3"))
    val keys = mutableSetOf<String>()
    for ((key, value) in p.all) {
      keys.add(key)
      JSONObject(value as String).keys().forEach { keys.add(it) }
    }
    assertEquals(setOf("ELAPSED_LIMIT", "token", "deadline", "boot"), keys)
    assertTrue(keys.none { k -> coordinateWords.any { k.lowercase().contains(it) } })
  }

  @Test
  fun anInboxEntryRoundTripsEveryFieldAndASecondInstanceReadsItBack() {
    val p = prefs()
    val entry = fullEntry("a", 100L)
    val bare = InboxEntry(id = "b", kind = InboxKind.BOOT, receivedAtMs = 101L)
    SharedPrefsInboxStore(p).apply { append(entry); append(bare) }
    assertEquals(listOf(entry, bare), SharedPrefsInboxStore(p).all())
    SharedPrefsInboxStore(p).delete("a")
    assertEquals(listOf(bare), SharedPrefsInboxStore(p).all())
  }

  @Test
  fun theInboxStoresNoFieldThatCouldHoldACoordinate() {
    val p = prefs()
    SharedPrefsInboxStore(p).append(fullEntry("a", 1L))
    val saved = JSONArray(p.all.values.single() as String).getJSONObject(0)
    val keys = saved.keys().asSequence().toSet()
    assertEquals(SharedPrefsInboxStore.FIELDS, keys)
    assertTrue(keys.none { k -> coordinateWords.any { k.lowercase().contains(it) } })
    // The entry type itself has no such field either.
    val fieldNames = InboxEntry::class.java.declaredFields.map { it.name.lowercase() }
    assertTrue(fieldNames.none { n -> coordinateWords.any { n.contains(it) } })
  }

  @Test
  fun theInboxKeepsTheNewestSixtyFourAndDropsTheOldestFirst() {
    val p = prefs()
    val inbox = DurableInbox(SharedPrefsInboxStore(p))
    for (i in 1..70) inbox.append(InboxEntry(id = "e$i", kind = InboxKind.WORKER, receivedAtMs = i.toLong()))
    val ids = SharedPrefsInboxStore(p).all().map { it.id }
    assertEquals(64, ids.size)
    assertFalse("e6" in ids)
    assertTrue("e7" in ids && "e70" in ids)
    assertEquals((7..70).map { "e$it" }, inbox.pending().map { it.id })
  }
}
