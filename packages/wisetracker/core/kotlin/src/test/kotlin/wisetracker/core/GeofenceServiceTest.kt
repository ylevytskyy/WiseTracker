package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeGeofenceWriteStore : GeofenceWriteStore {
  val rows = linkedMapOf<Long, StoredGeofence>()
  private var nextId = 1L
  var writes = 0
  var resetCalls = 0
  var failWrites = false

  override fun count() = rows.size

  override fun all() = rows.values.sortedBy { it.id }

  override fun maxRadius() = rows.values.maxOfOrNull { it.definition.radius } ?: 0.0

  override fun candidates(boxes: List<LatLonRange>) = all()

  override fun replace(defs: List<GeofenceDefinition>) {
    if (failWrites) throw IllegalStateException("disk")
    writes++
    for (d in defs) {
      rows.values.removeAll { it.definition.identifier == d.identifier }
      val id = nextId++
      rows[id] = StoredGeofence(id, d, 0, 0, null)
    }
  }

  override fun remove(identifiers: List<String>): Int {
    if (failWrites) throw IllegalStateException("disk")
    writes++
    return identifiers.count { id -> rows.values.removeAll { it.definition.identifier == id } }
  }

  override fun removeAll(): Int {
    writes++
    return rows.size.also { rows.clear() }
  }

  override fun get(identifier: String) = rows.values.firstOrNull { it.definition.identifier == identifier }

  override fun exists(identifier: String) = get(identifier) != null

  override fun resetStates() {
    resetCalls++
    rows.replaceAll { _, r -> r.copy(entryState = 0) }
  }

  fun seedState(identifier: String, state: Int, hits: Int = 0, at: Long? = null) {
    val r = get(identifier)!!
    rows[r.id] = r.copy(entryState = state, hits = hits, stateUpdatedAt = at)
  }
}

class GeofenceServiceTest {
  private val store = FakeGeofenceWriteStore()
  private val changes = mutableListOf<GeofenceChange>()
  private val logs = mutableListOf<String>()
  private val service = GeofenceService(store, { logs.add(it) }) { changes.add(it) }

  private fun input(id: String, lat: Any? = 10.0, extras: Any? = null): Map<String, Any?> =
    mapOf("identifier" to id, "latitude" to lat, "longitude" to 20.0, "radius" to 100.0, "notifyOnEntry" to true, "extras" to extras)

  private fun error(block: () -> Unit): GeofenceError = assertFailsWith<GeofenceError> { block() }

  private fun ids() = store.all().map { it.definition.identifier }

  @Test
  fun addStoresTheDefinitionAndSignalsChanged() {
    service.add(input("a"))
    assertEquals(listOf("a"), ids())
    assertEquals(10.0, store.get("a")!!.definition.latitude)
    assertEquals(listOf(GeofenceChange.CHANGED), changes)
  }

  @Test
  fun addOfAnInvalidInputThrowsInvalidArgumentNamingTheFieldAndStoresNothing() {
    val e = error { service.add(input("a", lat = 91.0)) }
    assertEquals("INVALID_ARGUMENT", e.code)
    assertEquals("latitude: must be a number from -90 to 90", e.message)
    assertEquals(0, store.writes)
    assertTrue(changes.isEmpty())
  }

  @Test
  fun addOfAPolygonIsRejectedWithTheVerticesMessage() {
    val e = error { service.add(input("a") + ("vertices" to listOf(1))) }
    assertEquals("vertices: polygon geofences not supported yet", e.message)
  }

  @Test
  fun addOfTheSameIdentifierReplacesTheRowWithANewIdAndResetState() {
    service.add(input("a"))
    val first = store.get("a")!!
    store.seedState("a", 1, hits = 4, at = 99)
    service.add(input("a", lat = 11.0))
    val second = store.get("a")!!
    assertTrue(second.id != first.id)
    assertEquals(11.0, second.definition.latitude)
    assertEquals(0, second.entryState)
    assertEquals(0, second.hits)
    assertNull(second.stateUpdatedAt)
    assertEquals(1, store.count())
  }

  @Test
  fun addAllStoresEveryDefinitionInOneWriteAndSignalsOnce() {
    service.addAll(listOf(input("a"), input("b"), input("c")))
    assertEquals(listOf("a", "b", "c"), ids())
    assertEquals(1, store.writes)
    assertEquals(listOf(GeofenceChange.CHANGED), changes)
  }

  @Test
  fun addAllRejectsTheWholeBatchNamingTheIndexAndFieldWhenOneIsInvalid() {
    val e = error { service.addAll(listOf(input("a"), input("b"), input("c", lat = "x"))) }
    assertEquals("INVALID_ARGUMENT", e.code)
    assertEquals("geofences[2].latitude: must be a number from -90 to 90", e.message)
    assertEquals(0, store.count())
    assertEquals(0, store.writes)
    assertTrue(changes.isEmpty())
  }

  @Test
  fun addAllReportsTheFirstInvalidEntry() {
    val e = error { service.addAll(listOf(input("a", lat = 100.0), input("b", lat = 100.0))) }
    assertTrue(e.message!!.startsWith("geofences[0].latitude"))
  }

  @Test
  fun addAllOfAnEmptyListWritesNothingAndDoesNotSignal() {
    service.addAll(emptyList())
    assertEquals(0, store.writes)
    assertTrue(changes.isEmpty())
  }

  @Test
  fun removeDeletesTheRowAndSignalsChanged() {
    service.add(input("a"))
    changes.clear()
    service.remove("a")
    assertEquals(0, store.count())
    assertEquals(listOf(GeofenceChange.CHANGED), changes)
  }

  @Test
  fun removeOfAnUnknownIdentifierThrowsNotFoundWithoutSignalling() {
    val e = error { service.remove("nope") }
    assertEquals("NOT_FOUND", e.code)
    assertEquals("geofence not found", e.message)
    assertTrue(changes.isEmpty())
  }

  @Test
  fun removeManyWithNullRemovesEverythingAndSignalsRemovedAll() {
    service.addAll(listOf(input("a"), input("b")))
    changes.clear()
    service.removeMany(null)
    assertEquals(0, store.count())
    assertEquals(listOf(GeofenceChange.REMOVED_ALL), changes)
  }

  @Test
  fun removeManyWithNullSignalsRemovedAllEvenWhenTheTableWasEmpty() {
    service.removeMany(null)
    assertEquals(listOf(GeofenceChange.REMOVED_ALL), changes)
  }

  @Test
  fun removeManyOfAnEmptyListDeletesNothingAndDoesNotSignal() {
    service.add(input("a"))
    changes.clear()
    val writes = store.writes
    service.removeMany(emptyList())
    assertEquals(listOf("a"), ids())
    assertEquals(writes, store.writes)
    assertTrue(changes.isEmpty())
  }

  @Test
  fun removeManyDeletesTheListedRowsAndSignalsChanged() {
    service.addAll(listOf(input("a"), input("b"), input("c")))
    changes.clear()
    service.removeMany(listOf("a", "c"))
    assertEquals(listOf("b"), ids())
    assertEquals(listOf(GeofenceChange.CHANGED), changes)
  }

  @Test
  fun removeManyWithSomeMissingDeletesTheExistingOnesThenThrowsNotFoundWithCounts() {
    service.addAll(listOf(input("a"), input("b")))
    changes.clear()
    val e = error { service.removeMany(listOf("a", "x", "y")) }
    assertEquals("NOT_FOUND", e.code)
    assertEquals("deleted 1 of 3 geofences", e.message)
    assertEquals(listOf("b"), ids())
    assertEquals(listOf(GeofenceChange.CHANGED), changes)
  }

  @Test
  fun removeManyWithOnlyMissingIdentifiersThrowsWithoutSignalling() {
    val e = error { service.removeMany(listOf("x")) }
    assertEquals("deleted 0 of 1 geofences", e.message)
    assertTrue(changes.isEmpty())
  }

  @Test
  fun removeManyDedupesIdentifiersBeforeCounting() {
    service.add(input("a"))
    changes.clear()
    service.removeMany(listOf("a", "a", "a"))
    assertEquals(0, store.count())
    assertEquals(listOf(GeofenceChange.CHANGED), changes)
  }

  @Test
  fun removeManyCountsDistinctIdentifiersInTheNotFoundMessage() {
    service.add(input("a"))
    val e = error { service.removeMany(listOf("a", "a", "x")) }
    assertEquals("NOT_FOUND", e.code)
    assertEquals("deleted 1 of 2 geofences", e.message)
  }

  @Test
  fun getReturnsTheStoredRowAndThrowsNotFoundForAnUnknownIdentifier() {
    service.add(input("a"))
    assertEquals("a", service.get("a").definition.identifier)
    val e = error { service.get("b") }
    assertEquals("NOT_FOUND", e.code)
    assertEquals("geofence not found", e.message)
  }

  @Test
  fun listReturnsRowsInIdOrderAndExistsReportsPresence() {
    service.addAll(listOf(input("z"), input("a")))
    assertEquals(listOf("z", "a"), service.list().map { it.definition.identifier })
    assertTrue(service.exists("a"))
    assertFalse(service.exists("q"))
  }

  @Test
  fun resetStatesDelegatesOnceAndKeepsTheRows() {
    service.add(input("a"))
    store.seedState("a", 1, hits = 2, at = 7)
    service.resetStates()
    assertEquals(1, store.resetCalls)
    assertEquals(0, store.get("a")!!.entryState)
    assertEquals(2, store.get("a")!!.hits)
  }

  @Test
  fun aFailedWriteSurfacesTheStoreExceptionAndDoesNotSignal() {
    store.failWrites = true
    assertFailsWith<IllegalStateException> { service.add(input("a")) }
    assertFailsWith<IllegalStateException> { service.addAll(listOf(input("a"))) }
    assertTrue(changes.isEmpty())
  }

  @Test
  fun aThrowingCallbackDoesNotUndoTheWriteAndIsLogged() {
    val throwing = GeofenceService(store, { logs.add(it) }) { throw IllegalStateException("hook") }
    throwing.add(input("a"))
    assertEquals(listOf("a"), ids())
    throwing.removeMany(null)
    assertEquals(0, store.count())
    assertEquals(listOf("geofence change hook failed", "geofence change hook failed"), logs)
  }

  @Test
  fun payloadMapsAStoredRowToTheBridgeShape() {
    val def = GeofenceDefinition("a", 1.5, 2.5, 100.0, true, false, true, 30_000L, mapOf("k" to "v"))
    val payload = GeofencePayload.of(StoredGeofence(7, def, 0, 3, 1_700_000_000L))
    assertEquals(
      mapOf(
        "identifier" to "a", "latitude" to 1.5, "longitude" to 2.5, "radius" to 100.0,
        "notifyOnEntry" to true, "notifyOnExit" to false, "notifyOnDwell" to true,
        "loiteringDelay" to 30_000L, "extras" to mapOf("k" to "v"),
        "entryState" to 0, "hits" to 3, "stateUpdatedAt" to 1_700_000_000L,
      ),
      payload,
    )
  }

  @Test
  fun payloadReportsPendingExitAsInsideOmitsNullExtrasAndKeepsANullTimestamp() {
    val def = GeofenceDefinition("a", 0.0, 0.0, 5.0, false, false, false, 0L, null)
    val payload = GeofencePayload.of(StoredGeofence(1, def, 2, 0, null))
    assertEquals(1, payload["entryState"])
    assertFalse(payload.containsKey("extras"))
    assertTrue(payload.containsKey("stateUpdatedAt"))
    assertNull(payload["stateUpdatedAt"])
  }
}
