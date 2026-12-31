package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GeofenceCommitPlanTest {
  private val fix = TFix(1.0, 2.0, 5.0, 900)

  @Test
  fun `nothing changing and no emits plans no commit`() {
    assertNull(GeofenceCommitPlan.of(trow(1, state = 1), TDecision(1), 5000, emptyList(), false))
  }

  @Test
  fun `pending SET stores the time and the trigger fix JSON`() {
    val c = GeofenceCommitPlan.of(trow(1, state = 1), TDecision(2, pending = PendingChange.SET, freshFix = true), 5000, emptyList(), false, fix)!!
    assertEquals(2, c.entryState)
    assertEquals(5000L, c.pendingExitAtMs)
    assertEquals(GeofencePendingJson.write(fix), c.pendingExitJson)
    assertNull(c.stateUpdatedAtSec)
  }

  @Test
  fun `pending CLEAR nulls both and KEEP copies the row`() {
    val row = trow(1, state = 2, pendingAt = 10, pendingFix = fix)
    val clear = GeofenceCommitPlan.of(row, TDecision(1, pending = PendingChange.CLEAR), 5000, emptyList(), false)!!
    assertNull(clear.pendingExitAtMs)
    assertNull(clear.pendingExitJson)
    val keep = GeofenceCommitPlan.of(row, TDecision(2, dwell = DwellChange.CANCEL).copy(dwell = DwellChange.START, dwellDueAtMs = 77), 5000, emptyList(), false)!!
    assertEquals(10L, keep.pendingExitAtMs)
    assertEquals(GeofencePendingJson.write(fix), keep.pendingExitJson)
    assertEquals(77L, keep.dwellDueAtMs)
  }

  @Test
  fun `dwell CANCEL nulls the due time and hitsDelta counts emits`() {
    val row = trow(1, state = 1, dwellDue = 99)
    val d = TDecision(0, listOf(Emit(EmitAction.EXIT, fix)), dwell = DwellChange.CANCEL)
    val c = GeofenceCommitPlan.of(row, d, 5000, emptyList(), false)!!
    assertNull(c.dwellDueAtMs)
    assertEquals(1, c.hitsDelta)
    assertEquals(5L, c.stateUpdatedAtSec)
  }

  @Test
  fun `stateUpdatedAt is set only when the JS visible state changes`() {
    assertNull(GeofenceCommitPlan.of(trow(1, state = 2, pendingAt = 1, pendingFix = fix), TDecision(1, pending = PendingChange.CLEAR), 5000, emptyList(), false)!!.stateUpdatedAtSec)
    assertEquals(5L, GeofenceCommitPlan.of(trow(1), TDecision(1), 5000, emptyList(), false)!!.stateUpdatedAtSec)
  }

  @Test
  fun `clearing the initial check is a change by itself only while it is pending`() {
    assertEquals(true, GeofenceCommitPlan.of(trow(1), TDecision(0), 5000, emptyList(), true)!!.clearInitialCheck)
    assertNull(GeofenceCommitPlan.of(trow(1, initial = false), TDecision(0), 5000, emptyList(), true))
  }
}
