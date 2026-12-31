package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeofenceRecordTest {
  private val fix = TFix(10.0, 20.0, 5.0, 1_700_000_000_000)
  private val delivered = 1_700_000_004_000
  private fun ctx(config: NormalizedConfig = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)) = GeofenceRecordContext(config, true, true, 42.5)

  @Test
  fun `the record has the location shape with a geofence block and no elapsed time`() {
    val (map, input) = GeofenceRecord.build(fix, EmitAction.EXIT, "home", mapOf("k" to 1), delivered, ctx())
    assertFalse(map.containsKey("elapsed_realtime_ms"))
    assertEquals("2023-11-14T22:13:20Z", map["timestamp"])
    assertEquals(4.0, map["age"])
    assertEquals(true, map["is_moving"])
    assertEquals(42.5, map["odometer"])
    val g = map["geofence"] as Map<*, *>
    assertEquals("home", g["identifier"])
    assertEquals("EXIT", g["action"])
    assertEquals(mapOf("k" to 1), g["extras"])
    assertEquals("2023-11-14T22:13:24Z", g["timestamp"])
    assertEquals((map["coords"] as Map<*, *>)["latitude"], 10.0)
    val i = input!!
    assertEquals(InsertSource.GEOFENCE, i.source)
    assertEquals("geofence", i.event)
    assertEquals(fix.timeMs, i.occurredAtMs)
    assertEquals(delivered, i.insertedAtMs)
    assertEquals(map["uuid"], i.uuid)
    assertNotNull(i.payloadJson)
  }

  @Test
  fun `age never goes negative and extras are omitted when null`() {
    val (map, _) = GeofenceRecord.build(fix.copy(timeMs = delivered + 5000), EmitAction.ENTER, "h", null, delivered, ctx())
    assertEquals(0.0, map["age"])
    assertFalse((map["geofence"] as Map<*, *>).containsKey("extras"))
  }

  @Test
  fun `the geofence template renders the identifier and action`() {
    val config =
      ConfigNormalizer.commit(
        ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        mapOf("persistence" to mapOf("geofenceTemplate" to "{\"id\":\"<%= geofence.identifier %>\",\"a\":\"<%= geofence.action %>\"}")),
        true,
        ConfigPlatform.ANDROID,
      ).current
    val (_, input) = GeofenceRecord.build(fix, EmitAction.DWELL, "home", null, delivered, ctx(config))
    assertTrue(input!!.payloadJson!!.contains("\"id\":\"home\""))
    assertTrue(input.payloadJson!!.contains("\"a\":\"DWELL\""))
  }

  @Test
  fun `no input when the policy does not persist geofence records`() {
    val loc = ConfigNormalizer.commit(ConfigNormalizer.defaults(ConfigPlatform.ANDROID), mapOf("persistence" to mapOf("persistMode" to "Location")), true, ConfigPlatform.ANDROID).current
    assertNull(GeofenceRecord.build(fix, EmitAction.ENTER, "h", null, delivered, ctx(loc)).second)
    val zero = ConfigNormalizer.commit(ConfigNormalizer.defaults(ConfigPlatform.ANDROID), mapOf("persistence" to mapOf("maxRecordsToPersist" to 0)), true, ConfigPlatform.ANDROID).current
    assertNull(GeofenceRecord.build(fix, EmitAction.ENTER, "h", null, delivered, ctx(zero)).second)
  }

  @Test
  fun `the geofence event wraps the record and the reject payload extends the filter map`() {
    val (map, _) = GeofenceRecord.build(fix, EmitAction.ENTER, "h", null, delivered, ctx())
    val e = GeofenceEventPayload.geofence("h", "ENTER", map, null, delivered)
    assertEquals(setOf("identifier", "action", "location", "timestamp"), e.keys)
    assertEquals("2023-11-14T22:13:24Z", e["timestamp"])
    val r = GeofenceEventPayload.reject(map, "geofence-duplicate-enter", 5.0, "h", "ENTER")
    assertEquals(setOf("location", "reason", "accuracy", "trackingAccuracyThreshold", "identifier", "action"), r.keys)
    assertEquals(-1.0, (r["trackingAccuracyThreshold"] as Number).toDouble())
    assertEquals(5.0, r["accuracy"])
  }
}
