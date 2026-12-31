package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeOsClient : GeofenceOsClient {
  val addCalls = mutableListOf<List<Long>>()
  val removeCalls = mutableListOf<List<String>>()
  var onAdd: (List<StoredGeofence>) -> OsAddResult = { OsAddResult.OK }
  var onRemove: (List<String>) -> Boolean = { true }

  override fun add(geofences: List<StoredGeofence>): OsAddResult {
    addCalls.add(geofences.map { it.id })
    return onAdd(geofences)
  }

  override fun remove(requestIds: List<String>): Boolean {
    removeCalls.add(requestIds)
    return onRemove(requestIds)
  }
}

class ClientBackedGeofencePortTest {
  private val client = FakeOsClient()
  private val log = FakeGeofenceLog()
  private var tooMany = 0
  private val port = ClientBackedGeofencePort(client, { tooMany++ }, log)
  private val three = listOf(sg(1), sg(2), sg(3))

  @Test
  fun `a batch that succeeds adds every geofence with one OS call`() {
    assertEquals(setOf(1L, 2L, 3L), port.add(three))
    assertEquals(listOf(listOf(1L, 2L, 3L)), client.addCalls)
    assertEquals(0, tooMany)
  }

  @Test
  fun `a failed batch falls back to one call per geofence and reports the ones that worked`() {
    client.onAdd = { list -> if (list.size > 1 || list[0].id == 2L) OsAddResult.FAILED else OsAddResult.OK }
    assertEquals(setOf(1L, 3L), port.add(three))
    assertEquals(listOf(listOf(1L, 2L, 3L), listOf(1L), listOf(2L), listOf(3L)), client.addCalls)
    assertEquals(0, tooMany)
  }

  @Test
  fun `too many on a geofence calls onTooMany once and returns the partial set`() {
    val four = three + sg(4)
    client.onAdd = { list -> if (list.size > 1 || list[0].id >= 3L) OsAddResult.TOO_MANY else OsAddResult.OK }
    assertEquals(setOf(1L, 2L), port.add(four))
    assertEquals(1, tooMany)
    assertEquals(listOf(listOf(1L, 2L, 3L, 4L), listOf(1L), listOf(2L), listOf(3L)), client.addCalls)
  }

  @Test
  fun `a single geofence that is refused for too many calls onTooMany once without a repeat call`() {
    client.onAdd = { OsAddResult.TOO_MANY }
    assertEquals(emptySet(), port.add(listOf(sg(1))))
    assertEquals(1, tooMany)
    assertEquals(listOf(listOf(1L)), client.addCalls)
  }

  @Test
  fun `a single geofence that fails is not retried and is not added`() {
    client.onAdd = { OsAddResult.FAILED }
    assertEquals(emptySet(), port.add(listOf(sg(1))))
    assertEquals(listOf(listOf(1L)), client.addCalls)
    assertEquals(0, tooMany)
  }

  @Test
  fun `a timeout in the batch is an unknown outcome and throws`() {
    client.onAdd = { throw java.util.concurrent.TimeoutException("10 s") }
    assertFailsWith<java.util.concurrent.TimeoutException> { port.add(three) }
    assertEquals(0, tooMany)
  }

  @Test
  fun `a timeout in the per geofence fallback throws too`() {
    client.onAdd = { list -> if (list.size > 1) OsAddResult.FAILED else throw java.util.concurrent.TimeoutException("10 s") }
    assertFailsWith<java.util.concurrent.TimeoutException> { port.add(three) }
  }

  @Test
  fun `adding nothing makes no OS call`() {
    assertEquals(emptySet(), port.add(emptyList()))
    assertTrue(client.addCalls.isEmpty())
  }

  @Test
  fun `a batch removal that succeeds confirms every request id with one call`() {
    val ids = listOf("wisetracker.geofence.1", "wisetracker.geofence.2")
    assertEquals(ids.toSet(), port.remove(ids))
    assertEquals(listOf(ids), client.removeCalls)
  }

  @Test
  fun `a failed batch removal falls back to one call per id and confirms the ones that worked`() {
    val ids = listOf("wisetracker.geofence.1", "wisetracker.geofence.2", "wisetracker.geofence.3")
    client.onRemove = { list -> list.size == 1 && list[0] != "wisetracker.geofence.2" }
    assertEquals(setOf("wisetracker.geofence.1", "wisetracker.geofence.3"), port.remove(ids))
    assertEquals(listOf(ids) + ids.map { listOf(it) }, client.removeCalls)
  }

  @Test
  fun `a failed removal of a single id is not repeated`() {
    client.onRemove = { false }
    assertEquals(emptySet(), port.remove(listOf("wisetracker.geofence.1")))
    assertEquals(1, client.removeCalls.size)
  }

  @Test
  fun `a timeout in a removal throws`() {
    client.onRemove = { throw java.util.concurrent.TimeoutException("10 s") }
    assertFailsWith<java.util.concurrent.TimeoutException> { port.remove(listOf("wisetracker.geofence.1")) }
  }

  @Test
  fun `removing nothing makes no OS call`() {
    assertEquals(emptySet(), port.remove(emptyList()))
    assertTrue(client.removeCalls.isEmpty())
  }

  @Test
  fun `log lines carry ids and counts and never an identifier`() {
    client.onAdd = { list -> if (list.size > 1) OsAddResult.FAILED else OsAddResult.TOO_MANY }
    port.add(listOf(sg(1, identifier = "home-secret"), sg(2, identifier = "work-secret")))
    client.onRemove = { false }
    port.remove(listOf("wisetracker.geofence.1", "wisetracker.geofence.2"))
    assertTrue(log.lines.isNotEmpty())
    assertFalse(log.lines.any { it.contains("secret") }, "lines: ${log.lines}")
  }
}

class LoweredCapacityTest {
  private val registry = FakeGeofenceRegistry()
  private val log = FakeGeofenceLog()

  @Test
  fun `a fresh instance has the full Android capacity`() {
    assertEquals(96, LoweredCapacity(registry, log).capacity())
  }

  @Test
  fun `after too many the capacity becomes the registered count and a fresh instance is back to 96`() {
    for (id in 1L..38L) registry.seed(id, MonitoredState.ACTIVE)
    registry.seed(100, MonitoredState.REMOVING)
    registry.seed(101, MonitoredState.REMOVING)
    for (id in 200L..202L) registry.seed(id, MonitoredState.ADDING)
    val capacity = LoweredCapacity(registry, log)
    capacity.lowerAfterTooMany()
    assertEquals(40, capacity.capacity())
    assertEquals(96, LoweredCapacity(registry, log).capacity())
    assertEquals(listOf("geofence capacity lowered: 40"), log.lines)
  }
}

class RuntimeGeofenceEventsTest {
  @Test
  fun `a change is emitted as geofenceschange with full objects on and identifiers off`() {
    val seen = mutableListOf<Pair<String, Any?>>()
    val events = RuntimeGeofenceEvents { name, payload -> seen.add(name to payload) }
    val row = sg(1, lat = 1.5, lon = 2.5, radius = 80.0, identifier = "home")
    events.geofencesChange(listOf(row), listOf("old"))
    val expected: Any? = mapOf("on" to listOf(GeofencePayload.of(row)), "off" to listOf("old"))
    assertEquals(listOf<Pair<String, Any?>>("geofenceschange" to expected), seen)
  }

  @Test
  fun `an empty change is emitted with empty lists`() {
    val seen = mutableListOf<Pair<String, Any?>>()
    RuntimeGeofenceEvents { name, payload -> seen.add(name to payload) }.geofencesChange(emptyList(), emptyList())
    val expected: Any? = mapOf("on" to emptyList<Any?>(), "off" to emptyList<String>())
    assertEquals(listOf<Pair<String, Any?>>("geofenceschange" to expected), seen)
  }
}
