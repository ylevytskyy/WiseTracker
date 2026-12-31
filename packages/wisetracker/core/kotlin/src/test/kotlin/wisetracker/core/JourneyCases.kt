package wisetracker.core

/** In-memory ports that log every call and can be told to fail. */
class Fakes : ProtectedClock, JourneyStore, KeyPort, TrackingPort, SpaceCheck {
  val calls = mutableListOf<String>()
  var clockMs = 0L
  var spaceReserved = true
  var saveFailsFor = setOf<String>()
  var keyCreateFails = false
  var trackingRequestFails = false
  var trackingStopFails = false
  var clearFails = false
  var loadFails = false
  var trackingMode: Mode? = null
  var stored: JourneyRecord? = null
  var keyPresent = false
  var trackingOn = false

  override fun nowMs() = clockMs

  override fun save(record: JourneyRecord) {
    calls.add("save:" + record.status.wire)
    if (record.status.wire in saveFailsFor) throw PortFailure()
    stored = record
  }

  override fun load(): JourneyRecord? {
    if (loadFails) throw PortFailure()
    return stored
  }

  override fun clear() {
    calls.add("clear")
    if (clearFails) throw PortFailure()
    stored = null
  }

  override fun createKey(journeyId: String) {
    calls.add("createKey")
    if (keyCreateFails) throw PortFailure()
    keyPresent = true
  }

  override fun destroyKey(journeyId: String) {
    calls.add("destroyKey")
    keyPresent = false
  }

  override fun requestTracking(mode: Mode) {
    calls.add("requestTracking")
    if (trackingRequestFails) throw PortFailure()
    trackingOn = true
    trackingMode = mode
  }

  override fun stopTracking() {
    calls.add("stopTracking")
    if (trackingStopFails) throw PortFailure()
    trackingOn = false
    trackingMode = null
  }

  override fun endSpaceReserved() = spaceReserved
}

/** Runs one journey case (a sequence of steps). Returns the failures, empty when it passes. */
@Suppress("UNCHECKED_CAST")
object JourneyCases {
  fun run(json: Map<String, Any?>): List<String> {
    val failures = mutableListOf<String>()
    val setup = json["setup"] as? Map<String, Any?> ?: emptyMap()
    val release = setup["release"] == true
    val f = Fakes()
    fun newCore() = JourneyCore(f, f, f, f, f, release)
    var core = newCore()
    val steps = json["steps"] as? List<Any?> ?: emptyList()
    if (steps.isEmpty()) failures.add("case has no steps")
    for ((i, raw) in steps.withIndex()) {
      val step = raw as Map<String, Any?>
      val command = step["command"] as String
      val label = "step ${i + 1} ($command)"
      applyPorts(f, step["ports"] as? Map<String, Any?>)
      f.calls.clear()
      val args = step["args"] as? Map<String, Any?> ?: emptyMap()
      fun long(key: String) = (args[key] as Double).toLong()
      val result: JourneyResult? =
        when (command) {
          "start" ->
            core.start(
              args["id"] as String,
              args["owner"] as String,
              long("timeLimitMs"),
              long("maxLimitMs"),
              AccessLevel.fromWire(args["accessLevel"] as String),
              args["timeSource"] as String
            )
          "end" -> core.end(args["id"] as String)
          "resume" -> core.resume(args["id"] as String)
          "onLaunch" -> {
            if (args["isNewProcess"] == true) core = newCore()
            core.onLaunch(args["isNewProcess"] == true)
          }
          "onAccessChanged" -> core.onAccessChanged(AccessLevel.fromWire(args["level"] as String))
          "onLocationServices" -> core.onLocationServices(args["on"] as Boolean)
          "tick" -> core.tick(long("nowMs"))
          "locationSaved" -> core.locationSaved(long("atMs"))
          "locationSaveFailed" -> core.locationSaveFailed(long("atMs"))
          "seedLastLocation" -> {
            // Test-only: stands in for the location store (slice 4).
            f.stored = f.stored?.copy(lastLocationAtMs = long("atMs"))
            null
          }
          else -> {
            failures.add("$label: unknown command")
            null
          }
        }
      val expect = step["expect"] as? Map<String, Any?> ?: emptyMap()
      if (expect.isEmpty()) failures.add("$label: no expect")
      val actual = linkedMapOf<String, Any?>()
      if (result != null) actual["result"] = resultJson(result)
      actual["calls"] = f.calls.toList()
      actual["tracking"] = if (f.trackingOn) "on" else "off"
      actual["trackingMode"] = f.trackingMode?.wire
      actual["key"] = if (f.keyPresent) "present" else "absent"
      actual["stored"] = f.stored?.status?.wire
      for ((k, v) in expect) {
        if (!actual.containsKey(k)) failures.add("$label: no such expectation $k")
        else subset(v, actual[k], "$label $k", failures)
      }
    }
    return failures
  }

  private fun applyPorts(f: Fakes, p: Map<String, Any?>?) {
    if (p == null) return
    p["clockMs"]?.let { f.clockMs = (it as Double).toLong() }
    p["spaceReserved"]?.let { f.spaceReserved = it as Boolean }
    p["saveFailsFor"]?.let { f.saveFailsFor = (it as List<Any?>).map { s -> s as String }.toSet() }
    p["keyCreateFails"]?.let { f.keyCreateFails = it as Boolean }
    p["trackingRequestFails"]?.let { f.trackingRequestFails = it as Boolean }
    p["trackingStopFails"]?.let { f.trackingStopFails = it as Boolean }
    p["clearFails"]?.let { f.clearFails = it as Boolean }
    p["loadFails"]?.let { f.loadFails = it as Boolean }
  }

  private fun resultJson(r: JourneyResult): Map<String, Any?> {
    val out = linkedMapOf<String, Any?>("ok" to r.ok)
    r.error?.let { out["error"] = it.name }
    r.state?.let { out["state"] = stateJson(it) }
    return out
  }

  private fun stateJson(s: JourneyRecord): Map<String, Any?> {
    val out = linkedMapOf<String, Any?>("id" to s.id, "status" to s.status.wire)
    s.mode?.let { out["mode"] = it.wire }
    s.pauseReason?.let { out["pauseReason"] = it.wire }
    out["needsResume"] = s.needsResume
    s.lastLocationAtMs?.let { out["lastLocationAtMs"] = it.toDouble() }
    out["offers"] = s.offers.map { it.wire }
    out["gaps"] =
      s.gaps.map { g ->
        val m = linkedMapOf<String, Any?>("fromMs" to g.fromMs.toDouble(), "reason" to g.reason.wire)
        g.toMs?.let { m["toMs"] = it.toDouble() }
        m
      }
    s.endReason?.let { out["endReason"] = it.wire }
    out["stopPending"] = s.stopPending
    out["continuePending"] = s.continuePending
    out["access"] = s.access.wire
    return out
  }

  /** Every key in the expected value must match; arrays must match exactly. */
  private fun subset(e: Any?, a: Any?, path: String, out: MutableList<String>) {
    when (e) {
      is Map<*, *> -> {
        if (a !is Map<*, *>) {
          out.add("$path: expected an object, got $a")
          return
        }
        for ((k, v) in e) {
          if (!a.containsKey(k)) {
            if (v != null) out.add("$path.$k: missing")
          } else subset(v, a[k], "$path.$k", out)
        }
      }
      is List<*> -> {
        if (a !is List<*> || a.size != e.size) out.add("$path: expected $e, got $a")
        else e.indices.forEach { subset(e[it], a[it], "$path[$it]", out) }
      }
      else -> if (e != a) out.add("$path: expected $e, got $a")
    }
  }
}
