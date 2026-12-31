package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A fresh-fix port that can refuse the request outright. */
private class FlakyFreshFixPort : FreshFixPort {
  val inner = FakeFreshFixPort()
  var throwing = false

  override fun request(done: (TFix?) -> Unit) {
    if (throwing) throw IllegalStateException("hub")
    inner.request(done)
  }
}

/** Slice 10.2c review fixes: stale removal, the fresh-fix flag, and the settle and guard behaviours. */
class GeofenceTransitionRobustnessTest {
  private val m = 180 / (Math.PI * 6_371_008.8)
  private var now = 1_000_000_000L
  private var enabledNow = true
  private var option = true
  private val store = FakeTransitionStore()
  private val events = RecordingTransitionEvents()
  private val fresh = FlakyFreshFixPort()
  private val log = FakeGeofenceLog()
  private val stale = mutableListOf<List<String>>()
  private var staleResult = true
  private var live = setOf<String>()
  private val config = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)

  private fun service() =
    GeofenceTransitionService(
      store, events, fresh, { GeofenceRecordContext(config, true, true, 0.0) }, DwellMode.NATIVE, { enabledNow }, { now }, {}, log,
      initialTriggerEntry = { option },
      removeStale = { stale.add(it); staleResult },
      liveRequestIds = { live },
    )

  private fun inside() = TFix(0.0, 0.0, 10.0, now)

  private fun rid(id: Long) = GeofenceRequestId.of(id)

  private fun tr(vararg ids: Long, fix: TFix? = inside(), action: TAction = TAction.ENTER) =
    GeofenceNativeTransition(ids.map { rid(it) }, action, fix, now)

  // --- stale removal never takes a live registration ---

  @Test
  fun `a late transition while stopped keeps a registration whose row is active or adding`() {
    enabledNow = false
    live = setOf(rid(1))
    service().onTransition(tr(1)) {}
    assertTrue(stale.isEmpty())
    assertTrue(log.lines.contains("geofence stale removed: count=0 kept=1"))
  }

  @Test
  fun `only the ids with no live row are removed, with the real counts logged`() {
    enabledNow = false
    live = setOf(rid(1))
    service().onTransition(tr(1, 2, 3)) {}
    assertEquals(listOf(listOf(rid(2), rid(3))), stale)
    assertTrue(log.lines.contains("geofence stale removed: count=2 kept=1"))
  }

  @Test
  fun `a state answer while stopped keeps a live registration too`() {
    enabledNow = false
    live = setOf(rid(1))
    service().onInitialState(rid(1), InitialState.INSIDE)
    assertTrue(stale.isEmpty())
    service().onInitialState(rid(2), InitialState.INSIDE)
    assertEquals(listOf(listOf(rid(2))), stale)
  }

  @Test
  fun `a failed registry lookup removes nothing`() {
    enabledNow = false
    var n = 0
    val s =
      GeofenceTransitionService(
        store, events, fresh, { GeofenceRecordContext(config, true, true, 0.0) }, DwellMode.NATIVE, { enabledNow }, { now }, {}, log,
        removeStale = { stale.add(it) },
        liveRequestIds = { throw IllegalStateException("db") },
      )
    s.onTransition(tr(1)) { n++ }
    assertTrue(stale.isEmpty())
    assertEquals(1, n)
    assertTrue(log.lines.contains("geofence stale removal failed: IllegalStateException"))
  }

  @Test
  fun `a removal the OS did not confirm is not logged as removed`() {
    enabledNow = false
    staleResult = false
    service().onTransition(tr(1)) {}
    assertEquals(listOf(listOf(rid(1))), stale)
    assertTrue(log.lines.none { it.startsWith("geofence stale removed") })
    assertTrue(log.lines.contains("geofence stale not removed: count=1 kept=0"))
  }

  // --- a throwing fresh-fix request ---

  @Test
  fun `a fresh fix request that throws settles the parked transition as no fix and does not wedge later requests`() {
    store.rows[1] = trow(1)
    fresh.throwing = true
    var settled = 0
    val s = service()
    s.onTransition(tr(1, fix = null)) { settled++ }
    assertEquals(1, settled)
    assertTrue(log.lines.contains("geofence fresh fix: result=error"))
    assertTrue(log.lines.contains("geofence transition dropped: no fresh fix request=${rid(1)} action=ENTER"))
    assertTrue(store.commits.isEmpty())
    fresh.throwing = false
    s.onTransition(tr(1, fix = null)) { settled++ }
    assertEquals(1, fresh.inner.requests)
    assertEquals(1, settled)
    fresh.inner.answer(0, inside())
    assertEquals(2, settled)
    assertEquals(listOf("ENTER"), events.geofence.map { it["action"] })
  }

  @Test
  fun `an initial check whose fresh fix request throws stays pending and is asked again later`() {
    option = false
    store.rows[1] = trow(1)
    fresh.throwing = true
    val s = service()
    s.onRegistered(listOf(1))
    assertTrue(store.rows.getValue(1).initialCheckPending)
    assertTrue(log.lines.contains("geofence fresh fix: result=error"))
    fresh.throwing = false
    s.onRegistered(listOf(1))
    assertEquals(1, fresh.inner.requests)
  }

  // --- behaviours locked by surviving mutants ---

  @Test
  fun `a fix answering after the runtime stopped, without onStopped, settles the parked transition exactly once`() {
    store.rows[1] = trow(1)
    var settled = 0
    val s = service()
    s.onTransition(tr(1, fix = null)) { settled++ }
    assertEquals(0, settled)
    enabledNow = false
    fresh.inner.answer(0, inside())
    assertEquals(1, settled)
    assertTrue(store.commits.isEmpty())
    assertTrue(events.geofence.isEmpty())
    s.onStopped()
    assertEquals(1, settled)
  }

  @Test
  fun `the silent inside only applies from state 0, a row already inside just clears its flag`() {
    option = false
    store.rows[1] = trow(1, state = 1, hits = 3)
    val s = service()
    s.onRegistered(listOf(1))
    fresh.inner.answer(0, inside())
    val row = store.rows.getValue(1)
    assertFalse(row.initialCheckPending)
    assertEquals(1, row.stored.entryState)
    assertEquals(3, row.stored.hits)
    assertTrue(log.lines.contains("geofence initial: request=${rid(1)} result=cleared"))
    assertTrue(log.lines.none { it.contains("result=silent") })
    assertTrue(events.geofence.isEmpty())
  }
}
