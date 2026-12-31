package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GeofenceTransitionServiceTest {
  private val m = 180 / (Math.PI * 6_371_008.8) // degrees per metre
  private var now = 1_000_000_000L
  private var enabledNow = true
  private var inserted = 0
  private val store = FakeTransitionStore()
  private val events = RecordingTransitionEvents()
  private val fresh = FakeFreshFixPort()
  private val log = FakeGeofenceLog()
  private var config = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)

  private fun service(mode: DwellMode = DwellMode.NATIVE) =
    GeofenceTransitionService(store, events, fresh, { GeofenceRecordContext(config, true, true, 12.5) }, mode, { enabledNow }, { now }, { inserted++ }, log)

  private fun inside(t: Long = now) = TFix(0.0, 0.0, 10.0, t)

  private fun outside(t: Long = now) = TFix(300 * m, 0.0, 10.0, t)

  private fun unclear(t: Long = now) = TFix(100 * m, 0.0, 30.0, t)

  private fun tr(id: Long, action: TAction, fix: TFix?, initial: Boolean = false) =
    GeofenceNativeTransition(listOf(GeofenceRequestId.of(id)), action, fix, now, initial)

  private fun row(id: Long = 1) = store.rows.getValue(id)

  @Test
  fun `an enter while outside commits state, hit, one record and one geofence event`() {
    store.rows[1] = trow(1, extras = mapOf("k" to "v"))
    service().onTransition(tr(1, TAction.ENTER, inside()))
    assertEquals(1, row().stored.entryState)
    assertEquals(1, row().stored.hits)
    assertEquals(now / 1000, row().stored.stateUpdatedAt)
    assertEquals(1, store.records.size)
    assertEquals(1, events.geofence.size)
    val p = events.geofence[0]
    assertEquals(setOf("identifier", "action", "location", "extras", "timestamp"), p.keys)
    assertEquals("home1", p["identifier"])
    assertEquals("ENTER", p["action"])
    assertEquals(mapOf("k" to "v"), p["extras"])
    @Suppress("UNCHECKED_CAST") val loc = p["location"] as Map<String, Any?>
    assertEquals(store.records[0].uuid, loc["uuid"])
    assertEquals(1, inserted)
    assertTrue(events.filter.isEmpty())
  }

  @Test
  fun `an enter with notifyOnEntry off changes state only`() {
    store.rows[1] = trow(1, entry = false)
    service().onTransition(tr(1, TAction.ENTER, inside()))
    assertEquals(1, row().stored.entryState)
    assertEquals(0, row().stored.hits)
    assertTrue(store.records.isEmpty())
    assertTrue(events.geofence.isEmpty())
  }

  @Test
  fun `persistMode location fires the event but stores no record`() {
    config = ConfigNormalizer.commit(config, mapOf("persistence" to mapOf("persistMode" to "Location")), true, ConfigPlatform.ANDROID).current
    store.rows[1] = trow(1)
    service().onTransition(tr(1, TAction.ENTER, inside()))
    assertEquals(1, events.geofence.size)
    assertTrue(store.records.isEmpty())
    assertEquals(0, inserted)
    assertEquals(1, row().stored.hits)
  }

  @Test
  fun `a duplicate enter commits nothing and sends a locationfilter event`() {
    store.rows[1] = trow(1, state = 1)
    service().onTransition(tr(1, TAction.ENTER, inside()))
    assertTrue(store.commits.isEmpty())
    assertTrue(events.geofence.isEmpty())
    val f = events.filter.single()
    assertEquals(-1.0, (f["trackingAccuracyThreshold"] as Number).toDouble())
    assertEquals("geofence-duplicate-enter", f["reason"])
    assertEquals("home1", f["identifier"])
    assertEquals("ENTER", f["action"])
  }

  @Test
  fun `an unclear exit stores a pending exit and asks for one fresh fix, a second keeps the deadline`() {
    store.rows[1] = trow(1, state = 1)
    val s = service()
    s.onTransition(tr(1, TAction.EXIT, unclear()))
    assertEquals(2, row().stored.entryState)
    assertEquals(now, row().pendingExitAtMs)
    assertEquals(unclear(), row().pendingExitFix)
    assertEquals(1, fresh.requests)
    assertTrue(events.geofence.isEmpty())
    val first = row()
    now += 10_000
    s.onTransition(tr(1, TAction.EXIT, unclear()))
    assertEquals(first, row())
    assertEquals(1, store.commits.size)
    assertEquals(1, fresh.requests)
  }

  @Test
  fun `a fresh fix clearly outside completes the exit with that fix`() {
    store.rows[1] = trow(1, state = 1)
    val s = service()
    s.onTransition(tr(1, TAction.EXIT, unclear()))
    now += 5_000
    fresh.answer(0, outside())
    assertEquals(0, row().stored.entryState)
    assertNull(row().pendingExitAtMs)
    assertEquals("EXIT", events.geofence.single()["action"])
    assertEquals(now / 1000, row().stored.stateUpdatedAt)
  }

  @Test
  fun `a fresh fix clearly inside rejects the exit as spurious and clears the pending exit`() {
    store.rows[1] = trow(1, state = 1)
    service().onTransition(tr(1, TAction.EXIT, unclear()))
    fresh.answer(0, inside())
    assertEquals(1, row().stored.entryState)
    assertNull(row().pendingExitAtMs)
    assertNull(row().pendingExitFix)
    assertTrue(events.geofence.isEmpty())
    assertEquals("geofence-spurious-exit", events.filter.single()["reason"])
  }

  @Test
  fun `a null fresh fix leaves the exit pending`() {
    store.rows[1] = trow(1, state = 1)
    service().onTransition(tr(1, TAction.EXIT, unclear()))
    fresh.answer(0, null)
    assertEquals(2, row().stored.entryState)
    assertNotNull(row().pendingExitAtMs)
    assertTrue(events.geofence.isEmpty())
  }

  @Test
  fun `check at five minutes exits with the saved trigger fix, one millisecond earlier does nothing`() {
    val saved = unclear(now - 1000)
    store.rows[1] = trow(1, state = 2, pendingAt = now, pendingFix = saved)
    val s = service()
    now += 299_999
    s.check()
    assertTrue(store.commits.isEmpty())
    now += 1
    s.check()
    assertEquals(0, row().stored.entryState)
    val loc = events.geofence.single()["location"] as Map<*, *>
    assertEquals(store.records[0].uuid, loc["uuid"])
    assertEquals(saved.timeMs, store.records[0].occurredAtMs)
  }

  @Test
  fun `an exit while outside with journal proof sends enter then exit in one commit`() {
    store.rows[1] = trow(1)
    store.path.add(inside(now - 20_000))
    store.path.add(outside(now - 5_000))
    service().onTransition(tr(1, TAction.EXIT, outside()))
    assertEquals(listOf("ENTER", "EXIT"), events.geofence.map { it["action"] })
    assertEquals(1, store.commits.size)
    assertEquals(2, row().stored.hits)
    assertEquals(2, store.records.size)
    assertEquals(0, row().stored.entryState)
  }

  @Test
  fun `an exit while outside without journal proof is rejected`() {
    store.rows[1] = trow(1)
    service().onTransition(tr(1, TAction.EXIT, outside()))
    assertTrue(store.commits.isEmpty())
    assertEquals("geofence-no-path-evidence", events.filter.single()["reason"])
  }

  @Test
  fun `runtime fixes join the journal, unusable ones and trigger fixes do not`() {
    store.rows[1] = trow(1)
    val s = service()
    s.onFix(GeofenceFix(1.0, 2.0, 5.0, 77, now - 1000))
    assertEquals(listOf(TFix(1.0, 2.0, 5.0, now - 1000)), store.path)
    s.onFix(GeofenceFix(1.0, 2.0, 0.0, 78, now))
    s.onFix(GeofenceFix(Double.NaN, 2.0, 5.0, 78, now))
    assertEquals(1, store.path.size)
    s.onFix(GeofenceFix(1.0, 2.0, 5.0, 79, 0))
    assertEquals(now, store.path[1].timeMs)
    s.onTransition(tr(1, TAction.ENTER, inside()))
    assertEquals(2, store.path.size)
  }

  @Test
  fun `timer mode starts a dwell on enter, a due inside fix sends DWELL once`() {
    store.rows[1] = trow(1, dwell = true, delayMs = 60_000)
    val s = service(DwellMode.TIMER)
    s.onTransition(tr(1, TAction.ENTER, inside()))
    assertEquals(now + 60_000, row().dwellDueAtMs)
    assertEquals(listOf("ENTER"), events.geofence.map { it["action"] })
    now += 60_000
    s.onFix(GeofenceFix(0.0, 0.0, 10.0, 1, now))
    assertEquals(listOf("ENTER", "DWELL"), events.geofence.map { it["action"] })
    assertNull(row().dwellDueAtMs)
  }

  @Test
  fun `timer mode cancels the dwell without an event when the due fix is unclear`() {
    store.rows[1] = trow(1, state = 1, dwell = true, delayMs = 60_000, dwellDue = now)
    service(DwellMode.TIMER).onFix(GeofenceFix(100 * m, 0.0, 30.0, 1, now))
    assertNull(row().dwellDueAtMs)
    assertTrue(events.geofence.isEmpty())
  }

  @Test
  fun `timer mode asks for a fresh fix when a dwell is due at check`() {
    store.rows[1] = trow(1, state = 1, dwell = true, delayMs = 60_000, dwellDue = now - 1)
    service(DwellMode.TIMER).check()
    assertEquals(1, fresh.requests)
    assertTrue(events.geofence.isEmpty())
  }

  @Test
  fun `native mode never writes a dwell time`() {
    store.rows[1] = trow(1, dwell = true, delayMs = 60_000)
    service(DwellMode.NATIVE).onTransition(tr(1, TAction.ENTER, inside()))
    assertNull(row().dwellDueAtMs)
  }

  @Test
  fun `a fix-less transition waits for a fresh fix and is replayed with it`() {
    store.rows[1] = trow(1)
    val s = service()
    s.onTransition(tr(1, TAction.ENTER, null))
    assertTrue(store.commits.isEmpty())
    assertEquals(1, fresh.requests)
    fresh.answer(0, inside())
    assertEquals(1, row().stored.entryState)
    assertEquals(1, events.geofence.size)
  }

  @Test
  fun `a null fresh fix drops the parked transition and logs it`() {
    store.rows[1] = trow(1)
    service().onTransition(tr(1, TAction.ENTER, null))
    fresh.answer(0, null)
    assertTrue(store.commits.isEmpty())
    assertTrue(log.lines.any { it.contains(GeofenceRequestId.of(1)) && it.contains("ENTER") })
  }

  @Test
  fun `a fresh fix that arrives after stop is ignored`() {
    store.rows[1] = trow(1)
    val s = service()
    s.onTransition(tr(1, TAction.ENTER, null))
    s.onStopped()
    fresh.answer(0, inside())
    assertTrue(store.commits.isEmpty())
    assertTrue(events.geofence.isEmpty())
    assertTrue(store.path.isEmpty())
  }

  @Test
  fun `a fresh fix that arrives while disabled is ignored`() {
    store.rows[1] = trow(1)
    service().onTransition(tr(1, TAction.ENTER, null))
    enabledNow = false
    fresh.answer(0, inside())
    assertTrue(store.commits.isEmpty())
    assertTrue(events.geofence.isEmpty())
    assertTrue(store.path.isEmpty())
  }

  @Test
  fun `a fix-less transition with only unknown ids or missing rows is dropped without a fresh fix request`() {
    store.rows[1] = trow(1)
    val s = service()
    s.onTransition(GeofenceNativeTransition(listOf("garbage", GeofenceRequestId.of(9)), TAction.ENTER, null, now))
    assertEquals(0, fresh.requests)
    assertTrue(log.lines.any { it.contains("unknown request id=garbage") })
    assertTrue(log.lines.any { it.contains("row missing request=${GeofenceRequestId.of(9)}") })
  }

  @Test
  fun `a fix-less transition with one known row asks once and replays only the known row`() {
    store.rows[1] = trow(1)
    val s = service()
    s.onTransition(GeofenceNativeTransition(listOf("garbage", GeofenceRequestId.of(1), GeofenceRequestId.of(9)), TAction.ENTER, null, now))
    assertEquals(1, fresh.requests)
    fresh.answer(0, inside())
    assertEquals(1, row().stored.entryState)
    assertEquals(1, events.geofence.size)
    assertEquals(1, log.lines.count { it.contains("unknown request id=garbage") })
  }

  @Test
  fun `a path append failure is logged and the pending exit is still evaluated`() {
    store.rows[1] = trow(1, state = 2, pendingAt = now - 400_000, pendingFix = unclear(now - 400_000))
    store.throwOnAppend = true
    service().onFix(GeofenceFix(300 * m, 0.0, 10.0, 1, now))
    assertTrue(log.lines.contains("geofence path append failed: IllegalStateException"))
    assertEquals(0, row().stored.entryState)
    assertEquals("EXIT", events.geofence.single()["action"])
  }

  @Test
  fun `a state 2 row without both pending values is repaired to inside and logged`() {
    val bare = trow(1, state = 2, pendingAt = now)
    val g = bare.toTGeofence()
    assertEquals(1, g.entryState)
    assertNull(g.pendingExitAtMs)
    assertNull(g.pendingExitFix)
    store.rows[1] = bare
    service().check()
    assertTrue(log.lines.contains("geofence pending repaired: id=1"))
    assertTrue(store.commits.isEmpty())
  }

  @Test
  fun `the event and record delivery time is the receive time, not now`() {
    store.rows[1] = trow(1)
    val received = now - 7_000
    service().onTransition(GeofenceNativeTransition(listOf(GeofenceRequestId.of(1)), TAction.ENTER, inside(), received))
    val iso = java.time.format.DateTimeFormatter.ISO_INSTANT.format(java.time.Instant.ofEpochMilli(received))
    assertEquals(iso, events.geofence.single()["timestamp"])
    assertEquals(received, store.records.single().insertedAtMs)
    val loc = events.geofence.single()["location"] as Map<*, *>
    assertEquals(iso, (loc["geofence"] as Map<*, *>)["timestamp"])
  }

  @Test
  fun `unknown ids, missing rows and a stopped runtime send nothing`() {
    val s = service()
    s.onTransition(GeofenceNativeTransition(listOf("garbage", GeofenceRequestId.of(9)), TAction.ENTER, inside(), now))
    assertTrue(events.geofence.isEmpty() && events.filter.isEmpty())
    assertEquals(2, log.lines.size)
    store.rows[1] = trow(1)
    enabledNow = false
    s.onTransition(tr(1, TAction.ENTER, inside()))
    assertTrue(store.commits.isEmpty())
    assertTrue(log.lines.contains("geofence transition dropped: stopped"))
  }

  @Test
  fun `a gone row sends no event`() {
    store.rows[1] = trow(1)
    store.gone = true
    service().onTransition(tr(1, TAction.ENTER, inside()))
    assertTrue(events.geofence.isEmpty())
    assertTrue(log.lines.contains("geofence row gone: id=1"))
    assertEquals(0, inserted)
  }

  @Test
  fun `a commit that throws sends no event and logs no identifier`() {
    store.rows[1] = trow(1, identifier = "secret-place")
    store.throwOnCommit = true
    service().onTransition(tr(1, TAction.ENTER, inside()))
    assertTrue(events.geofence.isEmpty())
    assertTrue(log.lines.contains("geofence commit failed: id=1"))
    assertFalse(log.lines.any { it.contains("secret-place") })
  }

  @Test
  fun `stateUpdatedAt moves on 0 to 1 and 1 to 0 but not on 1 to 2`() {
    store.rows[1] = trow(1, state = 1, stateUpdatedAt = 5)
    val s = service()
    s.onTransition(tr(1, TAction.EXIT, unclear()))
    assertEquals(2, row().stored.entryState)
    assertEquals(5L, row().stored.stateUpdatedAt)
    assertNull(store.commits[0].stateUpdatedAtSec)
    fresh.answer(0, outside())
    assertEquals(now / 1000, row().stored.stateUpdatedAt)
  }

  @Test
  fun `an initial transition clears the initial check flag`() {
    store.rows[1] = trow(1)
    service().onTransition(tr(1, TAction.ENTER, inside(), initial = true))
    assertFalse(row().initialCheckPending)
  }
}
