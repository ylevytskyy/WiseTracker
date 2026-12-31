package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordingStatePort : InitialStatePort {
  val calls = mutableListOf<List<String>>()

  override fun request(requestIds: List<String>) {
    calls.add(requestIds)
  }
}

class GeofenceTransitionInitialTest {
  private val m = 180 / (Math.PI * 6_371_008.8)
  private var now = 1_000_000_000L
  private var enabledNow = true
  private var option = true
  private val store = FakeTransitionStore()
  private val events = RecordingTransitionEvents()
  private val fresh = FakeFreshFixPort()
  private val log = FakeGeofenceLog()
  private val statePort = RecordingStatePort()
  private val stale = mutableListOf<List<String>>()
  private val keepAlive = mutableListOf<Long?>()
  private var inserted = 0
  private val config = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)

  private fun service(mode: DwellMode = DwellMode.NATIVE, check: InitialCheckMode = InitialCheckMode.OS_TRIGGER) =
    GeofenceTransitionService(
      store, events, fresh, { GeofenceRecordContext(config, true, true, 0.0) }, mode, { enabledNow }, { now }, { inserted++ }, log,
      initialCheck = check,
      initialStatePort = statePort,
      initialTriggerEntry = { option },
      removeStale = { stale.add(it) },
      dwellKeepAlive = DwellKeepAlive { keepAlive.add(it) },
    )

  private fun inside() = TFix(0.0, 0.0, 10.0, now)

  private fun outside() = TFix(300 * m, 0.0, 10.0, now)

  private fun unclear() = TFix(100 * m, 0.0, 30.0, now)

  private fun rid(id: Long) = GeofenceRequestId.of(id)

  private fun row(id: Long = 1) = store.rows.getValue(id)

  private fun tr(id: Long, action: TAction, fix: TFix?) = GeofenceNativeTransition(listOf(rid(id)), action, fix, now)

  // --- OS_TRIGGER ---

  @Test
  fun `os trigger, pending and option true, clears the flag only`() {
    store.rows[1] = trow(1)
    service().onRegistered(listOf(1))
    assertFalse(row().initialCheckPending)
    assertEquals(0, row().stored.entryState)
    assertEquals(0, fresh.requests)
    assertTrue(events.geofence.isEmpty())
    assertTrue(store.records.isEmpty())
    assertEquals(0, row().stored.hits)
  }

  @Test
  fun `os trigger, pending and option false, asks for a fresh fix and keeps the flag until it answers`() {
    option = false
    store.rows[1] = trow(1)
    service().onRegistered(listOf(1))
    assertEquals(1, fresh.requests)
    assertTrue(row().initialCheckPending)
    assertTrue(store.commits.isEmpty())
  }

  @Test
  fun `os trigger, option false, clearly inside saves state 1 with no event, record or hit`() {
    option = false
    store.rows[1] = trow(1)
    val s = service()
    s.onRegistered(listOf(1))
    fresh.answer(0, inside())
    assertEquals(1, row().stored.entryState)
    assertEquals(0, row().stored.hits)
    assertEquals(now / 1000, row().stored.stateUpdatedAt)
    assertFalse(row().initialCheckPending)
    assertTrue(events.geofence.isEmpty())
    assertTrue(events.filter.isEmpty())
    assertTrue(store.records.isEmpty())
    assertEquals(0, inserted)
  }

  @Test
  fun `os trigger, option false, an outside or unclear fix clears the flag and leaves state 0`() {
    option = false
    for (fix in listOf(outside(), unclear())) {
      store.rows.clear()
      store.rows[1] = trow(1)
      val s = service()
      s.onRegistered(listOf(1))
      fresh.answer(fresh.requests - 1, fix)
      assertEquals(0, row().stored.entryState)
      assertFalse(row().initialCheckPending)
      assertTrue(events.geofence.isEmpty())
      s.onStopped()
    }
  }

  @Test
  fun `os trigger, option false, no fix leaves the row pending`() {
    option = false
    store.rows[1] = trow(1)
    service().onRegistered(listOf(1))
    fresh.answer(0, null)
    assertTrue(row().initialCheckPending)
    assertEquals(0, row().stored.entryState)
    assertTrue(store.commits.isEmpty())
  }

  @Test
  fun `os trigger, option false, a row that is no longer pending is left alone`() {
    option = false
    store.rows[1] = trow(1, initial = false)
    service().onRegistered(listOf(1))
    assertEquals(0, fresh.requests)
    assertTrue(store.commits.isEmpty())
  }

  @Test
  fun `os trigger, option false, a row that left the pending state while waiting is not touched`() {
    option = false
    store.rows[1] = trow(1)
    service().onRegistered(listOf(1))
    store.rows[1] = trow(1, initial = false, state = 1)
    fresh.answer(0, inside())
    assertTrue(store.commits.isEmpty())
  }

  @Test
  fun `os trigger never calls the state port`() {
    store.rows[1] = trow(1)
    service().onRegistered(listOf(1))
    assertTrue(statePort.calls.isEmpty())
  }

  @Test
  fun `an empty or unknown id list does nothing`() {
    service().onRegistered(emptyList())
    service().onRegistered(listOf(99))
    assertTrue(store.commits.isEmpty())
    assertEquals(0, fresh.requests)
  }

  // --- REQUEST_STATE ---

  @Test
  fun `request state asks the port once for every newly registered id, pending or not`() {
    store.rows[1] = trow(1)
    store.rows[2] = trow(2, initial = false)
    service(check = InitialCheckMode.REQUEST_STATE).onRegistered(listOf(1, 2))
    assertEquals(listOf(listOf(rid(1), rid(2))), statePort.calls)
    assertTrue(store.commits.isEmpty())
  }

  @Test
  fun `request state with no ids does not call the port`() {
    service(check = InitialCheckMode.REQUEST_STATE).onRegistered(emptyList())
    assertTrue(statePort.calls.isEmpty())
  }

  @Test
  fun `an answer nobody asked for is ignored`() {
    store.rows[1] = trow(1)
    service(check = InitialCheckMode.REQUEST_STATE).onInitialState(rid(1), InitialState.INSIDE)
    assertEquals(0, fresh.requests)
    assertTrue(store.commits.isEmpty())
    assertTrue(events.geofence.isEmpty())
  }

  @Test
  fun `inside with option true sends an enter after a fresh fix and clears the flag`() {
    store.rows[1] = trow(1)
    val s = service(check = InitialCheckMode.REQUEST_STATE)
    s.onRegistered(listOf(1))
    s.onInitialState(rid(1), InitialState.INSIDE)
    assertEquals(1, fresh.requests)
    fresh.answer(0, inside())
    assertEquals(listOf("ENTER"), events.geofence.map { it["action"] })
    assertEquals(1, row().stored.entryState)
    assertFalse(row().initialCheckPending)
  }

  @Test
  fun `inside for a row that is not pending also sends an enter, whatever the option`() {
    option = false
    store.rows[1] = trow(1, initial = false)
    val s = service(check = InitialCheckMode.REQUEST_STATE)
    s.onRegistered(listOf(1))
    s.onInitialState(rid(1), InitialState.INSIDE)
    fresh.answer(0, inside())
    assertEquals(listOf("ENTER"), events.geofence.map { it["action"] })
  }

  @Test
  fun `inside with option false and pending saves state 1 silently and clears the flag`() {
    option = false
    store.rows[1] = trow(1)
    val s = service(check = InitialCheckMode.REQUEST_STATE)
    s.onRegistered(listOf(1))
    s.onInitialState(rid(1), InitialState.INSIDE)
    assertEquals(0, fresh.requests)
    assertEquals(1, row().stored.entryState)
    assertEquals(0, row().stored.hits)
    assertFalse(row().initialCheckPending)
    assertTrue(events.geofence.isEmpty())
    assertTrue(store.records.isEmpty())
  }

  @Test
  fun `outside clears the flag only`() {
    store.rows[1] = trow(1)
    val s = service(check = InitialCheckMode.REQUEST_STATE)
    s.onRegistered(listOf(1))
    s.onInitialState(rid(1), InitialState.OUTSIDE)
    assertFalse(row().initialCheckPending)
    assertEquals(0, row().stored.entryState)
    assertEquals(0, fresh.requests)
    assertTrue(events.geofence.isEmpty())
  }

  @Test
  fun `unknown leaves the row pending, and the question is used up`() {
    store.rows[1] = trow(1)
    val s = service(check = InitialCheckMode.REQUEST_STATE)
    s.onRegistered(listOf(1))
    s.onInitialState(rid(1), InitialState.UNKNOWN)
    assertTrue(row().initialCheckPending)
    assertTrue(store.commits.isEmpty())
    s.onInitialState(rid(1), InitialState.INSIDE)
    assertEquals(0, fresh.requests)
  }

  @Test
  fun `stopping clears the questions that were open`() {
    store.rows[1] = trow(1)
    val s = service(check = InitialCheckMode.REQUEST_STATE)
    s.onRegistered(listOf(1))
    s.onStopped()
    s.onInitialState(rid(1), InitialState.INSIDE)
    assertEquals(0, fresh.requests)
    assertTrue(store.commits.isEmpty())
    assertTrue(stale.isEmpty())
  }

  // --- completion ---

  @Test
  fun `an immediate transition settles once`() {
    store.rows[1] = trow(1)
    var n = 0
    service().onTransition(tr(1, TAction.ENTER, inside())) { n++ }
    assertEquals(1, n)
  }

  @Test
  fun `a parked transition settles when the fresh fix answers`() {
    store.rows[1] = trow(1)
    var n = 0
    val s = service()
    s.onTransition(tr(1, TAction.ENTER, null)) { n++ }
    assertEquals(0, n)
    fresh.answer(0, inside())
    assertEquals(1, n)
    assertEquals(1, events.geofence.size)
  }

  @Test
  fun `a parked transition settles when the fresh fix is null`() {
    store.rows[1] = trow(1)
    var n = 0
    service().onTransition(tr(1, TAction.ENTER, null)) { n++ }
    fresh.answer(0, null)
    assertEquals(1, n)
    assertTrue(events.geofence.isEmpty())
  }

  @Test
  fun `two parked transitions each settle once`() {
    store.rows[1] = trow(1)
    store.rows[2] = trow(2)
    var a = 0
    var b = 0
    val s = service()
    s.onTransition(tr(1, TAction.ENTER, null)) { a++ }
    s.onTransition(tr(2, TAction.ENTER, null)) { b++ }
    assertEquals(1, fresh.requests)
    fresh.answer(0, inside())
    assertEquals(1, a)
    assertEquals(1, b)
  }

  @Test
  fun `a parked transition settles when the service stops, and a late answer settles nothing twice`() {
    store.rows[1] = trow(1)
    var n = 0
    val s = service()
    s.onTransition(tr(1, TAction.ENTER, null)) { n++ }
    s.onStopped()
    assertEquals(1, n)
    fresh.answer(0, inside())
    assertEquals(1, n)
  }

  @Test
  fun `a stopped runtime settles at once`() {
    enabledNow = false
    var n = 0
    service().onTransition(tr(1, TAction.ENTER, inside())) { n++ }
    assertEquals(1, n)
  }

  @Test
  fun `an unknown request id settles at once without a fresh fix`() {
    var n = 0
    service().onTransition(tr(5, TAction.ENTER, null)) { n++ }
    assertEquals(1, n)
    assertEquals(0, fresh.requests)
  }

  @Test
  fun `a request id that does not parse settles at once`() {
    var n = 0
    service().onTransition(GeofenceNativeTransition(listOf("junk"), TAction.ENTER, inside(), now)) { n++ }
    assertEquals(1, n)
  }

  @Test
  fun `a commit that throws still settles`() {
    store.rows[1] = trow(1)
    store.throwOnCommit = true
    var n = 0
    service().onTransition(tr(1, TAction.ENTER, inside())) { n++ }
    assertEquals(1, n)
  }

  @Test
  fun `a transition logs the request, the action and whether it had a fix, nothing else`() {
    store.rows[1] = trow(1, identifier = "SECRET", extras = mapOf("k" to "SECRETEXTRA"))
    service().onTransition(tr(1, TAction.ENTER, inside())) {}
    assertTrue(log.lines.contains("geofence transition: request=${rid(1)} action=ENTER fix=yes"))
    assertTrue(log.lines.none { it.contains("SECRET") })
  }

  // --- stopped ---

  @Test
  fun `a transition after stop removes the stale registration and commits nothing`() {
    store.rows[1] = trow(1)
    enabledNow = false
    service().onTransition(tr(1, TAction.ENTER, inside())) {}
    assertEquals(listOf(listOf(rid(1))), stale)
    assertTrue(store.commits.isEmpty())
    assertTrue(events.geofence.isEmpty())
    assertTrue(log.lines.contains("geofence transition dropped: stopped"))
    assertTrue(log.lines.contains("geofence stale removed: count=1 kept=0"))
  }

  @Test
  fun `a state answer after stop removes the stale registration and commits nothing`() {
    store.rows[1] = trow(1)
    enabledNow = false
    service(check = InitialCheckMode.REQUEST_STATE).onInitialState(rid(1), InitialState.INSIDE)
    assertEquals(listOf(listOf(rid(1))), stale)
    assertTrue(store.commits.isEmpty())
    assertTrue(events.geofence.isEmpty())
    assertEquals(0, fresh.requests)
  }

  @Test
  fun `a failing stale removal does not break the transition`() {
    enabledNow = false
    var n = 0
    val s =
      GeofenceTransitionService(
        store, events, fresh, { GeofenceRecordContext(config, true, true, 0.0) }, DwellMode.NATIVE, { enabledNow }, { now }, {}, log,
        removeStale = { throw IllegalStateException("x") },
      )
    s.onTransition(tr(1, TAction.ENTER, inside())) { n++ }
    assertEquals(1, n)
  }

  // --- dwell keep-alive (TIMER) ---

  @Test
  fun `timer mode, an enter with a dwell reports the due time`() {
    store.rows[1] = trow(1, dwell = true, delayMs = 60_000)
    service(DwellMode.TIMER).onTransition(tr(1, TAction.ENTER, inside())) {}
    assertEquals(listOf<Long?>(now + 60_000), keepAlive)
  }

  @Test
  fun `timer mode, the earliest due time across rows is reported`() {
    store.rows[1] = trow(1, state = 1, dwell = true, dwellDue = now + 90_000)
    store.rows[2] = trow(2, dwell = true, delayMs = 30_000)
    service(DwellMode.TIMER).onTransition(tr(2, TAction.ENTER, inside())) {}
    assertEquals(listOf<Long?>(now + 30_000), keepAlive)
  }

  @Test
  fun `timer mode, a fired dwell reports null`() {
    store.rows[1] = trow(1, state = 1, dwell = true, dwellDue = now - 1)
    val s = service(DwellMode.TIMER)
    s.check()
    assertEquals(listOf<Long?>(now - 1), keepAlive.takeLast(1))
    fresh.answer(0, inside())
    assertEquals(listOf("DWELL"), events.geofence.map { it["action"] })
    assertNull(keepAlive.last())
  }

  @Test
  fun `timer mode, an exit reports null`() {
    store.rows[1] = trow(1, state = 1, dwell = true, dwellDue = now + 60_000)
    service(DwellMode.TIMER).onTransition(tr(1, TAction.EXIT, outside())) {}
    assertEquals(listOf<Long?>(null), keepAlive)
  }

  @Test
  fun `timer mode, stop reports null`() {
    service(DwellMode.TIMER).onStopped()
    assertEquals(listOf<Long?>(null), keepAlive)
  }

  @Test
  fun `native mode never reports`() {
    store.rows[1] = trow(1, dwell = true, delayMs = 60_000)
    val s = service(DwellMode.NATIVE)
    s.onTransition(tr(1, TAction.ENTER, inside())) {}
    s.check()
    s.onStopped()
    assertTrue(keepAlive.isEmpty())
  }
}
