package wisetracker.core

import kotlin.math.abs

object OdometerCases {
  private fun optDouble(v: Any?): Double? =
    when (v) {
      null -> null
      is Number -> v.toDouble()
      is String -> v.toDoubleOrNull()
      else -> null
    }

  private fun parseSettings(raw: Map<String, Any?>): OdometerSettings =
    OdometerSettings(
      accuracyThreshold = optDouble(raw["accuracyThreshold"]) ?: 20.0,
      useKalmanFilter = raw["useKalmanFilter"] as? Boolean ?: true,
      kalmanProfile = KalmanProfile.fromString(raw["kalmanProfile"] as? String ?: "Default"),
      policy = LocationFilterPolicy.fromString(raw["policy"] as? String ?: "Adjust"),
      maxImpliedSpeed = optDouble(raw["maxImpliedSpeed"]) ?: 60.0,
    )

  private fun parseFix(raw: Map<String, Any?>): LocationFix {
    val tMs = (raw["tMs"] as? Number)?.toLong() ?: 0L
    return LocationFix(
      uuid = raw["uuid"] as? String ?: "odo-$tMs",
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
    val cases = json["odometerCases"] as? List<Map<String, Any?>> ?: return listOf("no odometerCases")
    if (cases.isEmpty()) return listOf("no odometerCases")

    for (c in cases) {
      val id = c["id"] as? String ?: "?"
      var bootId = c["bootId"] as? String ?: "boot-1"
      var settings = parseSettings(c["settings"] as? Map<String, Any?> ?: emptyMap())
      var state = OdometerState()
      val steps = c["steps"] as? List<Map<String, Any?>> ?: emptyList()

      for ((idx, step) in steps.withIndex()) {
        val op = step["op"] as? String ?: "?"
        val label = "$id step ${idx + 1} ($op)"
        val expect = step["expect"] as? Map<String, Any?> ?: emptyMap()

        when (op) {
          "setSettings" -> {
            settings = parseSettings(step["settings"] as? Map<String, Any?> ?: emptyMap())
            continue
          }
          "setBootId" -> {
            bootId = step["bootId"] as? String ?: bootId
            continue
          }
          "roundTripJson" -> {
            val encoded = state.toJson()
            val decoded = OdometerState.fromJson(encoded)
            if (decoded == null) {
              failures.add("$label: fromJson returned null for $encoded")
              continue
            }
            if (decoded != state) {
              failures.add("$label: roundTrip mismatch: $decoded vs $state")
            }
            state = decoded
            continue
          }
          "stop" -> state = state.onStop()
          "resetTo" -> {
            val valNum = optDouble(step["value"]) ?: 0.0
            state = state.resetTo(value = valNum, anchorFix = null, currentBootId = null)
          }
          "accept" -> {
            val fix = parseFix(step["fix"] as? Map<String, Any?> ?: emptyMap())
            val isMoving = step["isMoving"] as? Boolean ?: true
            state = state.accept(fix = fix, settings = settings, isMoving = isMoving, currentBootId = bootId)
          }
          "compareProfiles" -> {
            val rawFixes = step["fixes"] as? List<Map<String, Any?>> ?: emptyList()
            val fixes = rawFixes.map(::parseFix)
            val totals = mutableMapOf<String, Double>()
            for (profile in listOf(KalmanProfile.CONSERVATIVE, KalmanProfile.DEFAULT, KalmanProfile.AGGRESSIVE)) {
              var s = OdometerState()
              val pSettings = settings.copy(kalmanProfile = profile)
              for (f in fixes) {
                s = s.accept(fix = f, settings = pSettings, isMoving = true, currentBootId = bootId)
              }
              totals[profile.wireName] = s.total
            }
            val order = expect["strictOrder"] as? List<String> ?: emptyList()
            for (i in 0 until order.size - 1) {
              val a = totals[order[i]] ?: 0.0
              val b = totals[order[i + 1]] ?: 0.0
              if (!(a < b)) {
                failures.add("$label: expected ${order[i]} ($a) < ${order[i + 1]} ($b)")
              }
            }
            continue
          }
          else -> {
            failures.add("$label: unknown op")
            continue
          }
        }

        val wantTotal = optDouble(expect["total"])
        if (wantTotal != null) {
          val tol = optDouble(expect["tol"]) ?: 0.01
          if (abs(state.total - wantTotal) > tol) {
            failures.add("$label: expected total $wantTotal ± $tol, got ${state.total}")
          }
        }
        val wantError = optDouble(expect["error"])
        if (wantError != null && abs(state.error - wantError) > 1e-6) {
          failures.add("$label: expected error $wantError, got ${state.error}")
        }
        val minError = optDouble(expect["minError"])
        if (minError != null && state.error < minError) {
          failures.add("$label: expected error >= $minError, got ${state.error}")
        }
        val wantAnchor = expect["hasAnchor"] as? Boolean
        if (wantAnchor != null && (state.anchor != null) != wantAnchor) {
          failures.add("$label: expected hasAnchor=$wantAnchor, got ${state.anchor != null}")
        }
      }
    }
    return failures
  }
}
