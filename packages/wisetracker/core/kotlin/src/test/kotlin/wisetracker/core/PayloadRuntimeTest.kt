package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PayloadRuntimeTest {
  private fun fix() =
    LocationFix(
      uuid = "fix-1",
      latitude = 50.0,
      longitude = 30.0,
      accuracy = 5.0,
      timestampMs = 10_000L,
      elapsedRealtimeMs = 9_500L,
    )

  private fun withRuntime(
    persistence: Map<String, Any?>,
    diag: DiagSink? = null,
    block: (TrackingRuntimeCore, FakeLocationStore, LocationHub) -> Unit,
  ) {
    val hub = LocationHub(FakeLocationProvider())
    val store = FakeLocationStore()
    val runtime =
      TrackingRuntimeCore(
        platform = ConfigPlatform.ANDROID,
        locationHub = hub,
        locationStore = store,
        clock = FakeProtectedClock(10_000L),
        diag = diag,
      )
    try {
      runtime.attachBridge("b1") {}
      runtime.ready("b1", mapOf("persistence" to persistence)).get()
      runtime.start().get()
      hub.deliverLocations(listOf(fix()))
      block(runtime, store, hub)
    } finally {
      runtime.close()
    }
  }

  private fun insertOne(runtime: TrackingRuntimeCore, extras: Map<String, Any?> = emptyMap()) {
    runtime.getCurrentPosition(mapOf("maximumAge" to 5000, "persist" to true, "extras" to extras)).get()
  }

  @Suppress("UNCHECKED_CAST")
  private fun parse(json: String?): Map<String, Any?> = Json.parse(assertNotNull(json)) as Map<String, Any?>

  @Test
  fun storesTheRenderedTemplateAndKeepsTheRecordJsonAsTheRecord() {
    withRuntime(
      mapOf("locationTemplate" to """{"id":"<%= uuid %>","lat":<%= latitude %>}""", "extras" to mapOf("env" to "cfg"))
    ) { runtime, store, _ ->
      insertOne(runtime, mapOf("req" to 1))
      assertEquals(1, store.inserted.size)
      val row = store.inserted[0]
      assertEquals(mapOf("id" to "fix-1", "lat" to 50.0, "env" to "cfg", "req" to 1.0), parse(row.payloadJson))
      assertNull(row.renderError)
      assertTrue(parse(row.recordJson).containsKey("coords"))
    }
  }

  @Test
  fun changingTheTemplateAfterInsertLeavesTheQueuedPayloadUnchanged() {
    withRuntime(mapOf("locationTemplate" to """{"v":1}""")) { runtime, store, _ ->
      insertOne(runtime)
      val first = store.inserted[0]
      val firstPayload = first.payloadJson
      runtime.setConfig(mapOf("persistence" to mapOf("locationTemplate" to """{"v":2}"""))).get()
      insertOne(runtime)
      assertEquals(2, store.inserted.size)
      assertEquals("""{"v":1}""", firstPayload)
      assertEquals(firstPayload, store.inserted[0].payloadJson)
      assertEquals("""{"v":2}""", store.inserted[1].payloadJson)
    }
  }

  @Test
  fun aRenderErrorStoresTheRecordWithoutAPayload() {
    withRuntime(mapOf("locationTemplate" to """{"v":<%= nope %>}""")) { runtime, store, _ ->
      val live = runtime.getCurrentPosition(mapOf("maximumAge" to 5000, "persist" to true)).get()
      assertEquals(1, store.inserted.size)
      val row = store.inserted[0]
      assertNull(row.payloadJson)
      assertTrue(assertNotNull(row.renderError).contains("nope"))
      assertEquals("fix-1", parse(row.recordJson)["uuid"])
      assertEquals("fix-1", live["uuid"])
    }
  }

  @Test
  fun noTemplateStoresThePublicRecordAndEpochOnlyInThePayload() {
    withRuntime(mapOf("timestampFormat" to "epoch")) { runtime, store, _ ->
      insertOne(runtime)
      val row = store.inserted[0]
      assertEquals(10_000.0, parse(row.payloadJson)["timestamp"])
      assertEquals("1970-01-01T00:00:10Z", parse(row.recordJson)["timestamp"])
      assertTrue(parse(row.payloadJson).containsKey("extras"))
    }
  }

  @Test
  fun noTemplateWithIsoStoresTheSameTextForRecordAndPayload() {
    withRuntime(emptyMap()) { runtime, store, _ ->
      insertOne(runtime)
      val row = store.inserted[0]
      assertEquals(parse(row.recordJson), parse(row.payloadJson))
    }
  }

  private fun insertDirect(runtime: TrackingRuntimeCore, source: InsertSource, event: String?) {
    runtime.buildAndMaybePersistFix(
      raw = fix().copy(uuid = "direct-1"),
      source = source,
      event = event,
      requestedPersist = null,
      callExtras = emptyMap(),
      enabledOverride = true,
    )
  }

  @Test
  fun aBlankTemplateMotionchangePayloadEqualsTheRecordWithNoExtraKey() {
    withRuntime(emptyMap()) { runtime, store, _ ->
      insertDirect(runtime, InsertSource.MOTIONCHANGE, "motionchange")
      val row = store.inserted.last { it.uuid == "direct-1" }
      assertEquals(parse(row.recordJson), parse(row.payloadJson))
      assertFalse(parse(row.payloadJson).containsKey("event"))
    }
  }

  @Test
  fun anEventTagRendersTheMotionchangeEventName() {
    withRuntime(mapOf("locationTemplate" to """{"e":"<%= event %>"}""")) { runtime, store, _ ->
      insertDirect(runtime, InsertSource.MOTIONCHANGE, "motionchange")
      val row = store.inserted.last { it.uuid == "direct-1" }
      assertEquals(mapOf("e" to "motionchange"), parse(row.payloadJson))
    }
  }

  @Test
  fun aGeofenceSourceRecordRendersWithTheGeofenceTemplate() {
    withRuntime(mapOf("locationTemplate" to """{"w":"loc"}""", "geofenceTemplate" to """{"w":"geo"}""")) { runtime, store, _ ->
      insertDirect(runtime, InsertSource.GEOFENCE, null)
      val row = store.inserted.last { it.uuid == "direct-1" }
      assertEquals(InsertSource.GEOFENCE, row.source)
      assertEquals(mapOf("w" to "geo"), parse(row.payloadJson))
    }
  }

  @Test
  fun arrayTemplateWarningGoesToTheRuntimeDiagSinkWithoutValues() {
    val sink = RecordingSink()
    withRuntime(mapOf("locationTemplate" to "[<%= latitude %>]", "extras" to mapOf("k" to "SECRET-EXTRA")), sink) {
      runtime, store, _ ->
      insertOne(runtime)
      assertEquals("[50]", store.inserted[0].payloadJson)
      assertEquals(1, sink.lines.size)
      assertFalse(sink.lines[0].contains("SECRET-EXTRA"))
    }
  }
}
