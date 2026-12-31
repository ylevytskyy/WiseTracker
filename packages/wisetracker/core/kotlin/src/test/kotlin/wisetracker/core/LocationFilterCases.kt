package wisetracker.core

import kotlin.math.abs

object LocationFilterCases {
  private fun optDouble(v: Any?): Double? =
    when (v) {
      null -> null
      is Number -> v.toDouble()
      is String -> if (v == "NaN") Double.NaN else v.toDoubleOrNull()
      else -> null
    }

  private fun parseSettings(raw: Map<String, Any?>): LocationFilterSettings {
    val policyRaw = raw["policy"] as? String ?: "Conservative"
    return LocationFilterSettings(
      policy = LocationFilterPolicy.fromString(policyRaw),
      trackingAccuracyThreshold = optDouble(raw["trackingAccuracyThreshold"]) ?: 100.0,
      maxImpliedSpeed = optDouble(raw["maxImpliedSpeed"]) ?: 60.0,
      burstWindowSeconds = optDouble(raw["burstWindowSeconds"]) ?: 10.0,
      maxBurstDistanceMeters = optDouble(raw["maxBurstDistanceMeters"]) ?: 300.0,
      rollingWindow = (optDouble(raw["rollingWindow"]) ?: 5.0).toInt(),
      filterDebug = raw["filterDebug"] as? Boolean ?: false,
    )
  }

  private fun parseFix(raw: Map<String, Any?>): LocationFix {
    val tMs = (raw["tMs"] as? Number)?.toLong() ?: 0L
    return LocationFix(
      uuid = raw["uuid"] as? String ?: "fix-$tMs",
      latitude = optDouble(raw["lat"]) ?: 0.0,
      longitude = optDouble(raw["lon"]) ?: 0.0,
      accuracy = optDouble(raw["acc"]) ?: 0.0,
      speed = optDouble(raw["speed"]),
      timestampMs = 1_700_000_000_000L + tMs,
      elapsedRealtimeMs = tMs,
    )
  }

  @Suppress("UNCHECKED_CAST")
  fun run(json: Map<String, Any?>): List<String> {
    val failures = mutableListOf<String>()
    val cases = json["locationFilterCases"] as? List<Map<String, Any?>> ?: return listOf("no locationFilterCases")
    if (cases.isEmpty()) return listOf("no locationFilterCases")

    for (c in cases) {
      val id = c["id"] as? String ?: "?"
      var settings = parseSettings(c["settings"] as? Map<String, Any?> ?: emptyMap())
      val filter = LocationFilter()
      val steps = c["steps"] as? List<Map<String, Any?>> ?: emptyList()
      for ((idx, step) in steps.withIndex()) {
        val op = step["op"] as? String ?: "?"
        val label = "$id step ${idx + 1} ($op)"
        when (op) {
          "setSettings" -> settings = parseSettings(step["settings"] as? Map<String, Any?> ?: emptyMap())
          "reset" -> filter.reset()
          "evaluate" -> {
            val fix = parseFix(step["fix"] as? Map<String, Any?> ?: emptyMap())
            val activeDF = optDouble(step["activeDistanceFilter"]) ?: 0.0
            val decision = filter.evaluate(fix, settings = settings, activeDistanceFilter = activeDF)
            val expect = step["expect"] as? Map<String, Any?> ?: emptyMap()
            val wantDecision = expect["decision"] as? String ?: ""
            when (decision) {
              is LocationFilterDecision.Accept -> {
                if (wantDecision != "accept") {
                  failures.add("$label: expected $wantDecision, got accept(step=${decision.acceptedStepMeters})")
                  continue
                }
                val wantStep = optDouble(expect["step"])
                if (wantStep != null) {
                  val tol = optDouble(expect["tol"]) ?: 0.01
                  if (abs(decision.acceptedStepMeters - wantStep) > tol) {
                    failures.add("$label: expected step $wantStep ± $tol, got ${decision.acceptedStepMeters}")
                  }
                }
                val maxStep = optDouble(expect["maxStep"])
                if (maxStep != null && decision.acceptedStepMeters > maxStep) {
                  failures.add("$label: expected step <= $maxStep, got ${decision.acceptedStepMeters}")
                }
                val wantLat = optDouble(expect["lat"])
                if (wantLat != null && decision.original.latitude != wantLat) {
                  failures.add("$label: expected preserved lat $wantLat, got ${decision.original.latitude}")
                }
                val wantLon = optDouble(expect["lon"])
                if (wantLon != null && decision.original.longitude != wantLon) {
                  failures.add("$label: expected preserved lon $wantLon, got ${decision.original.longitude}")
                }
              }
              is LocationFilterDecision.Reject -> {
                if (wantDecision != "reject") {
                  failures.add("$label: expected $wantDecision, got reject(${decision.reason.wireName})")
                  continue
                }
                val wantReason = expect["reason"] as? String
                if (wantReason != null && decision.reason.wireName != wantReason) {
                  failures.add("$label: expected reason $wantReason, got ${decision.reason.wireName}")
                }
                val wantThreshold = optDouble(expect["threshold"])
                if (wantThreshold != null && abs(decision.threshold - wantThreshold) > 1e-6) {
                  failures.add("$label: expected threshold $wantThreshold, got ${decision.threshold}")
                }
                val wantLat = optDouble(expect["lat"])
                if (wantLat != null && decision.original.latitude != wantLat) {
                  failures.add("$label: expected preserved lat $wantLat, got ${decision.original.latitude}")
                }
                val wantLon = optDouble(expect["lon"])
                if (wantLon != null && decision.original.longitude != wantLon) {
                  failures.add("$label: expected preserved lon $wantLon, got ${decision.original.longitude}")
                }
              }
              is LocationFilterDecision.Ignore -> {
                if (wantDecision != "ignore") {
                  failures.add("$label: expected $wantDecision, got ignore(${decision.reason})")
                  continue
                }
                val wantReason = expect["reason"] as? String
                if (wantReason != null && decision.reason != wantReason) {
                  failures.add("$label: expected ignore reason $wantReason, got ${decision.reason}")
                }
              }
            }
          }
          else -> failures.add("$label: unknown op")
        }
      }
    }
    return failures
  }
}
