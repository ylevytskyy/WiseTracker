package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GeofenceReconcilerTest {
  private val registry = FakeGeofenceRegistry()
  private val native = FakeNativeGeofences()
  private val events = FakeGeofenceEvents()
  private val log = FakeGeofenceLog()
  private val reconciler = GeofenceReconciler(registry, native, events, log)

  private fun desired(n: Int) = (1L..n).map { sg(it) }

  @Test
  fun `adds everything on first reconcile and reports it in one event`() {
    val failed = reconciler.reconcile(desired(3), "e1", 20, true)
    assertFalse(failed)
    assertEquals(listOf(listOf(1L, 2L, 3L)), native.addCalls)
    assertEquals(setOf(MonitoredState.ACTIVE), registry.rows.values.map { it.state }.toSet())
    assertEquals(listOf(listOf(1L, 2L, 3L) to emptyList<String>()), events.events)
  }

  @Test
  fun `saves the adding rows before calling the native add`() {
    registry.calls.clear()
    val order = mutableListOf<String>()
    val spyNative =
      object : NativeGeofencePort {
        override fun add(list: List<StoredGeofence>): Set<Long> {
          order.add("native.add after " + registry.calls.first())
          return list.map { it.id }.toSet()
        }

        override fun remove(requestIds: List<String>): Set<String> = requestIds.toSet()
      }
    GeofenceReconciler(registry, spyNative, events, log).reconcile(desired(2), "e1", 20, true)
    assertEquals(listOf("native.add after saveAdding:[1, 2]"), order)
  }

  @Test
  fun `one of twenty adds failing reports nineteen and the next reconcile retries it`() {
    native.failAdd.add(7)
    val failed = reconciler.reconcile(desired(20), "e1", 20, true)
    assertTrue(failed)
    assertEquals(19, events.events.single().first.size)
    assertFalse(7L in events.events.single().first)
    assertEquals(null, registry.state(7))
    assertEquals(19, registry.rows.size)

    native.failAdd.clear()
    native.addCalls.clear()
    reconciler.reconcile(desired(20), "e1", 20, true)
    assertEquals(listOf(listOf(7L)), native.addCalls)
    assertEquals(listOf(7L), events.events.last().first)
    assertEquals(20, registry.rows.size)
  }

  @Test
  fun `a crash after saveAdding retries the adding row first and never exceeds capacity`() {
    for (id in 1L..19L) registry.seed(id, MonitoredState.ACTIVE)
    registry.seed(20, MonitoredState.ADDING) // saveAdding happened, native.add never did
    reconciler.reconcile(desired(20), "e1", 20, true)
    assertEquals(listOf(listOf(20L)), native.addCalls)
    assertEquals(20, registry.rows.size)

    // And with a full registry plus an adding row, a fresh geofence is not added.
    val r2 = FakeGeofenceRegistry()
    val n2 = FakeNativeGeofences()
    r2.seed(1, MonitoredState.ACTIVE)
    r2.seed(2, MonitoredState.ACTIVE)
    r2.seed(3, MonitoredState.ADDING)
    GeofenceReconciler(r2, n2, FakeGeofenceEvents(), log).reconcile(listOf(sg(4), sg(1), sg(2), sg(3)), "e1", 3, true)
    // Id 4 is fresh but there is no free slot: only the interrupted add is retried.
    assertEquals(listOf(listOf(3L)), n2.addCalls)
    assertEquals(3, r2.rows.size)
  }

  @Test
  fun `an epoch change removes and re-adds every geofence`() {
    for (id in 1L..3L) registry.seed(id, MonitoredState.ACTIVE, epoch = "old")
    reconciler.reconcile(desired(3), "new", 20, true)
    assertEquals(listOf(listOf("wisetracker.geofence.1", "wisetracker.geofence.2", "wisetracker.geofence.3")), native.removeCalls)
    assertEquals(listOf(listOf(1L, 2L, 3L)), native.addCalls)
    assertEquals(setOf("new"), registry.rows.values.map { it.epoch }.toSet())
    assertEquals(setOf(MonitoredState.ACTIVE), registry.rows.values.map { it.state }.toSet())
    assertTrue(events.events.isEmpty()) // the set the app sees did not change
  }

  @Test
  fun `a replaced geofence with a new id and the same identifier is in on and off`() {
    registry.seed(1, MonitoredState.ACTIVE, identifier = "home")
    reconciler.reconcile(listOf(sg(2, identifier = "home")), "e1", 20, true)
    assertEquals(listOf(listOf(2L) to listOf("home")), events.events)
    assertEquals(listOf(2L), registry.rows.keys.toList())
  }

  @Test
  fun `nothing changed emits no event and makes no native call`() {
    for (id in 1L..3L) registry.seed(id, MonitoredState.ACTIVE)
    reconciler.reconcile(desired(3), "e1", 20, true)
    assertTrue(events.events.isEmpty())
    assertTrue(native.addCalls.isEmpty())
    assertTrue(native.removeCalls.isEmpty())
  }

  @Test
  fun `a geofence no longer desired is removed and reported in off`() {
    for (id in 1L..3L) registry.seed(id, MonitoredState.ACTIVE)
    reconciler.reconcile(listOf(sg(1), sg(3)), "e1", 20, true)
    assertEquals(listOf(emptyList<Long>() to listOf("g2")), events.events)
    assertEquals(listOf(1L, 3L), registry.rows.keys.toList())
  }

  @Test
  fun `a failed removal stays removing, is not in off, and is retried next time`() {
    for (id in 1L..2L) registry.seed(id, MonitoredState.ACTIVE)
    native.failRemove.add(2)
    val failed = reconciler.reconcile(listOf(sg(1)), "e1", 20, true)
    assertTrue(failed)
    assertEquals(MonitoredState.REMOVING, registry.state(2))
    assertTrue(events.events.isEmpty())

    native.failRemove.clear()
    native.removeCalls.clear()
    reconciler.reconcile(listOf(sg(1)), "e1", 20, true)
    assertEquals(listOf(listOf("wisetracker.geofence.2")), native.removeCalls)
    assertEquals(null, registry.state(2))
    assertEquals(listOf(emptyList<Long>() to listOf("g2")), events.events)
  }

  @Test
  fun `a throwing native add is an unknown outcome so the rows stay adding and are retried first`() {
    native.throwOnAdd = true
    val failed = reconciler.reconcile(desired(3), "e1", 2, true)
    assertTrue(failed)
    assertEquals(listOf(1L, 2L), registry.rows.keys.toList())
    assertEquals(setOf(MonitoredState.ADDING), registry.rows.values.map { it.state }.toSet())
    assertTrue(registry.calls.none { it.startsWith("delete") })
    assertTrue(events.events.isEmpty())

    native.throwOnAdd = false
    native.addCalls.clear()
    reconciler.reconcile(desired(3), "e1", 2, true)
    // The two interrupted adds are retried; id 3 gets no slot because they still hold theirs.
    assertEquals(listOf(listOf(1L, 2L)), native.addCalls)
    assertEquals(setOf(MonitoredState.ACTIVE), registry.rows.values.map { it.state }.toSet())
    assertEquals(listOf(listOf(1L, 2L) to emptyList<String>()), events.events)
  }

  @Test
  fun `ids missing from a returned add set are deleted while a throw would keep them`() {
    native.failAdd.add(2)
    assertTrue(reconciler.reconcile(desired(2), "e1", 20, true))
    assertEquals(listOf(1L), registry.rows.keys.toList())
  }

  @Test
  fun `an interrupt inside the native add restores the interrupt flag`() {
    native.addThrows = InterruptedException("stop")
    try {
      reconciler.reconcile(desired(1), "e1", 20, true)
      assertTrue(Thread.currentThread().isInterrupted)
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun `an interrupt inside the native remove restores the interrupt flag`() {
    registry.seed(1, MonitoredState.ACTIVE)
    native.removeThrows = InterruptedException("stop")
    try {
      reconciler.clearAll(false)
      assertTrue(Thread.currentThread().isInterrupted)
    } finally {
      Thread.interrupted()
    }
  }

  @Test
  fun `clearAll on an empty registry emits exactly one empty event`() {
    reconciler.clearAll(true)
    assertEquals(listOf(emptyList<Long>() to emptyList<String>()), events.events)
    assertTrue(native.removeCalls.isEmpty())
  }

  @Test
  fun `a throwing native remove leaves rows removing`() {
    registry.seed(1, MonitoredState.ACTIVE)
    native.throwOnRemove = true
    assertTrue(reconciler.reconcile(emptyList(), "e1", 20, true))
    assertEquals(MonitoredState.REMOVING, registry.state(1))
    assertTrue(events.events.isEmpty())
  }

  @Test
  fun `fresh adds are limited to the free slots`() {
    registry.seed(1, MonitoredState.ACTIVE)
    reconciler.reconcile(desired(5), "e1", 3, true)
    assertEquals(listOf(listOf(2L, 3L)), native.addCalls)
    assertEquals(3, registry.rows.size)
  }

  @Test
  fun `emitEvents false emits nothing but still reconciles`() {
    reconciler.reconcile(desired(2), "e1", 20, false)
    assertEquals(2, registry.rows.size)
    assertTrue(events.events.isEmpty())
  }

  @Test
  fun `clearAll removes everything and emits exactly one empty event`() {
    for (id in 1L..3L) registry.seed(id, MonitoredState.ACTIVE)
    reconciler.clearAll(true)
    assertTrue(registry.rows.isEmpty())
    assertEquals(listOf(emptyList<Long>() to emptyList<String>()), events.events)
  }

  @Test
  fun `clearAll emits one empty event even when a removal fails and keeps the row removing`() {
    for (id in 1L..3L) registry.seed(id, MonitoredState.ACTIVE)
    native.failRemove.add(2)
    assertTrue(reconciler.clearAll(true))
    assertEquals(listOf(2L), registry.rows.keys.toList())
    assertEquals(MonitoredState.REMOVING, registry.state(2))
    assertEquals(listOf(emptyList<Long>() to emptyList<String>()), events.events)
  }

  @Test
  fun `clearAll without emitEmpty is silent`() {
    registry.seed(1, MonitoredState.ACTIVE)
    reconciler.clearAll(false)
    assertTrue(events.events.isEmpty())
    assertTrue(registry.rows.isEmpty())
  }

  @Test
  fun `log lines carry only ids, request ids and counts`() {
    registry.seed(1, MonitoredState.ACTIVE, identifier = "secret-home")
    reconciler.reconcile(listOf(sg(2, identifier = "secret-work")), "e1", 20, true)
    assertTrue(log.lines.none { "secret" in it })
  }
}
