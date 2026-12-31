package wisetracker.core

import kotlin.math.abs

/** Runs one location case (key locationSteps). Returns the failures, empty when it passes. */
object LocationCases {
  private fun num(v: Any?): Double = if (v is String) v.toDouble() else (v as Double)
  private fun long(v: Any?): Long = (v as Double).toLong()

  @Suppress("UNCHECKED_CAST")
  private fun rawFix(j: Map<String, Any?>) =
    RawFix(
      lat = num(j["lat"]),
      lon = num(j["lon"]),
      accuracyM = num(j["acc"]),
      recordedWallMs = long(j["wall"]),
      recordedProtectedMs = long(j["prot"]),
      receivedProtectedMs = long(j["recv"]),
      simulated = j["sim"] as? Boolean ?: false,
    )

  @Suppress("UNCHECKED_CAST")
  fun run(json: Map<String, Any?>): List<String> {
    val failures = mutableListOf<String>()
    val journey = json["journey"] as Map<String, Any?>
    val sampler = Sampler(long(journey["startedAtMs"]), long(journey["limitAtMs"]))
    val steps = (json["locationSteps"] as? List<Map<String, Any?>>) ?: emptyList()
    if (steps.isEmpty()) failures.add("case has no steps")
    steps.forEachIndexed { i, step ->
      val op = step["op"] as? String ?: "?"
      val label = "step ${i + 1} ($op)"
      val expect = step["expect"] as? Map<String, Any?>
      if (expect == null) {
        if (op == "endCalled") sampler.endCalled(long(step["atMs"])) else failures.add("$label: no expect")
        return@forEachIndexed
      }
      when (op) {
        "distance" -> {
          val a = step["a"] as List<Double>
          val b = step["b"] as List<Double>
          val d = haversineMeters(a[0], a[1], b[0], b[1])
          if (abs(d - num(expect["meters"])) > num(expect["tol"])) {
            failures.add("$label: expected ${expect["meters"]} m, got $d")
          }
        }
        "fix" -> {
          val d = sampler.accept(rawFix(step["fix"] as Map<String, Any?>))
          val (decision, reason) =
            when (d) {
              is Decision.Save -> "save" to d.reason.wire
              Decision.Skip -> "skip" to null
              is Decision.Reject -> "reject" to d.reason.wire
            }
          if (decision != expect["decision"]) failures.add("$label: expected ${expect["decision"]}, got $decision ${reason ?: ""}")
          val wantReason = expect["reason"] as? String
          if (wantReason != null && wantReason != reason) failures.add("$label: expected reason $wantReason, got ${reason ?: "none"}")
          val wantMovement = expect["movement"] as? String
          if (wantMovement != null && wantMovement != sampler.movement.wire) {
            failures.add("$label: expected $wantMovement, got ${sampler.movement.wire}")
          }
        }
        "finish" -> {
          val f = sampler.finish()
          val want = expect["decision"] as String
          if ((f != null) != (want == "save")) failures.add("$label: expected $want, got ${if (f == null) "none" else "save"}")
          val p = expect["prot"]
          if (f != null && p != null && f.fix.recordedProtectedMs != long(p)) failures.add("$label: wrong location kept")
          val r = expect["reason"] as? String
          if (f != null && r != null && r != f.reason.wire) failures.add("$label: expected reason $r, got ${f.reason.wire}")
        }
        "tick" -> {
          val got = sampler.tick(long(step["nowMs"]), step["known"] as Boolean).map { "${it.kind.wire}@${it.sinceMs}" }
          val want = (expect["events"] as List<Map<String, Any?>>).map { "${it["kind"]}@${long(it["sinceMs"])}" }
          if (got != want) failures.add("$label: expected $want, got $got")
        }
        else -> failures.add("$label: unknown op")
      }
    }
    return failures
  }
}
