package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class RtQueue : SyncExecutor {
  private val tasks = ArrayDeque<Runnable>()

  override fun execute(task: Runnable) {
    tasks.addLast(task)
  }

  fun runAll() {
    while (tasks.isNotEmpty()) tasks.removeFirst().run()
  }
}

private class RtState : GeofenceStateProvider {
  override var enabled = true
  override var trackingMode = GeofenceTrackingMode.LOCATION
  override var proximityRadius = 1000.0

  override fun capacity() = 20

  override fun epoch() = "e1"

  override fun maxRegisterableRadius(): Double? = null
}

private class RtStore : GeofenceStore {
  var rows = listOf<StoredGeofence>()

  override fun count() = rows.size

  override fun all() = rows

  override fun maxRadius() = rows.maxOfOrNull { it.definition.radius } ?: 0.0

  override fun candidates(boxes: List<LatLonRange>) = rows
}

class GeofenceRuntimeTest {
  private val queue = RtQueue()
  private val store = RtStore()
  private val registry = FakeGeofenceRegistry()
  private val native = FakeNativeGeofences()
  private val events = FakeGeofenceEvents()
  private val log = FakeGeofenceLog()
  private val order = mutableListOf<String>()
  private val coordinator = GeofenceCoordinator(queue, RtState(), store, registry, GeofenceReconciler(registry, native, events, log), log)
  private val runtime = GeofenceRuntime(coordinator) { order.add("reset:removeCalls=${native.removeCalls.size}") }

  private fun reconcileLines() = log.lines.count { it.startsWith("geofence reconcile:") }

  @Test
  fun onFixFeedsTheCoordinatorsTriggerRule() {
    store.rows = listOf(sg(1, lat = 0.001))
    runtime.onFix(GeofenceFix(0.0, 0.0, 10.0, 1_000L))
    queue.runAll()
    assertEquals(listOf(listOf(1L)), native.addCalls)
  }

  @Test
  fun onForceQueuesAForcedEvaluationWithNoNewFix() {
    store.rows = listOf(sg(1, lat = 0.001))
    runtime.onFix(GeofenceFix(0.0, 0.0, 10.0, 1_000L))
    queue.runAll()
    assertEquals(1, reconcileLines())
    runtime.onForce()
    queue.runAll()
    assertEquals(2, reconcileLines())
  }

  @Test
  fun aChangedStoreWriteForcesAnEvaluation() {
    store.rows = listOf(sg(1, lat = 0.001))
    runtime.onFix(GeofenceFix(0.0, 0.0, 10.0, 1_000L))
    queue.runAll()
    runtime.handle(GeofenceChange.CHANGED)
    queue.runAll()
    assertEquals(2, reconcileLines())
  }

  @Test
  fun removedAllClearsEveryRegistrationAndEmitsOneEmptyChange() {
    registry.seed(1, MonitoredState.ACTIVE)
    registry.seed(2, MonitoredState.ACTIVE)
    runtime.handle(GeofenceChange.REMOVED_ALL)
    queue.runAll()
    assertTrue(registry.rows.isEmpty())
    assertEquals(listOf(listOf("wisetracker.geofence.1", "wisetracker.geofence.2")), native.removeCalls)
    assertEquals(listOf(emptyList<Long>() to emptyList<String>()), events.events)
  }

  @Test
  fun onStoppedResetsStatesBeforeClearingAndEmitsOneEmptyChange() {
    registry.seed(1, MonitoredState.ACTIVE)
    runtime.onStopped()
    queue.runAll()
    assertEquals(listOf("reset:removeCalls=0"), order)
    assertTrue(registry.rows.isEmpty())
    assertEquals(listOf(emptyList<Long>() to emptyList<String>()), events.events)
  }
}
