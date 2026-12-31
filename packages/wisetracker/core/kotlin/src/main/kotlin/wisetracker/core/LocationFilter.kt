package wisetracker.core

enum class LocationFilterPolicy(val wireName: String) {
  CONSERVATIVE("Conservative"),
  ADJUST("Adjust"),
  PASS_THROUGH("PassThrough");

  companion object {
    fun fromString(raw: String): LocationFilterPolicy =
      when (raw.trim().lowercase()) {
        "conservative" -> CONSERVATIVE
        "adjust" -> ADJUST
        "passthrough", "pass_through" -> PASS_THROUGH
        else -> CONSERVATIVE
      }
  }
}

enum class LocationFilterRejectionReason(val wireName: String) {
  LOW_ACCURACY("low-accuracy"),
  IMPLIED_SPEED("implied-speed"),
  OUTLIER_CAPPED("outlier-capped"),
}

data class LocationFilterSettings(
  val policy: LocationFilterPolicy = LocationFilterPolicy.CONSERVATIVE,
  val trackingAccuracyThreshold: Double = 100.0,
  val maxImpliedSpeed: Double = 60.0,
  val burstWindowSeconds: Double = 10.0,
  val maxBurstDistanceMeters: Double = 300.0,
  val rollingWindow: Int = 5,
  val filterDebug: Boolean = false,
) {
  val safeAccuracyThreshold: Double
    get() = if (trackingAccuracyThreshold.isFinite() && trackingAccuracyThreshold >= 0.0) trackingAccuracyThreshold else 100.0

  val safeMaxImpliedSpeed: Double
    get() = if (maxImpliedSpeed.isFinite() && maxImpliedSpeed > 0.0) maxImpliedSpeed else 60.0

  val safeBurstWindowSeconds: Double
    get() = if (burstWindowSeconds.isFinite() && burstWindowSeconds > 0.0) burstWindowSeconds else 10.0

  val safeMaxBurstDistanceMeters: Double
    get() = if (maxBurstDistanceMeters.isFinite() && maxBurstDistanceMeters > 0.0) maxBurstDistanceMeters else 300.0

  val safeRollingWindow: Int
    get() = rollingWindow.coerceIn(3, 20)

  companion object {
    fun effective(config: NormalizedConfig): LocationFilterSettings {
      var policy =
        (config.valueAt("geolocation.filter.policy") as? String)?.let(LocationFilterPolicy::fromString)
          ?: LocationFilterPolicy.CONSERVATIVE

      if (!config.explicitFilterPolicy) {
        val acc = config.valueAt("geolocation.desiredAccuracy")
        val isBelowHigh =
          when (acc) {
            is Number -> acc.toDouble() > 10.0
            is String -> {
              val lower = acc.lowercase()
              lower == "medium" || lower == "low" || lower == "verylow" || lower == "very_low" || lower == "lowest"
            }
            else -> false
          }
        if (isBelowHigh) {
          policy = LocationFilterPolicy.PASS_THROUGH
        }
      }

      val accThreshold = numeric(config.valueAt("geolocation.filter.trackingAccuracyThreshold")) ?: 100.0
      val maxSpeed = numeric(config.valueAt("geolocation.filter.maxImpliedSpeed")) ?: 60.0
      val burstWin = numeric(config.valueAt("geolocation.filter.burstWindow")) ?: 10.0
      val maxBurst = numeric(config.valueAt("geolocation.filter.maxBurstDistance")) ?: 300.0
      val rolling =
        numeric(config.valueAt("geolocation.filter.rollingWindow"))?.toInt() ?: 5
      val debug = (config.valueAt("geolocation.filter.filterDebug") as? Boolean) ?: false

      return LocationFilterSettings(
        policy = policy,
        trackingAccuracyThreshold = accThreshold,
        maxImpliedSpeed = maxSpeed,
        burstWindowSeconds = burstWin,
        maxBurstDistanceMeters = maxBurst,
        rollingWindow = rolling,
        filterDebug = debug,
      )
    }

    private fun numeric(value: Any?): Double? =
      (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
  }
}

sealed interface LocationFilterDecision {
  /** Fix accepted with its original coordinates untouched and an internal step distance in metres. */
  data class Accept(val original: LocationFix, val acceptedStepMeters: Double) : LocationFilterDecision

  /** Fix rejected without mutating filter reference or burst state. */
  data class Reject(
    val original: LocationFix,
    val reason: LocationFilterRejectionReason,
    val accuracy: Double,
    val threshold: Double,
  ) : LocationFilterDecision {
    fun toEventMap(nowElapsedMs: Long? = null): Map<String, Any?> =
      linkedMapOf(
        "location" to original.toRecordMap(nowElapsedMs = nowElapsedMs),
        "reason" to reason.wireName,
        "accuracy" to accuracy,
        "trackingAccuracyThreshold" to threshold,
      )
  }

  /** Malformed or out-of-order fix ignored silently (logged only, no `locationfilter` event). */
  data class Ignore(val reason: String) : LocationFilterDecision
}

private data class BurstMetrics(
  val startElapsedMs: Long,
  val anchorLat: Double,
  val anchorLon: Double,
  val sumLat: Double,
  val sumLon: Double,
  val count: Int,
) {
  val averageLat: Double get() = sumLat / count.toDouble()
  val averageLon: Double get() = sumLon / count.toDouble()

  fun addCandidate(
    fix: LocationFix,
    burstWindowSeconds: Double,
    maxBurstDistanceMeters: Double,
  ): BurstMetrics {
    val dt = (fix.elapsedRealtimeMs - startElapsedMs).toDouble() / 1000.0
    val dist = LocationDistance.meters(anchorLat, anchorLon, fix.latitude, fix.longitude)
    return if (dt >= 0.0 && dt <= burstWindowSeconds && dist <= maxBurstDistanceMeters) {
      copy(
        sumLat = sumLat + fix.latitude,
        sumLon = sumLon + fix.longitude,
        count = count + 1,
      )
    } else {
      startingAt(fix)
    }
  }

  companion object {
    fun startingAt(fix: LocationFix): BurstMetrics =
      BurstMetrics(
        startElapsedMs = fix.elapsedRealtimeMs,
        anchorLat = fix.latitude,
        anchorLon = fix.longitude,
        sumLat = fix.latitude,
        sumLon = fix.longitude,
        count = 1,
      )
  }
}

/**
 * Multi-policy tracking location filter per spec §4.3 / Phase 3 §3.7.
 * Never mutates delivered coordinates; rejected fixes never mutate reference or burst state.
 */
class LocationFilter {
  private data class AcceptedSample(val impliedSpeed: Double)

  private var reference: LocationFix? = null
  private val recent = ArrayDeque<AcceptedSample>()
  private var burst: BurstMetrics? = null

  fun reset() {
    reference = null
    recent.clear()
    burst = null
  }

  fun evaluate(
    fix: LocationFix,
    settings: LocationFilterSettings,
    activeDistanceFilter: Double = 0.0,
  ): LocationFilterDecision {
    if (!fix.isValid) {
      return LocationFilterDecision.Ignore("invalid")
    }

    val limit = settings.safeAccuracyThreshold
    if (limit > 0.0 && fix.accuracy > limit) {
      return LocationFilterDecision.Reject(
        original = fix,
        reason = LocationFilterRejectionReason.LOW_ACCURACY,
        accuracy = fix.accuracy,
        threshold = limit,
      )
    }

    val previous =
      reference ?: return accept(
        fix = fix,
        step = 0.0,
        seconds = 0.0,
        nextBurst = null,
        rollingWindow = settings.safeRollingWindow,
      )

    val seconds = (fix.elapsedRealtimeMs - previous.elapsedRealtimeMs).toDouble() / 1000.0
    if (seconds <= 0.0) {
      return LocationFilterDecision.Ignore("out-of-order")
    }

    val rawStep = LocationDistance.meters(previous.latitude, previous.longitude, fix.latitude, fix.longitude)
    val impliedSpeed = rawStep / seconds
    val speedLimit = settings.safeMaxImpliedSpeed * seconds
    val jumpSpike = seconds <= settings.safeBurstWindowSeconds && rawStep > settings.safeMaxBurstDistanceMeters
    val speedSpike = impliedSpeed > settings.safeMaxImpliedSpeed

    val currentBurst = burst ?: BurstMetrics.startingAt(previous)
    val candidateBurst =
      currentBurst.addCandidate(
        fix = fix,
        burstWindowSeconds = settings.safeBurstWindowSeconds,
        maxBurstDistanceMeters = settings.safeMaxBurstDistanceMeters,
      )
    val expectedLimit =
      expectedTravelLimit(
        previous = previous,
        fix = fix,
        seconds = seconds,
        candidateBurst = candidateBurst,
        settings = settings,
      )
    val outlier = expectedLimit != null && rawStep > expectedLimit

    if (settings.policy == LocationFilterPolicy.CONSERVATIVE) {
      if (jumpSpike || speedSpike) {
        return LocationFilterDecision.Reject(
          original = fix,
          reason = LocationFilterRejectionReason.IMPLIED_SPEED,
          accuracy = fix.accuracy,
          threshold = limit,
        )
      }
      if (outlier) {
        return LocationFilterDecision.Reject(
          original = fix,
          reason = LocationFilterRejectionReason.OUTLIER_CAPPED,
          accuracy = fix.accuracy,
          threshold = limit,
        )
      }
    }

    var acceptedStep = rawStep
    if (settings.policy == LocationFilterPolicy.ADJUST) {
      if (jumpSpike) {
        acceptedStep = minOf(acceptedStep, settings.safeMaxBurstDistanceMeters)
      }
      if (outlier) {
        val safeDF = if (activeDistanceFilter.isFinite() && activeDistanceFilter > 0.0) activeDistanceFilter else 0.0
        val cap = maxOf(safeDF, expectedLimit!!)
        acceptedStep = minOf(acceptedStep, cap)
      }
    }

    // Final step-speed clamp applies under every policy.
    acceptedStep = minOf(acceptedStep, speedLimit)
    return accept(
      fix = fix,
      step = acceptedStep,
      seconds = seconds,
      nextBurst = candidateBurst,
      rollingWindow = settings.safeRollingWindow,
    )
  }

  private fun expectedTravelLimit(
    previous: LocationFix,
    fix: LocationFix,
    seconds: Double,
    candidateBurst: BurstMetrics,
    settings: LocationFilterSettings,
  ): Double? {
    if (settings.policy == LocationFilterPolicy.PASS_THROUGH || recent.size < 3) {
      return null
    }
    val medianSpeed = median(recent.map { it.impliedSpeed })
    val prevSpeed = validSpeed(previous.speed) ?: 0.0
    val fixSpeed = validSpeed(fix.speed) ?: 0.0
    val referenceSpeed = maxOf(medianSpeed, maxOf(prevSpeed, fixSpeed))
    val burstOffset =
      if (candidateBurst.count > 1) {
        LocationDistance.meters(previous.latitude, previous.longitude, candidateBurst.averageLat, candidateBurst.averageLon)
      } else {
        0.0
      }
    return maxOf(referenceSpeed * seconds, burstOffset) + previous.accuracy + fix.accuracy
  }

  private fun accept(
    fix: LocationFix,
    step: Double,
    seconds: Double,
    nextBurst: BurstMetrics?,
    rollingWindow: Int,
  ): LocationFilterDecision {
    reference = fix
    burst = nextBurst ?: BurstMetrics.startingAt(fix)
    if (seconds > 0.0) {
      recent.addLast(AcceptedSample(impliedSpeed = step / seconds))
      while (recent.size > rollingWindow) {
        recent.removeFirst()
      }
    }
    return LocationFilterDecision.Accept(original = fix, acceptedStepMeters = step)
  }

  private fun validSpeed(s: Double?): Double? =
    if (s != null && s.isFinite() && s >= 0.0) s else null

  private fun median(values: List<Double>): Double {
    if (values.isEmpty()) return 0.0
    val sorted = values.sorted()
    val mid = sorted.size / 2
    return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
  }
}
