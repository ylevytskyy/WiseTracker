package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class ProxExecutor : SyncExecutor {
  val tasks = ArrayDeque<Runnable>()

  override fun execute(task: Runnable) {
    tasks.addLast(task)
  }

  fun runAll() {
    while (tasks.isNotEmpty()) tasks.removeFirst().run()
  }
}

private class ProxState : GeofenceStateProvider {
  override var enabled = true
  override var trackingMode = GeofenceTrackingMode.GEOFENCES
  override var proximityRadius = 1000.0
  var capacityValue = 2

  override fun capacity() = capacityValue

  override fun epoch() = "e1"

  override fun maxRegisterableRadius(): Double? = null
}

private class ProxStore : GeofenceStore {
  var rows = listOf<StoredGeofence>()
  var candidateCalls = 0
  var failCandidates = false

  override fun count() = rows.size

  override fun all() = rows.sortedBy { it.id }

  override fun maxRadius() = rows.maxOfOrNull { it.definition.radius } ?: 0.0

  override fun candidates(boxes: List<LatLonRange>): List<StoredGeofence> {
    candidateCalls++
    if (failCandidates) throw IllegalStateException("boom")
    return rows.filter { r -> boxes.any { r.definition.latitude in it.minLat..it.maxLat && r.definition.longitude in it.minLon..it.maxLon } }
  }
}

private sealed class ProxCall {
  data class Arm(val lat: Double, val lon: Double, val radius: Double, val exitIfOutside: Boolean = false) : ProxCall()

  object Disarm : ProxCall()
}

private class ProxRecorder : ProximityTriggerPort {
  val calls = mutableListOf<ProxCall>()

  override fun arm(centreLat: Double, centreLon: Double, radiusM: Double, exitIfOutside: Boolean) {
    calls.add(ProxCall.Arm(centreLat, centreLon, radiusM, exitIfOutside))
  }

  override fun disarm() {
    calls.add(ProxCall.Disarm)
  }
}

/** Slice 10.2d design section 2: the proximity trigger follows the evaluation. */
class GeofenceProximityTest {
  private val exec = ProxExecutor()
  private val state = ProxState()
  private val store = ProxStore()
  private val registry = FakeGeofenceRegistry()
  private val native = FakeNativeGeofences()
  private val log = FakeGeofenceLog()
  private val proximity = ProxRecorder()
  private val fresh = FakeFreshFixPort()
  private var wallNow = 1_000_000L
  private var monotonicNow = 50_000L
  private val coordinator =
    GeofenceCoordinator(
      exec, state, store, registry, GeofenceReconciler(registry, native, FakeGeofenceEvents(), log), log,
      proximity = proximity, evaluationFix = fresh, nowWallMs = { wallNow }, nowMonotonicMs = { monotonicNow },
    )
  private val m = 180 / (Math.PI * 6_371_008.8) // degrees per metre

  private fun fix(northM: Double = 0.0, t: Long = 0) = GeofenceFix(northM * m, 0.0, 10.0, t)

  private fun overCapacity() {
    store.rows = listOf(sg(1, lat = 0.001), sg(2, lat = 0.002), sg(3, lat = 0.003))
  }

  private fun evaluate(f: GeofenceFix?, force: Boolean = false) {
    coordinator.request(f, force)
    exec.runAll()
  }

  @Test
  fun overCapacityInGeofencesModeArmsAtTheEvaluationCentreWithHalfTheProximityRadius() {
    overCapacity()
    evaluate(fix(100.0))
    assertEquals(listOf<ProxCall>(ProxCall.Arm(100.0 * m, 0.0, 500.0)), proximity.calls)
    assertTrue(log.lines.contains("geofence proximity: armed"))
  }

  @Test
  fun aProximityRadiusBelowOneKilometreStillArmsAtFiveHundredMetres() {
    overCapacity()
    state.proximityRadius = 300.0
    evaluate(fix())
    assertEquals(500.0, (proximity.calls.single() as ProxCall.Arm).radius)
  }

  @Test
  fun aLargeProximityRadiusArmsAtHalfOfIt() {
    overCapacity()
    state.proximityRadius = 3000.0
    evaluate(fix())
    assertEquals(1500.0, (proximity.calls.single() as ProxCall.Arm).radius)
  }

  @Test
  fun anotherEvaluationAtTheSameCentreDoesNotArmAgain() {
    overCapacity()
    evaluate(fix(100.0))
    evaluate(fix(100.0, t = 1), force = true)
    assertEquals(1, proximity.calls.size)
  }

  @Test
  fun aMovedCentreArmsAgain() {
    overCapacity()
    evaluate(fix(100.0))
    evaluate(fix(2000.0, t = 1), force = true)
    assertEquals(listOf<ProxCall>(ProxCall.Arm(100.0 * m, 0.0, 500.0), ProxCall.Arm(2000.0 * m, 0.0, 500.0)), proximity.calls)
  }

  @Test
  fun atOrUnderCapacityDisarmsOnceAndNotAgain() {
    store.rows = listOf(sg(1, lat = 0.001), sg(2, lat = 0.002))
    evaluate(fix())
    evaluate(fix(10.0, t = 1), force = true)
    assertEquals(listOf<ProxCall>(ProxCall.Disarm), proximity.calls)
    assertEquals(1, log.lines.count { it == "geofence proximity: disarmed" })
  }

  @Test
  fun locationModeDisarmsEvenOverCapacity() {
    overCapacity()
    state.trackingMode = GeofenceTrackingMode.LOCATION
    evaluate(fix())
    assertEquals(listOf<ProxCall>(ProxCall.Disarm), proximity.calls)
  }

  @Test
  fun theFirstEvaluationOfAProcessDisarmsToRemoveALeftoverOfADeadProcess() {
    store.rows = listOf(sg(1))
    evaluate(fix())
    assertEquals(listOf<ProxCall>(ProxCall.Disarm), proximity.calls)
  }

  @Test
  fun leavingOverCapacityDisarmsAfterArming() {
    overCapacity()
    evaluate(fix())
    store.rows = store.rows.take(2)
    evaluate(fix(t = 1), force = true)
    assertEquals(listOf<ProxCall>(ProxCall.Arm(0.0, 0.0, 500.0), ProxCall.Disarm), proximity.calls)
  }

  @Test
  fun stopAndResetDisarms() {
    overCapacity()
    evaluate(fix())
    coordinator.stopAndReset()
    exec.runAll()
    assertEquals(ProxCall.Disarm, proximity.calls.last())
  }

  @Test
  fun disabledDisarms() {
    overCapacity()
    evaluate(fix())
    state.enabled = false
    evaluate(fix(t = 1), force = true)
    assertEquals(ProxCall.Disarm, proximity.calls.last())
  }

  @Test
  fun aProximityExitWithAFreshFixRunsAForcedEvaluationAtThatFix() {
    overCapacity()
    evaluate(fix())
    coordinator.onProximityExit()
    exec.runAll()
    assertEquals(1, fresh.requests)
    assertTrue(log.lines.contains("geofence proximity exit"))
    fresh.answer(0, TFix(5000.0 * m, 0.0, 12.0, 1_000L))
    exec.runAll()
    assertEquals(ProxCall.Arm(5000.0 * m, 0.0, 500.0), proximity.calls.last())
  }

  @Test
  fun aProximityExitWithoutAFreshFixRunsAForcedEvaluationAtTheLastFix() {
    overCapacity()
    evaluate(fix(100.0))
    val before = store.candidateCalls
    coordinator.onProximityExit()
    exec.runAll()
    fresh.answer(0, null)
    exec.runAll()
    assertEquals(before + 1, store.candidateCalls)
  }

  @Test
  fun aProximityExitWithNoFixAtAllLogsTheSkipAndNeverThrows() {
    overCapacity()
    coordinator.onProximityExit()
    exec.runAll()
    fresh.answer(0, null)
    exec.runAll()
    assertTrue(log.lines.contains("geofence evaluation skipped: no fix"))
  }

  // Review fix rule 1: never disarm for lack of a fix.
  @Test
  fun overCapacityWithNoCentreYetNeitherArmsNorDisarmsAndArmsOnceACentreExists() {
    overCapacity()
    evaluate(null, force = true)
    assertEquals(emptyList<ProxCall>(), proximity.calls)
    evaluate(fix(100.0, t = 1))
    assertEquals(listOf<ProxCall>(ProxCall.Arm(100.0 * m, 0.0, 500.0)), proximity.calls)
  }

  // Review fix rule 2: the exit always moves the centre, fix order fresh, triggering location, last fix.
  @Test
  fun aProximityExitWithoutAFreshFixMovesTheCentreToTheTriggeringLocation() {
    overCapacity()
    evaluate(fix(100.0))
    coordinator.onProximityExit(TFix(4000.0 * m, 0.0, 15.0, wallNow))
    exec.runAll()
    fresh.answer(0, null)
    exec.runAll()
    assertEquals(ProxCall.Arm(4000.0 * m, 0.0, 500.0), proximity.calls.last())
  }

  @Test
  fun aFreshFixWinsOverTheTriggeringLocation() {
    overCapacity()
    evaluate(fix(100.0))
    coordinator.onProximityExit(TFix(4000.0 * m, 0.0, 15.0, wallNow))
    exec.runAll()
    fresh.answer(0, TFix(6000.0 * m, 0.0, 12.0, wallNow))
    exec.runAll()
    assertEquals(ProxCall.Arm(6000.0 * m, 0.0, 500.0), proximity.calls.last())
  }

  @Test
  fun aProximityExitReArmsAtTheSameCentreBecauseTheSpentExitMustBeReplaced() {
    overCapacity()
    evaluate(fix(100.0))
    coordinator.onProximityExit(TFix(100.0 * m, 0.0, 15.0, wallNow))
    exec.runAll()
    fresh.answer(0, null)
    exec.runAll()
    assertEquals(listOf<ProxCall>(ProxCall.Arm(100.0 * m, 0.0, 500.0), ProxCall.Arm(100.0 * m, 0.0, 500.0)), proximity.calls)
  }

  // Review fix rule 8: the old centre is all there is, and the device is already outside it, so the re-arm must fire at once.
  @Test
  fun aProximityExitWithNoFixAnywhereReArmsAtTheLastCentreWithAnInitialExit() {
    overCapacity()
    evaluate(fix(100.0))
    coordinator.onProximityExit()
    exec.runAll()
    fresh.answer(0, null)
    exec.runAll()
    assertEquals(listOf<ProxCall>(ProxCall.Arm(100.0 * m, 0.0, 500.0), ProxCall.Arm(100.0 * m, 0.0, 500.0, exitIfOutside = true)), proximity.calls)
  }

  @Test
  fun anUnusableTriggeringLocationCountsAsNoFix() {
    overCapacity()
    evaluate(fix(100.0))
    coordinator.onProximityExit(TFix(4000.0 * m, 0.0, 0.0, wallNow))
    exec.runAll()
    fresh.answer(0, null)
    exec.runAll()
    assertEquals(ProxCall.Arm(100.0 * m, 0.0, 500.0, exitIfOutside = true), proximity.calls.last())
  }

  private fun exitWithoutFix(index: Int) {
    coordinator.onProximityExit()
    exec.runAll()
    fresh.answer(index, null)
    exec.runAll()
  }

  @Test
  fun theThirdExitInARowWithoutAFixReArmsPlainlySoNoFixCannotLoop() {
    overCapacity()
    evaluate(fix(100.0))
    exitWithoutFix(0)
    exitWithoutFix(1)
    exitWithoutFix(2)
    assertEquals(listOf(false, true, true, false), proximity.calls.map { (it as ProxCall.Arm).exitIfOutside })
    assertEquals(1, log.lines.count { it == "geofence proximity: no fix after repeated exits" })
  }

  @Test
  fun aUsableFixBetweenExitsResetsTheLoopGuard() {
    overCapacity()
    evaluate(fix(100.0))
    exitWithoutFix(0)
    exitWithoutFix(1)
    coordinator.onFix(fix(100.0, t = 2))
    exec.runAll()
    exitWithoutFix(2)
    assertEquals(true, (proximity.calls.last() as ProxCall.Arm).exitIfOutside)
  }

  @Test
  fun aSpentExitReArmedByAnEvaluationWhoseOwnFixIsUnusableStillArmsWithAnInitialExit() {
    overCapacity()
    evaluate(fix(100.0))
    coordinator.onProximityExit()
    exec.runAll()
    store.failCandidates = true
    fresh.answer(0, null)
    exec.runAll()
    store.failCandidates = false
    evaluate(GeofenceFix(4000.0 * m, 0.0, 0.0, 1), force = true)
    assertEquals(ProxCall.Arm(100.0 * m, 0.0, 500.0, exitIfOutside = true), proximity.calls.last())
  }

  @Test
  fun stopAndResetClearsTheLoopGuard() {
    overCapacity()
    evaluate(fix(100.0))
    exitWithoutFix(0)
    exitWithoutFix(1)
    coordinator.stopAndReset()
    exec.runAll()
    evaluate(null, force = true)
    exitWithoutFix(2)
    assertEquals(ProxCall.Arm(100.0 * m, 0.0, 500.0, exitIfOutside = true), proximity.calls.last())
  }

  @Test
  fun aSpentExitReArmedByALaterEvaluationWithAUsableFixArmsPlainly() {
    overCapacity()
    evaluate(fix(100.0))
    coordinator.onProximityExit()
    exec.runAll()
    store.failCandidates = true
    fresh.answer(0, null)
    exec.runAll()
    store.failCandidates = false
    evaluate(fix(100.0, t = 1), force = true)
    assertEquals(ProxCall.Arm(100.0 * m, 0.0, 500.0), proximity.calls.last())
  }

  @Test
  fun theExitCompletionRunsOnceAfterTheEvaluationAndReArm() {
    overCapacity()
    evaluate(fix(100.0))
    val armsWhenDone = mutableListOf<Int>()
    coordinator.onProximityExit(TFix(4000.0 * m, 0.0, 15.0, wallNow)) { armsWhenDone.add(proximity.calls.size) }
    exec.runAll()
    assertEquals(emptyList<Int>(), armsWhenDone)
    fresh.answer(0, null)
    exec.runAll()
    assertEquals(listOf(2), armsWhenDone)
  }

  @Test
  fun theExitCompletionStillRunsWhenTheEvaluationThrows() {
    overCapacity()
    evaluate(fix(100.0))
    var done = 0
    coordinator.onProximityExit(TFix(4000.0 * m, 0.0, 15.0, wallNow)) { done++ }
    exec.runAll()
    store.failCandidates = true
    fresh.answer(0, null)
    exec.runAll()
    assertEquals(1, done)
  }

  // Review fix rule 4: a fresh or triggering fix gets a real monotonic time from the injected clocks.
  // The stream fix 59 s after the exit fix's monotonic time is inside the 60 s window, 61 s after it is not; so the exit fix must sit
  // exactly at now - age (48_000 here): without the age or with the wrong sign the second stream fix would not evaluate.
  @Test
  fun aFreshFixIsPlacedOnTheMonotonicClockByItsAge() {
    overCapacity()
    evaluate(fix(100.0, t = 40_000))
    coordinator.onProximityExit()
    exec.runAll()
    fresh.answer(0, TFix(100.0 * m, 0.0, 12.0, wallNow - 2_000L))
    exec.runAll()
    var before = store.candidateCalls
    coordinator.onFix(GeofenceFix(100.0 * m, 0.0, 10.0, 48_000L + 59_000L, wallNow + 59_000L))
    exec.runAll()
    assertEquals(before, store.candidateCalls, "59 s after the exit fix: not due")
    coordinator.onFix(GeofenceFix(100.0 * m, 0.0, 10.0, 48_000L + 61_000L, wallNow + 61_000L))
    exec.runAll()
    assertEquals(before + 1, store.candidateCalls, "61 s after the exit fix: due")
  }

  @Test
  fun aTriggeringLocationIsPlacedOnTheMonotonicClockByItsAge() {
    overCapacity()
    evaluate(fix(100.0, t = 40_000))
    coordinator.onProximityExit(TFix(100.0 * m, 0.0, 15.0, wallNow - 3_000L))
    exec.runAll()
    fresh.answer(0, null)
    exec.runAll()
    val before = store.candidateCalls
    coordinator.onFix(GeofenceFix(100.0 * m, 0.0, 10.0, 47_000L + 59_000L, wallNow + 59_000L))
    exec.runAll()
    assertEquals(before, store.candidateCalls)
    coordinator.onFix(GeofenceFix(100.0 * m, 0.0, 10.0, 47_000L + 61_000L, wallNow + 61_000L))
    exec.runAll()
    assertEquals(before + 1, store.candidateCalls)
  }

  @Test
  fun aTriggeringLocationWithUnknownTimeCountsAsJustNow() {
    overCapacity()
    evaluate(fix(100.0, t = 40_000))
    coordinator.onProximityExit(TFix(100.0 * m, 0.0, 15.0, 0L))
    exec.runAll()
    fresh.answer(0, null)
    exec.runAll()
    val before = store.candidateCalls
    coordinator.onFix(GeofenceFix(100.0 * m, 0.0, 10.0, 50_000L + 59_000L, wallNow + 59_000L))
    exec.runAll()
    assertEquals(before, store.candidateCalls, "now is 50_000, so 59 s later is not due")
    coordinator.onFix(GeofenceFix(100.0 * m, 0.0, 10.0, 50_000L + 61_000L, wallNow + 61_000L))
    exec.runAll()
    assertEquals(before + 1, store.candidateCalls)
  }

  // Review finding 1: the spent exit stays pending until an arm actually happens.
  @Test
  fun aProximityExitWhoseEvaluationThrowsStillReArmsAtTheSameCentreOnTheNextEvaluation() {
    overCapacity()
    evaluate(fix(100.0))
    coordinator.onProximityExit(TFix(100.0 * m, 0.0, 15.0, wallNow))
    exec.runAll()
    store.failCandidates = true
    fresh.answer(0, null)
    exec.runAll()
    assertEquals(1, proximity.calls.size, "the failed evaluation armed nothing")
    store.failCandidates = false
    evaluate(fix(100.0, t = 1), force = true)
    assertEquals(listOf<ProxCall>(ProxCall.Arm(100.0 * m, 0.0, 500.0), ProxCall.Arm(100.0 * m, 0.0, 500.0)), proximity.calls)
  }

  @Test
  fun userGeofencesRegisteredInGeofencesModeStayWhenTheModeSwitchesToLocation() {
    store.rows = listOf(sg(1, lat = 0.001), sg(2, lat = 0.002))
    evaluate(fix())
    val added = native.addCalls.size
    state.trackingMode = GeofenceTrackingMode.LOCATION
    evaluate(fix(t = 1), force = true)
    assertTrue(native.removeCalls.isEmpty())
    assertEquals(added, native.addCalls.size)
  }
}
