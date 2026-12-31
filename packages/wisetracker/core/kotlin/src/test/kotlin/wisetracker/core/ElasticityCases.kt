package wisetracker.core

import kotlin.math.abs

object ElasticityCases {
  private fun optDouble(v: Any?): Double? =
    when (v) {
      null -> null
      is Number -> v.toDouble()
      is String ->
        when (v) {
          "NaN" -> Double.NaN
          "Infinity" -> Double.POSITIVE_INFINITY
          else -> v.toDoubleOrNull()
        }
      else -> null
    }

  private fun parseSettings(raw: Map<String, Any?>): ElasticitySettings {
    val strategyRaw = raw["roundingStrategy"] as? String ?: "roundUp"
    val strategy = ElasticityRoundingStrategy.fromWireName(strategyRaw)
    return ElasticitySettings(
      distanceFilter = optDouble(raw["distanceFilter"]) ?: 10.0,
      disableElasticity = raw["disableElasticity"] as? Boolean ?: false,
      elasticityMultiplier = optDouble(raw["elasticityMultiplier"]) ?: 1.0,
      trackingAccuracyThreshold = optDouble(raw["trackingAccuracyThreshold"]) ?: 100.0,
      roundingStrategy = strategy,
    )
  }

  @Suppress("UNCHECKED_CAST")
  fun run(json: Map<String, Any?>): List<String> {
    val failures = mutableListOf<String>()
    val cases = json["elasticityCases"] as? List<Map<String, Any?>> ?: return listOf("no elasticityCases")
    if (cases.isEmpty()) return listOf("no elasticityCases")

    for (c in cases) {
      val id = c["id"] as? String ?: "?"
      var settings = parseSettings(c["settings"] as? Map<String, Any?> ?: emptyMap())
      val tracker = ElasticityTracker(settings)
      val steps = c["steps"] as? List<Map<String, Any?>> ?: emptyList()
      for ((idx, step) in steps.withIndex()) {
        val op = step["op"] as? String ?: "?"
        val label = "$id step ${idx + 1} ($op)"
        val expect = step["expect"] as? Map<String, Any?> ?: emptyMap()
        val result =
          when (op) {
            "update" -> {
              val speed = optDouble(step["speed"])
              val acc = optDouble(step["accuracy"]) ?: 0.0
              tracker.update(speed = speed, accuracy = acc, settings = settings)
            }
            "reset" -> {
              settings = parseSettings(step["settings"] as? Map<String, Any?> ?: emptyMap())
              tracker.reset(settings)
            }
            else -> {
              failures.add("$label: unknown op")
              continue
            }
          }
        val wantEff = optDouble(expect["effective"])
        if (wantEff != null && abs(result.effectiveDistanceFilter - wantEff) > 1e-6) {
          failures.add("$label: expected effective $wantEff, got ${result.effectiveDistanceFilter}")
        }
        val wantChanged = expect["changed"] as? Boolean
        if (wantChanged != null && result.changed != wantChanged) {
          failures.add("$label: expected changed=$wantChanged, got ${result.changed}")
        }
      }
    }
    return failures
  }
}
