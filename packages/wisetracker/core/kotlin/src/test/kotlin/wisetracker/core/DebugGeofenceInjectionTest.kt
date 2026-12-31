package wisetracker.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class RecordingTarget(var pending: Int = 0) : DebugGeofenceTarget {
  val transitions = mutableListOf<GeofenceNativeTransition>()
  val fixes = mutableListOf<GeofenceFix>()

  override fun transition(t: GeofenceNativeTransition, done: () -> Unit) {
    transitions.add(t)
    done()
  }

  override fun fix(fix: GeofenceFix) {
    fixes.add(fix)
  }

  override fun pendingCount(): Int = pending
}

class DebugGeofenceInjectionTest {
  private val centreLat = -20.0
  private val centreLon = -30.0
  private val geofence =
    StoredGeofence(7, GeofenceDefinition("g", centreLat, centreLon, 100.0, true, true, false, 0, null), 0, 0, null)

  private fun run(
    target: RecordingTarget,
    debuggable: Boolean = true,
    op: String = "transition",
    action: String = "EXIT",
    distance: Double = 110.0,
    accuracy: Double = 200.0,
    stored: StoredGeofence? = geofence,
  ): Map<String, Any> {
    var result: Map<String, Any>? = null
    DebugGeofenceInjection.run(debuggable, op, action, distance, accuracy, stored, target, 1_000_000L, 5_000L) { result = it }
    return result!!
  }

  @Test
  fun aNonDebuggableBuildRejectsAndTouchesNothing() {
    val target = RecordingTarget()
    assertFailsWith<IllegalStateException> { run(target, debuggable = false) }
    assertFailsWith<IllegalStateException> { run(target, debuggable = false, op = "fix") }
    assertTrue(target.transitions.isEmpty() && target.fixes.isEmpty())
  }

  @Test
  fun aTransitionCarriesTheRowRequestIdTheActionAndAFixAtTheAskedDistanceAndAccuracy() {
    val target = RecordingTarget(pending = 1)
    val result = run(target, action = "EXIT", distance = 110.0, accuracy = 200.0)
    val t = target.transitions.single()
    assertEquals(listOf(GeofenceRequestId.of(7)), t.requestIds)
    assertEquals(TAction.EXIT, t.action)
    val fix = t.fix!!
    assertEquals(200.0, fix.accuracy)
    assertEquals(1_000_000L, fix.timeMs)
    assertTrue(abs(GeoMath.haversineMeters(centreLat, centreLon, fix.lat, fix.lon) - 110.0) < 0.01)
    assertEquals(mapOf("ok" to true, "pending" to 1), result)
  }

  @Test
  fun aFixIsFedToTheRuntimeThenAnEmptyTransitionSettlesAfterIt() {
    val target = RecordingTarget(pending = 0)
    val result = run(target, op = "fix", action = "", distance = 0.0, accuracy = 10.0)
    val fix = target.fixes.single()
    assertEquals(5_000L, fix.monotonicMs)
    assertEquals(1_000_000L, fix.timeMs)
    assertTrue(abs(GeoMath.haversineMeters(centreLat, centreLon, fix.lat, fix.lon)) < 0.01)
    assertTrue(target.transitions.single().requestIds.isEmpty())
    assertEquals(mapOf("ok" to true, "pending" to 0), result)
  }

  @Test
  fun badInputIsRejected() {
    val target = RecordingTarget()
    assertFailsWith<IllegalArgumentException> { run(target, op = "nope") }
    assertFailsWith<IllegalArgumentException> { run(target, action = "ENTER_SILENT") }
    assertFailsWith<IllegalArgumentException> { run(target, action = "jump") }
    assertFailsWith<IllegalArgumentException> { run(target, accuracy = 0.0) }
    assertFailsWith<IllegalArgumentException> { run(target, distance = Double.NaN) }
    assertFailsWith<IllegalArgumentException> { run(target, stored = null) }
    assertTrue(target.transitions.isEmpty() && target.fixes.isEmpty())
  }
}
