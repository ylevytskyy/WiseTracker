package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class QueueExecutor : SyncExecutor {
  val tasks = ArrayDeque<Runnable>()

  override fun execute(task: Runnable) {
    tasks.addLast(task)
  }

  fun runAll() {
    while (tasks.isNotEmpty()) tasks.removeFirst().run()
  }
}

private class FakeState : GeofenceStateProvider {
  override var enabled = true
  override var trackingMode = GeofenceTrackingMode.LOCATION
  override var proximityRadius = 1000.0
  var capacityValue = 20
  var epochValue = "e1"
  var maxRadius: Double? = null

  override fun capacity() = capacityValue

  override fun epoch() = epochValue

  override fun maxRegisterableRadius() = maxRadius
}

private class FakeStore : GeofenceStore {
  var rows = listOf<StoredGeofence>()
  var candidateCalls = 0
  var lastBoxes: List<LatLonRange> = emptyList()

  override fun count() = rows.size

  override fun all() = rows.sortedBy { it.id }

  override fun maxRadius() = rows.maxOfOrNull { it.definition.radius } ?: 0.0

  override fun candidates(boxes: List<LatLonRange>): List<StoredGeofence> {
    candidateCalls++
    lastBoxes = boxes
    return rows.filter { r ->
      r.entryState != 0 || boxes.any { r.definition.latitude in it.minLat..it.maxLat && r.definition.longitude in it.minLon..it.maxLon }
    }
  }
}

class GeofenceCoordinatorTest {
  private val exec = QueueExecutor()
  private val state = FakeState()
  private val store = FakeStore()
  private val registry = FakeGeofenceRegistry()
  private val native = FakeNativeGeofences()
  private val events = FakeGeofenceEvents()
  private val log = FakeGeofenceLog()
  private val coordinator = GeofenceCoordinator(exec, state, store, registry, GeofenceReconciler(registry, native, events, log), log)
  private val m = 180 / (Math.PI * 6_371_008.8) // degrees per metre

  private fun fix(northM: Double = 0.0, t: Long = 0, acc: Double = 10.0) = GeofenceFix(northM * m, 0.0, acc, t)

  @Test
  fun `a request returns without waiting for the evaluation`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.request(fix(), false)
    assertTrue(native.addCalls.isEmpty())
    exec.runAll()
    assertEquals(listOf(listOf(1L)), native.addCalls)
  }

  @Test
  fun `disabled does a silent cleanup`() {
    registry.seed(1, MonitoredState.ACTIVE)
    state.enabled = false
    coordinator.request(fix(), true)
    exec.runAll()
    assertTrue(registry.rows.isEmpty())
    assertTrue(events.events.isEmpty())
  }

  @Test
  fun `no fix and not useAll does not reconcile and keeps registrations`() {
    registry.seed(1, MonitoredState.ACTIVE)
    store.rows = listOf(sg(2))
    state.capacityValue = 5
    coordinator.request(null, true)
    exec.runAll()
    assertTrue(native.addCalls.isEmpty())
    assertTrue(native.removeCalls.isEmpty())
    assertEquals(MonitoredState.ACTIVE, registry.state(1))
  }

  @Test
  fun `a forced request skipped for no fix forces the evaluation of the next fix`() {
    // Relaunch: rows already match what the fix selects, but the launch evaluation was forced (decision 8).
    store.rows = listOf(sg(1, lat = 0.001))
    registry.seed(1, MonitoredState.ACTIVE)
    coordinator.request(null, true)
    exec.runAll()
    assertTrue(log.lines.none { it.startsWith("geofence reconcile") })
    coordinator.onFix(fix(0.0, 1_000))
    exec.runAll()
    assertEquals(1, log.lines.count { it.startsWith("geofence reconcile") })
    log.lines.clear()
    coordinator.onFix(fix(0.0, 70_000)) // the deferred force is spent: a later matching evaluation stays quiet
    exec.runAll()
    assertTrue(log.lines.none { it.startsWith("geofence reconcile") })
  }

  @Test
  fun `geofences mode with count within capacity registers all without a fix`() {
    state.trackingMode = GeofenceTrackingMode.GEOFENCES
    store.rows = listOf(sg(2, lat = 40.0), sg(1, lat = -40.0))
    coordinator.request(null, false)
    exec.runAll()
    assertEquals(listOf(listOf(1L, 2L)), native.addCalls)
    assertEquals(0, store.candidateCalls)
    assertEquals(listOf(listOf(1L, 2L) to emptyList<String>()), events.events)
  }

  @Test
  fun `geofences mode with count above capacity selects near the fix`() {
    state.trackingMode = GeofenceTrackingMode.GEOFENCES
    state.capacityValue = 1
    store.rows = listOf(sg(1, lat = 40.0), sg(2, lat = 0.001))
    coordinator.request(fix(), false)
    exec.runAll()
    assertEquals(listOf(listOf(2L)), native.addCalls)
  }

  @Test
  fun `registrations are kept when nothing changed and force is false`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.request(fix(), false)
    exec.runAll()
    native.addCalls.clear()
    events.events.clear()
    log.lines.clear()
    coordinator.request(fix(), false)
    exec.runAll()
    assertTrue(log.lines.none { it.startsWith("geofence reconcile") })
    assertTrue(events.events.isEmpty())
  }

  @Test
  fun `force reconciles even when the sets match`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.request(fix(), false)
    exec.runAll()
    log.lines.clear()
    coordinator.request(fix(), true)
    exec.runAll()
    assertEquals(1, log.lines.count { it.startsWith("geofence reconcile") })
  }

  @Test
  fun `requests coalesce keeping the newest fix and the OR of force`() {
    store.rows = listOf(sg(1, lat = 0.001), sg(2, lat = 1.0))
    coordinator.request(fix(0.0, 1), true)
    coordinator.request(fix(111_195.0, 2), false) // about 1 degree north, near geofence 2
    exec.runAll()
    // One evaluation (one add call), at the newest fix, forced.
    assertEquals(listOf(listOf(2L)), native.addCalls)
    assertEquals(1, store.candidateCalls)
  }

  @Test
  fun `a request arriving while one runs is evaluated afterwards`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.request(fix(), false)
    exec.runAll()
    store.rows = listOf(sg(1, lat = 0.001), sg(3, lat = 0.002))
    coordinator.request(fix(), false)
    coordinator.request(fix(), false)
    assertEquals(1, exec.tasks.size)
    exec.runAll()
    assertEquals(listOf(listOf(1L), listOf(3L)), native.addCalls)
  }

  @Test
  fun `onFix of 1800 metres in 30 seconds triggers an evaluation`() {
    store.rows = listOf(sg(1, lat = 0.0), sg(2, lat = 0.0162, radius = 50.0))
    coordinator.onFix(fix(0.0, 1_000))
    exec.runAll()
    assertEquals(listOf(listOf(1L)), native.addCalls)
    native.addCalls.clear()
    store.rows = store.rows + sg(3, lat = 0.0162)
    coordinator.onFix(fix(1800.0, 31_000))
    exec.runAll()
    assertEquals(listOf(listOf(2L, 3L)), native.addCalls)
  }

  @Test
  fun `onFix 59 seconds and a short move does not trigger`() {
    store.rows = listOf(sg(1, lat = 0.0))
    coordinator.onFix(fix(0.0, 1_000))
    exec.runAll()
    native.addCalls.clear()
    store.rows = store.rows + sg(2, lat = 0.0)
    coordinator.onFix(fix(10.0, 60_000))
    exec.runAll()
    assertTrue(native.addCalls.isEmpty())
  }

  @Test
  fun `stopAndReset clears with one empty event and makes the next fix evaluate`() {
    store.rows = listOf(sg(1, lat = 0.0))
    coordinator.onFix(fix(0.0, 1_000))
    exec.runAll()
    events.events.clear()
    coordinator.stopAndReset()
    exec.runAll()
    assertTrue(registry.rows.isEmpty())
    assertEquals(listOf(emptyList<Long>() to emptyList<String>()), events.events)
    native.addCalls.clear()
    coordinator.onFix(fix(0.0, 2_000)) // no movement and under 60 s, but the last evaluation was reset
    exec.runAll()
    assertEquals(listOf(listOf(1L)), native.addCalls)
  }

  @Test
  fun `removeAll clears with one empty event`() {
    registry.seed(1, MonitoredState.ACTIVE)
    coordinator.removeAll()
    exec.runAll()
    assertTrue(registry.rows.isEmpty())
    assertEquals(listOf(emptyList<Long>() to emptyList<String>()), events.events)
  }

  @Test
  fun `the box query uses search radius plus the largest stored radius`() {
    store.rows = listOf(sg(1, lat = 0.0, radius = 4000.0))
    coordinator.request(fix(acc = 100.0), false)
    exec.runAll()
    val box = store.lastBoxes.single()
    val expectedHalfLat = (1000.0 + 100.0 + 4000.0) * m
    assertEquals(expectedHalfLat, box.maxLat - 0.0, 1e-6)
  }

  @Test
  fun `coalescing ORs force so a later non-forced request still reconciles matching sets`() {
    store.rows = listOf(sg(1, lat = 0.001))
    registry.seed(1, MonitoredState.ACTIVE)
    coordinator.request(fix(0.0, 1), true)
    coordinator.request(fix(0.0, 2), false)
    exec.runAll()
    assertEquals(1, log.lines.count { it.startsWith("geofence reconcile") })
  }

  @Test
  fun `an unusable fix is not remembered as the last fix`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.onFix(GeofenceFix(0.0, 0.0, 0.0, 1_000))
    coordinator.onFix(GeofenceFix(95.0, 0.0, 10.0, 2_000))
    coordinator.onFix(GeofenceFix(Double.NaN, 0.0, 10.0, 3_000))
    coordinator.onFix(GeofenceFix(0.0, 0.0, Double.NaN, 3_500))
    coordinator.request(null, true)
    exec.runAll()
    assertTrue(native.addCalls.isEmpty())

    coordinator.onFix(fix(0.0, 4_000))
    exec.runAll()
    assertEquals(listOf(listOf(1L)), native.addCalls)
    native.addCalls.clear()
    coordinator.onFix(GeofenceFix(0.0, 0.0, -1.0, 5_000))
    store.rows = listOf(sg(1, lat = 0.001), sg(2, lat = 0.002))
    coordinator.request(null, false)
    exec.runAll()
    assertEquals(listOf(listOf(2L)), native.addCalls)
  }

  @Test
  fun `an unusable explicit fix passed to a request falls back to the last fix`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.onFix(fix(0.0, 4_000))
    exec.runAll()
    native.addCalls.clear()
    store.rows = listOf(sg(1, lat = 0.001), sg(2, lat = 0.002))
    coordinator.request(GeofenceFix(Double.NaN, 0.0, 10.0, 5_000), false)
    exec.runAll()
    assertEquals(listOf(listOf(2L)), native.addCalls)
  }

  @Test
  fun `an Error from a port does not wedge later requests`() {
    store.rows = listOf(sg(1, lat = 0.001))
    native.addThrows = AssertionError("boom")
    coordinator.request(fix(), false)
    try {
      exec.runAll()
    } catch (_: AssertionError) {}
    native.addThrows = null
    coordinator.request(fix(), false)
    exec.runAll()
    assertEquals(MonitoredState.ACTIVE, registry.state(1))
  }

  @Test
  fun `a stopAndReset queued after onFix runs after its evaluation`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.onFix(fix(0.0, 1_000))
    coordinator.stopAndReset()
    exec.runAll()
    assertEquals(listOf(listOf(1L) to emptyList<String>(), emptyList<Long>() to emptyList<String>()), events.events)
    assertTrue(registry.rows.isEmpty())
  }

  @Test
  fun `stopAndReset runs beforeClear before any native removal`() {
    registry.seed(1, MonitoredState.ACTIVE)
    val removalsSeen = mutableListOf<Int>()
    coordinator.stopAndReset { removalsSeen.add(native.removeCalls.size) }
    exec.runAll()
    assertEquals(listOf(0), removalsSeen)
    assertEquals(1, native.removeCalls.size)
    assertEquals(listOf(emptyList<Long>() to emptyList<String>()), events.events)
  }

  @Test
  fun `a throwing beforeClear still clears everything and the worker survives`() {
    registry.seed(1, MonitoredState.ACTIVE)
    coordinator.stopAndReset { throw IllegalStateException("boom") }
    exec.runAll()
    assertTrue(registry.rows.isEmpty())
    assertEquals(1, events.events.size)
    assertTrue(log.lines.any { it.startsWith("geofence task failed") })
    store.rows = listOf(sg(2, lat = 0.001))
    coordinator.request(fix(), false)
    exec.runAll()
    assertEquals(listOf(listOf(2L)), native.addCalls)
  }

  @Test
  fun `stopAndReset forgets the last evaluation so the next close fix evaluates again`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.onFix(fix(t = 0))
    exec.runAll()
    coordinator.stopAndReset()
    exec.runAll()
    native.addCalls.clear()
    coordinator.onFix(fix(t = 1_000))
    exec.runAll()
    assertEquals(listOf(listOf(1L)), native.addCalls)
  }

  @Test
  fun `a candidate over the maximum registerable radius is logged once per id`() {
    state.maxRadius = 150.0
    store.rows = listOf(sg(1, lat = 0.001, radius = 500.0), sg(2, lat = 0.001, radius = 100.0))
    coordinator.request(fix(), true)
    exec.runAll()
    coordinator.request(fix(), true)
    exec.runAll()
    assertEquals(listOf("geofence radius too large: id=1"), log.lines.filter { it.contains("radius too large") })
    assertEquals(listOf(listOf(2L)), native.addCalls)
  }

  @Test
  fun `a too large geofence is logged once in geofences mode too`() {
    state.maxRadius = 150.0
    state.trackingMode = GeofenceTrackingMode.GEOFENCES
    store.rows = listOf(sg(1, lat = 0.001, radius = 500.0))
    coordinator.request(fix(), true)
    exec.runAll()
    coordinator.request(fix(), true)
    exec.runAll()
    assertEquals(1, log.lines.count { it == "geofence radius too large: id=1" })
  }
}


private class RecordingService(store: FakeTransitionStore, val order: MutableList<String>, val probe: () -> Int, val checkProbe: () -> Int = { 0 }) :
  GeofenceTransitionService(store, RecordingTransitionEvents(), FakeFreshFixPort(), { GeofenceRecordContext(ConfigNormalizer.defaults(ConfigPlatform.ANDROID), true, false, 0.0) }, DwellMode.NATIVE, { true }, { 0L }, {}, FakeGeofenceLog()) {
  override fun onFix(fix: GeofenceFix) {
    order.add("onFix:evaluations=" + probe())
  }

  override fun check() {
    order.add("check:skips=" + checkProbe())
  }

  override fun onStopped() {
    order.add("onStopped")
  }

  var lastSettled: (() -> Unit)? = null
  val registered = mutableListOf<List<Long>>()

  override fun onTransition(t: GeofenceNativeTransition, settled: () -> Unit) {
    order.add("onTransition")
    lastSettled = settled
  }

  override fun onRegistered(ids: List<Long>) {
    registered.add(ids)
  }
}

class GeofenceCoordinatorTransitionsTest {
  private val exec = QueueExecutor()
  private val state = FakeState()
  private val store = FakeStore()
  private val registry = FakeGeofenceRegistry()
  private val log = FakeGeofenceLog()
  private val order = mutableListOf<String>()
  private val service = RecordingService(FakeTransitionStore(), order, { store.candidateCalls }, { log.lines.count { it.contains("evaluation skipped") } })
  private val coordinator =
    GeofenceCoordinator(exec, state, store, registry, GeofenceReconciler(registry, FakeNativeGeofences(), FakeGeofenceEvents(), log), log, service)

  @Test
  fun `a fix runs the transition service before the evaluation`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.onFix(GeofenceFix(0.0, 0.0, 10.0, 0, 5))
    exec.runAll()
    assertEquals(listOf("onFix:evaluations=0"), order)
    assertEquals(1, store.candidateCalls)
  }

  @Test
  fun `stopAndReset runs onStopped after beforeClear`() {
    coordinator.stopAndReset { order.add("beforeClear") }
    exec.runAll()
    assertEquals(listOf("beforeClear", "onStopped"), order)
  }

  @Test
  fun `a forced request from the runtime checks transitions first`() {
    GeofenceRuntime(coordinator) {}.onForce()
    exec.runAll()
    assertEquals(listOf("check:skips=0"), order)
    assertTrue(log.lines.any { it.contains("evaluation skipped") })
  }

  @Test
  fun `a native transition reaches the service on the executor`() {
    coordinator.onTransition(GeofenceNativeTransition(listOf("x"), TAction.ENTER, null, 0))
    assertTrue(order.isEmpty())
    exec.runAll()
    assertEquals(listOf("onTransition"), order)
  }

  @Test
  fun `the done callback is handed to the service and runs once however often it is called`() {
    var done = 0
    coordinator.onTransition(GeofenceNativeTransition(listOf("x"), TAction.ENTER, null, 0)) { done++ }
    exec.runAll()
    assertEquals(0, done)
    service.lastSettled!!()
    service.lastSettled!!()
    assertEquals(1, done)
  }

  @Test
  fun `onRegistered gets exactly the ids registered by that evaluation`() {
    store.rows = listOf(sg(1, lat = 0.001), sg(2, lat = 0.002))
    coordinator.request(GeofenceFix(0.0, 0.0, 10.0, 0, 5), true)
    exec.runAll()
    assertEquals(listOf(listOf(1L, 2L)), service.registered)
    store.rows = store.rows + sg(3, lat = 0.003)
    coordinator.request(GeofenceFix(0.0, 0.0, 10.0, 0, 6), true)
    exec.runAll()
    assertEquals(listOf(listOf(1L, 2L), listOf(3L)), service.registered)
    coordinator.request(GeofenceFix(0.0, 0.0, 10.0, 0, 7), true)
    exec.runAll()
    assertEquals(2, service.registered.size)
  }

  @Test
  fun `onRegistered also gets a row re-added under a new epoch`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.request(GeofenceFix(0.0, 0.0, 10.0, 0, 5), true)
    exec.runAll()
    state.epochValue = "e2"
    coordinator.request(GeofenceFix(0.0, 0.0, 10.0, 0, 6), false)
    exec.runAll()
    assertEquals(listOf(listOf(1L), listOf(1L)), service.registered)
  }

  @Test
  fun `onRegistered runs after the registration is confirmed`() {
    store.rows = listOf(sg(1, lat = 0.001))
    coordinator.request(GeofenceFix(0.0, 0.0, 10.0, 0, 5), true)
    exec.runAll()
    assertEquals(listOf(listOf(1L)), service.registered)
    assertEquals(MonitoredState.ACTIVE, registry.state(1))
  }
}

class GeofenceCoordinatorWithoutServiceTest {
  @Test
  fun `a transition without a service still finishes the caller`() {
    val exec = QueueExecutor()
    val log = FakeGeofenceLog()
    val registry = FakeGeofenceRegistry()
    val c = GeofenceCoordinator(exec, FakeState(), FakeStore(), registry, GeofenceReconciler(registry, FakeNativeGeofences(), FakeGeofenceEvents(), log), log)
    var done = 0
    c.onTransition(GeofenceNativeTransition(listOf("x"), TAction.ENTER, null, 0)) { done++ }
    assertEquals(1, done)
  }

  @Test
  fun `a service that throws still finishes the caller once`() {
    val exec = QueueExecutor()
    val log = FakeGeofenceLog()
    val registry = FakeGeofenceRegistry()
    val order = mutableListOf<String>()
    val boom =
      object : GeofenceTransitionService(FakeTransitionStore(), RecordingTransitionEvents(), FakeFreshFixPort(), { GeofenceRecordContext(ConfigNormalizer.defaults(ConfigPlatform.ANDROID), true, false, 0.0) }, DwellMode.NATIVE, { true }, { 0L }, {}, FakeGeofenceLog()) {
        override fun onTransition(t: GeofenceNativeTransition, settled: () -> Unit) {
          throw IllegalStateException("x")
        }
      }
    val c = GeofenceCoordinator(exec, FakeState(), FakeStore(), registry, GeofenceReconciler(registry, FakeNativeGeofences(), FakeGeofenceEvents(), log), log, boom)
    var done = 0
    c.onTransition(GeofenceNativeTransition(listOf("x"), TAction.ENTER, null, 0)) { done++ }
    exec.runAll()
    assertEquals(1, done)
    assertTrue(order.isEmpty())
  }
}
