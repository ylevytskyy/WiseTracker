package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeofenceTransitionTypeTest {
  @Test
  fun `maps the Play transition types`() {
    assertEquals(TAction.ENTER, GeofenceTransitionType.action(1))
    assertEquals(TAction.EXIT, GeofenceTransitionType.action(2))
    assertEquals(TAction.DWELL, GeofenceTransitionType.action(4))
  }

  @Test
  fun `anything else is null`() {
    for (type in listOf(-1, 0, 3, 5, 8, 6, 7, 16)) assertNull(GeofenceTransitionType.action(type), "type $type")
  }

  private fun lf(acc: Double = 10.0) = LocationFix(latitude = 1.0, longitude = 2.0, accuracy = acc, timestampMs = 77L, elapsedRealtimeMs = 5L)

  @Test
  fun `a transition keeps the parseable request ids, the action, the delivery time and a usable fix`() {
    val t =
      GeofenceTransitionType.transition(2, listOf(GeofenceRequestId.of(4), "other", GeofenceRequestId.of(9)), lf(), 1234L)!!
    assertEquals(listOf(GeofenceRequestId.of(4), GeofenceRequestId.of(9)), t.requestIds)
    assertEquals(TAction.EXIT, t.action)
    assertEquals(1234L, t.receivedAtMs)
    assertEquals(TFix(1.0, 2.0, 10.0, 77L), t.fix)
    assertEquals(false, t.initial)
  }

  @Test
  fun `no fix, or one without an accuracy, gives a transition without a fix`() {
    assertNull(GeofenceTransitionType.transition(1, listOf(GeofenceRequestId.of(1)), null, 1L)!!.fix)
    assertNull(GeofenceTransitionType.transition(1, listOf(GeofenceRequestId.of(1)), lf(-1.0), 1L)!!.fix)
  }

  @Test
  fun `an unknown type or no parseable id gives null`() {
    assertNull(GeofenceTransitionType.transition(3, listOf(GeofenceRequestId.of(1)), null, 1L))
    assertNull(GeofenceTransitionType.transition(1, listOf("wisetracker.stationary.1", "x"), null, 1L))
    assertNull(GeofenceTransitionType.transition(1, emptyList(), null, 1L))
  }
}

class GeofenceRegistrationPlanTest {
  private fun row(id: Long, dwell: Boolean = false, delay: Long = 0) =
    StoredGeofence(id, GeofenceDefinition("g$id", 0.0, 0.0, 100.0, true, true, dwell, delay, null), 0, 0, null)

  private val withInitial = GeofenceRegistrationPlan.INITIAL_TRIGGER_ENTER or GeofenceRegistrationPlan.INITIAL_TRIGGER_DWELL

  @Test
  fun `constants match Play services`() {
    assertEquals(1, GeofenceRegistrationPlan.TRANSITION_ENTER)
    assertEquals(2, GeofenceRegistrationPlan.TRANSITION_EXIT)
    assertEquals(4, GeofenceRegistrationPlan.TRANSITION_DWELL)
    assertEquals(1, GeofenceRegistrationPlan.INITIAL_TRIGGER_ENTER)
    assertEquals(4, GeofenceRegistrationPlan.INITIAL_TRIGGER_DWELL)
    assertEquals(5, withInitial)
  }

  @Test
  fun `option true puts every row in one group with the initial trigger`() {
    val groups = GeofenceRegistrationPlan.split(listOf(row(1), row(2)), setOf(1L), true)
    assertEquals(1, groups.size)
    assertEquals(withInitial, groups[0].initialTrigger)
    assertEquals(listOf(1L, 2L), groups[0].geofences.map { it.row.id })
  }

  @Test
  fun `option false splits the pending rows from the others`() {
    val groups = GeofenceRegistrationPlan.split(listOf(row(1), row(2), row(3)), setOf(2L), false)
    assertEquals(2, groups.size)
    assertEquals(withInitial, groups[0].initialTrigger)
    assertEquals(listOf(1L, 3L), groups[0].geofences.map { it.row.id })
    assertEquals(0, groups[1].initialTrigger)
    assertEquals(listOf(2L), groups[1].geofences.map { it.row.id })
  }

  @Test
  fun `empty groups are omitted`() {
    assertEquals(listOf(0), GeofenceRegistrationPlan.split(listOf(row(1)), setOf(1L), false).map { it.initialTrigger })
    assertEquals(listOf(withInitial), GeofenceRegistrationPlan.split(listOf(row(1)), emptySet(), false).map { it.initialTrigger })
    assertTrue(GeofenceRegistrationPlan.split(emptyList(), emptySet(), true).isEmpty())
  }

  @Test
  fun `transition types are enter and exit, plus dwell when asked, with a loitering delay only for dwell`() {
    val g = GeofenceRegistrationPlan.split(listOf(row(1), row(2, dwell = true, delay = 30_000)), emptySet(), true)[0].geofences
    assertEquals(3, g[0].transitionTypes)
    assertNull(g[0].loiteringDelayMs)
    assertEquals(7, g[1].transitionTypes)
    assertEquals(30_000, g[1].loiteringDelayMs)
  }

  @Test
  fun `the loitering delay is at least 1 and at most Int MAX`() {
    val g =
      GeofenceRegistrationPlan.split(
        listOf(row(1, dwell = true, delay = 0), row(2, dwell = true, delay = 1), row(3, dwell = true, delay = Int.MAX_VALUE.toLong() + 5), row(4, dwell = true, delay = 9_007_199_254_740_991L)),
        emptySet(),
        true,
      )[0].geofences
    assertEquals(listOf(1, 1, Int.MAX_VALUE, Int.MAX_VALUE), g.map { it.loiteringDelayMs })
  }
}
