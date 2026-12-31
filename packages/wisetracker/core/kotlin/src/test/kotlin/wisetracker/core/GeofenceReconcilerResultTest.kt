package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GeofenceReconcilerResultTest {
  private val registry = FakeGeofenceRegistry()
  private val native = FakeNativeGeofences()
  private val log = FakeGeofenceLog()
  private val events = FakeGeofenceEvents()
  private val reconciler = GeofenceReconciler(registry, native, events, log)

  private fun desired(vararg ids: Long) = ids.map { sg(it) }

  @Test
  fun `the result lists the ids registered by this call`() {
    val r = reconciler.reconcileWithResult(desired(1, 2), "e1", 20, true)
    assertFalse(r.failed)
    assertEquals(listOf(1L, 2L), r.registeredIds)
  }

  @Test
  fun `ids that were already registered are not listed again`() {
    reconciler.reconcileWithResult(desired(1, 2), "e1", 20, true)
    val r = reconciler.reconcileWithResult(desired(1, 2, 3), "e1", 20, true)
    assertEquals(listOf(3L), r.registeredIds)
    assertTrue(reconciler.reconcileWithResult(desired(1, 2, 3), "e1", 20, true).registeredIds.isEmpty())
  }

  @Test
  fun `a refused add is failed and not listed`() {
    native.failAdd.add(2)
    val r = reconciler.reconcileWithResult(desired(1, 2), "e1", 20, true)
    assertTrue(r.failed)
    assertEquals(listOf(1L), r.registeredIds)
  }

  @Test
  fun `a row retried from adding counts as newly registered`() {
    registry.seed(1, MonitoredState.ADDING)
    val r = reconciler.reconcileWithResult(desired(1), "e1", 20, true)
    assertEquals(listOf(1L), r.registeredIds)
  }

  @Test
  fun `a re-registration under a new epoch is not newly registered, like the geofenceschange list`() {
    reconciler.reconcileWithResult(desired(1), "e1", 20, true)
    val r = reconciler.reconcileWithResult(desired(1), "e2", 20, true)
    assertEquals(emptyList<Long>(), r.registeredIds)
    assertEquals(listOf(listOf(1L)), native.addCalls.drop(1))
  }

  @Test
  fun `addedIds lists fresh adds, retried adding rows and epoch re-adds, in desired order`() {
    reconciler.reconcileWithResult(desired(1, 2), "e1", 20, true)
    registry.seed(3, MonitoredState.ADDING, epoch = "e2")
    val r = reconciler.reconcileWithResult(desired(1, 2, 3, 4), "e2", 20, true)
    assertEquals(listOf(1L, 2L, 3L, 4L), r.addedIds)
    assertEquals(listOf(3L, 4L), r.registeredIds)
  }

  @Test
  fun `an epoch re-add is in addedIds but not in the geofenceschange on-list`() {
    reconciler.reconcileWithResult(desired(1), "e1", 20, true)
    val before = events.events.size
    val r = reconciler.reconcileWithResult(desired(1), "e2", 20, true)
    assertEquals(listOf(1L), r.addedIds)
    assertEquals(before, events.events.size)
  }

  @Test
  fun `addedIds leaves out ids already registered and ids the OS refused`() {
    reconciler.reconcileWithResult(desired(1), "e1", 20, true)
    native.failAdd.add(3)
    val r = reconciler.reconcileWithResult(desired(1, 2, 3), "e1", 20, true)
    assertEquals(listOf(2L), r.addedIds)
    assertTrue(reconciler.reconcileWithResult(desired(1, 2), "e1", 20, true).addedIds.isEmpty())
  }

  @Test
  fun `an add with an unknown outcome adds nothing to addedIds`() {
    native.throwOnAdd = true
    assertTrue(reconciler.reconcileWithResult(desired(1), "e1", 20, true).addedIds.isEmpty())
  }

  @Test
  fun `liveRequestIds holds the adding and active rows, not the removing ones`() {
    registry.seed(1, MonitoredState.ACTIVE)
    registry.seed(2, MonitoredState.ADDING)
    registry.seed(3, MonitoredState.REMOVING)
    assertEquals(setOf(GeofenceRequestId.of(1), GeofenceRequestId.of(2)), registry.liveRequestIds())
  }

  @Test
  fun `reconcile still returns the failed flag`() {
    native.failAdd.add(1)
    assertTrue(reconciler.reconcile(desired(1), "e1", 20, true))
  }
}
