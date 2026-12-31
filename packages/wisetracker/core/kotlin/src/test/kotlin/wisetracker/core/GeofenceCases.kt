package wisetracker.core

import kotlin.math.abs

/** Runs the shared cases in shared-tests/geofences/ (slice 10.1a). Numbers in results are doubles, like the expected values. */
object GeofenceCases {
  val functions =
    setOf(
      "validateGeofence",
      "geoBox",
      "haversine",
      "selectGeofences",
      "geofenceTrigger",
      "geofenceTransition",
      "pendingExitCheck",
      "pathEvidenceFind",
      "pathEvidencePrune",
      "dwellIsDue",
      "dwellDecideDue",
      "dwellKeepUpdates",
      "wakePlan",
    )

  @Suppress("UNCHECKED_CAST")
  fun run(function: String, args: List<Any?>): Any? {
    val a = args[0] as Map<String, Any?>
    return when (function) {
      "validateGeofence" ->
        when (val r = GeofenceValidator.validate(a)) {
          is GeofenceDefinition ->
            mapOf(
              "ok" to
                mapOf(
                  "identifier" to r.identifier,
                  "latitude" to r.latitude,
                  "longitude" to r.longitude,
                  "radius" to r.radius,
                  "notifyOnEntry" to r.notifyOnEntry,
                  "notifyOnExit" to r.notifyOnExit,
                  "notifyOnDwell" to r.notifyOnDwell,
                  "loiteringDelay" to r.loiteringDelayMs.toDouble(),
                  // Round-trip through JSON so nested numbers are doubles, like the expected value.
                  "extras" to r.extras?.let { Json.parse(JsonText.write(it)) },
                )
            )
          is GeofenceInvalid -> mapOf("invalid" to mapOf("field" to r.field))
        }
      "geoBox" ->
        GeoBox.around(num(a["lat"]), num(a["lon"]), num(a["distance"])).map {
          mapOf("minLat" to it.minLat, "maxLat" to it.maxLat, "minLon" to it.minLon, "maxLon" to it.maxLon)
        }
      "haversine" -> GeoMath.haversineMeters(num(a["lat1"]), num(a["lon1"]), num(a["lat2"]), num(a["lon2"]))
      "selectGeofences" -> {
        val l = a["location"] as Map<String, Any?>
        val candidates = (a["candidates"] as List<Map<String, Any?>>).map(::stored)
        GeofenceSelector.select(
            GeofenceFix(num(l["lat"]), num(l["lon"]), num(l["accuracy"])),
            candidates,
            num(a["capacity"]).toInt(),
            num(a["proximityRadius"]),
            a["maxRegisterableRadius"]?.let(::num),
          )
          .map { it.id.toDouble() }
      }
      "geofenceTrigger" -> {
        val last = (a["last"] as Map<String, Any?>?)?.let { GeofenceLast(num(it["lat"]), num(it["lon"]), num(it["monotonicMs"]).toLong()) }
        val f = a["fix"] as Map<String, Any?>
        GeofenceTrigger.shouldEvaluate(
          last,
          GeofenceFix(num(f["lat"]), num(f["lon"]), num(f["accuracy"]), num(f["monotonicMs"]).toLong()),
          num(a["proximityRadius"]),
        )
      }
      "geofenceTransition" ->
        decisionMap(
          GeofenceTransitionMachine.decide(
            tGeofence(a["geofence"]),
            TAction.valueOf(a["action"] as String),
            tFix(a["fix"])!!,
            num(a["nowMs"]).toLong(),
            DwellMode.valueOf(a["dwellMode"] as String),
            tFix(a["visit"]),
          )
        )
      "pendingExitCheck" -> decisionMap(PendingExitRules.check(tGeofence(a["geofence"]), tFix(a["fix"]), num(a["nowMs"]).toLong()))
      "pathEvidenceFind" ->
        PathEvidence.findVisit(
            tGeofence(a["geofence"]),
            tFixes(a["points"]),
            num(a["untilMs"]).toLong(),
            num(a["maxImpliedSpeedMps"]),
          )
          ?.let(::fixMap)
      "pathEvidencePrune" -> PathEvidence.prune(tFixes(a["points"]), num(a["nowMs"]).toLong()).map(::fixMap)
      "dwellIsDue" -> DwellRules.isDue(tGeofence(a["geofence"]), num(a["nowMs"]).toLong())
      "dwellDecideDue" -> decisionMap(DwellRules.decideDue(tGeofence(a["geofence"]), tFix(a["fix"])!!, num(a["nowMs"]).toLong()))
      "dwellKeepUpdates" -> DwellRules.keepUpdates((a["geofences"] as List<Any?>).map(::tGeofence))
      "wakePlan" ->
        GeofenceWakePlan.of(
            enabled = a["enabled"] as Boolean,
            mode = GeofenceTrackingMode.valueOf(a["mode"] as String),
            storedCount = num(a["storedCount"]).toInt(),
            capacity = num(a["capacity"]).toInt(),
            highAccuracy = a["highAccuracy"] as Boolean,
            platform = ConfigPlatform.valueOf(a["platform"] as String),
          )
          .let { mapOf("proximity" to it.proximity, "highAccuracyUpdates" to it.highAccuracyUpdates) }
      else -> error("unknown function: $function")
    }
  }

  private val transitionFunctions = functions - setOf("validateGeofence", "geoBox", "haversine", "selectGeofences", "geofenceTrigger")

  /** Transition-core results compare structurally; lat/lon within 1e-9 degrees, every other number within 1e-6. */
  private fun deepMatches(key: String?, expected: Any?, actual: Any?): Boolean =
    when {
      expected is Number && actual is Number ->
        abs(expected.toDouble() - actual.toDouble()) <= (if (key == "lat" || key == "lon") 1e-9 else 1e-6)
      expected is Map<*, *> && actual is Map<*, *> ->
        expected.keys == actual.keys && expected.all { (k, v) -> deepMatches(k as String, v, actual[k]) }
      expected is List<*> && actual is List<*> -> expected.size == actual.size && expected.indices.all { deepMatches(key, expected[it], actual[it]) }
      else -> expected == actual
    }

  private fun fixMap(f: TFix): Map<String, Any?> =
    mapOf("lat" to f.lat, "lon" to f.lon, "accuracy" to f.accuracy, "timeMs" to f.timeMs.toDouble())

  private fun decisionMap(d: TDecision): Map<String, Any?> =
    mapOf(
      "state" to d.state.toDouble(),
      "emits" to d.emits.map { mapOf("action" to it.action.name, "fix" to fixMap(it.fix)) },
      "reject" to d.reject,
      "pending" to d.pending.name,
      "freshFix" to d.freshFix,
      "dwell" to d.dwell.name,
      "dwellDueAtMs" to d.dwellDueAtMs?.toDouble(),
    )

  @Suppress("UNCHECKED_CAST")
  private fun tFix(v: Any?): TFix? =
    (v as Map<String, Any?>?)?.let { TFix(num(it["lat"]), num(it["lon"]), num(it["accuracy"]), num(it["timeMs"]).toLong()) }

  @Suppress("UNCHECKED_CAST") private fun tFixes(v: Any?): List<TFix> = (v as List<Any?>).map { tFix(it)!! }

  @Suppress("UNCHECKED_CAST")
  private fun tGeofence(v: Any?): TGeofence {
    val m = v as Map<String, Any?>
    return TGeofence(
      lat = num(m["lat"]),
      lon = num(m["lon"]),
      radius = num(m["radius"]),
      notifyOnEntry = m["notifyOnEntry"] as Boolean,
      notifyOnExit = m["notifyOnExit"] as Boolean,
      notifyOnDwell = m["notifyOnDwell"] as Boolean,
      loiteringDelayMs = num(m["loiteringDelayMs"]).toLong(),
      entryState = num(m["entryState"]).toInt(),
      pendingExitAtMs = m["pendingExitAtMs"]?.let { num(it).toLong() },
      pendingExitFix = tFix(m["pendingExitFix"]),
      dwellDueAtMs = m["dwellDueAtMs"]?.let { num(it).toLong() },
    )
  }

  /** Exact comparison, except geoBox (1e-9 degrees) and haversine (1e-6 m). */
  @Suppress("UNCHECKED_CAST")
  fun matches(function: String, expected: Any?, actual: Any?): Boolean =
    when (function) {
      in transitionFunctions -> deepMatches(null, expected, actual)
      "haversine" -> abs((expected as Double) - (actual as Double)) <= 1e-6
      "geoBox" -> {
        val e = expected as List<Map<String, Double>>
        val a = actual as List<Map<String, Double>>
        e.size == a.size && e.indices.all { i -> e[i].keys == a[i].keys && e[i].all { (k, v) -> abs(v - a[i][k]!!) <= 1e-9 } }
      }
      else -> expected == actual
    }

  private fun num(v: Any?): Double = (v as Number).toDouble()

  private fun stored(m: Map<String, Any?>): StoredGeofence {
    val id = num(m["id"]).toLong()
    return StoredGeofence(
      id,
      GeofenceDefinition("g$id", num(m["latitude"]), num(m["longitude"]), num(m["radius"]), false, false, false, 0L, null),
      num(m["entryState"]).toInt(),
      0,
      null,
    )
  }
}
