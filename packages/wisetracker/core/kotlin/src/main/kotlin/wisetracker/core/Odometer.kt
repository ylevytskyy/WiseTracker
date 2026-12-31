package wisetracker.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

enum class KalmanProfile(val wireName: String) {
  AGGRESSIVE("Aggressive"),
  DEFAULT("Default"),
  CONSERVATIVE("Conservative");

  companion object {
    fun fromString(raw: String): KalmanProfile =
      when (raw.trim().lowercase()) {
        "aggressive" -> AGGRESSIVE
        "conservative" -> CONSERVATIVE
        else -> DEFAULT
      }
  }
}

data class OdometerCoordinate(
  val latitude: Double,
  val longitude: Double,
)

data class OdometerSettings(
  val accuracyThreshold: Double = 20.0,
  val useKalmanFilter: Boolean = true,
  val kalmanProfile: KalmanProfile = KalmanProfile.DEFAULT,
  val policy: LocationFilterPolicy = LocationFilterPolicy.ADJUST,
  val maxImpliedSpeed: Double = 60.0,
) {
  val safeAccuracyThreshold: Double
    get() = if (accuracyThreshold.isFinite() && accuracyThreshold >= 0.0) accuracyThreshold else 20.0

  val safeMaxImpliedSpeed: Double
    get() = if (maxImpliedSpeed.isFinite() && maxImpliedSpeed > 0.0) maxImpliedSpeed else 60.0

  companion object {
    fun from(config: NormalizedConfig): OdometerSettings {
      val accThreshold = numeric(config.valueAt("geolocation.filter.odometerAccuracyThreshold")) ?: 20.0
      val useKalman = (config.valueAt("geolocation.filter.odometerUseKalmanFilter") as? Boolean) ?: true
      val profile =
        (config.valueAt("geolocation.filter.kalmanProfile") as? String)?.let(KalmanProfile::fromString)
          ?: KalmanProfile.DEFAULT
      val policy =
        (config.valueAt("geolocation.filter.odometerPolicy") as? String)?.let(LocationFilterPolicy::fromString)
          ?: LocationFilterPolicy.ADJUST
      val maxSpeed = numeric(config.valueAt("geolocation.filter.maxImpliedSpeed")) ?: 60.0
      return OdometerSettings(
        accuracyThreshold = accThreshold,
        useKalmanFilter = useKalman,
        kalmanProfile = profile,
        policy = policy,
        maxImpliedSpeed = maxSpeed,
      )
    }

    private fun numeric(value: Any?): Double? =
      (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
  }
}

/**
 * Pure, cross-platform Kalman odometer state machine per spec §4.4 / Phase 3 §3.8.
 * Produces identical results in Swift and Kotlin for identical inputs.
 */
data class OdometerState(
  val total: Double = 0.0,
  val error: Double = 0.0,
  val anchor: OdometerCoordinate? = null,
  val estimate: OdometerCoordinate? = null,
  val variance: Double? = null,
  val lastElapsedTimeMs: Long? = null,
  val bootId: String? = null,
  val anchorElapsedTimeMs: Long? = lastElapsedTimeMs,
  val anchorBootId: String? = bootId,
) {
  fun accept(
    fix: LocationFix,
    settings: OdometerSettings,
    isMoving: Boolean,
    currentBootId: String,
  ): OdometerState {
    if (!fix.isValid) return this
    val accLimit = settings.safeAccuracyThreshold
    if (accLimit > 0.0 && fix.accuracy > accLimit) return this

    val fixCoord = OdometerCoordinate(fix.latitude, fix.longitude)
    val measurementVariance = maxOf(fix.accuracy * fix.accuracy, MIN_POSITIVE_VARIANCE)

    val currentAnchor = anchor
    val currentEstimate = estimate
    val currentVariance = variance
    if (currentAnchor == null || currentEstimate == null || currentVariance == null) {
      return copy(
        anchor = fixCoord,
        estimate = fixCoord,
        variance = measurementVariance,
        lastElapsedTimeMs = fix.elapsedRealtimeMs,
        bootId = currentBootId,
        anchorElapsedTimeMs = fix.elapsedRealtimeMs,
        anchorBootId = currentBootId,
      )
    }

    val sameBoot = bootId != null && bootId == currentBootId
    val seconds =
      if (sameBoot && lastElapsedTimeMs != null) {
        (fix.elapsedRealtimeMs - lastElapsedTimeMs).toDouble() / 1000.0
      } else {
        null
      }
    if (seconds != null && seconds <= 0.0) return this

    val isGap = seconds == null || seconds > GAP_THRESHOLD_SECONDS
    val position: OdometerCoordinate
    val nextVariance: Double

    if (!settings.useKalmanFilter || isGap) {
      position = fixCoord
      nextVariance = measurementVariance
    } else {
      val q = processNoise(fix.speed, settings.kalmanProfile)
      val predicted = currentVariance + q * seconds
      val gain = predicted / (predicted + measurementVariance)
      position = interpolateInLocalMeters(currentEstimate, fixCoord, gain)
      nextVariance = maxOf((1.0 - gain) * predicted, MIN_POSITIVE_VARIANCE)
    }

    val rawStep =
      LocationDistance.meters(
        currentAnchor.latitude,
        currentAnchor.longitude,
        position.latitude,
        position.longitude,
      )

    // Compute anomaly cap over elapsed time since the anchor (not just the last held fix).
    val sameAnchorBoot = anchorBootId != null && anchorBootId == currentBootId
    val anchorSeconds =
      if (sameAnchorBoot && anchorElapsedTimeMs != null) {
        val dt = (fix.elapsedRealtimeMs - anchorElapsedTimeMs).toDouble() / 1000.0
        if (dt > 0.0) dt else null
      } else {
        null
      }

    val anomalyCap: Double
    val isUnusual: Boolean
    if (anchorSeconds != null && anchorSeconds > 0.0) {
      anomalyCap = settings.safeMaxImpliedSpeed * anchorSeconds
      isUnusual = rawStep > anomalyCap
    } else {
      anomalyCap = rawStep
      isUnusual = false
    }

    if (isUnusual && settings.policy == LocationFilterPolicy.CONSERVATIVE) {
      return this
    }

    val updated =
      copy(
        estimate = position,
        variance = nextVariance,
        lastElapsedTimeMs = fix.elapsedRealtimeMs,
        bootId = currentBootId,
      )

    if (!isGap && shouldHold(rawStep, fix, isMoving)) {
      return updated
    }

    val step =
      if (isUnusual && settings.policy == LocationFilterPolicy.ADJUST) {
        minOf(rawStep, anomalyCap)
      } else {
        rawStep
      }

    val nextError = updateError(error, rawStep, fix, isGap)
    return updated.copy(
      total = total + step,
      error = nextError,
      anchor = position,
      anchorElapsedTimeMs = fix.elapsedRealtimeMs,
      anchorBootId = currentBootId,
    )
  }

  /** Keeps total and error, clears reference and Kalman state so untracked movement is never added. */
  fun onStop(): OdometerState =
    OdometerState(
      total = total,
      error = error,
      anchor = null,
      estimate = null,
      variance = null,
      lastElapsedTimeMs = null,
      bootId = null,
    )

  /**
   * Resets total to [value], zeroes [error], clears Kalman/hold state, and optionally anchors to a real fix.
   * Never pass a synthetic `(0, 0)` fix as [anchorFix].
   */
  fun resetTo(value: Double, anchorFix: LocationFix?, currentBootId: String?): OdometerState {
    val safeTotal = if (value.isFinite() && value >= 0.0) value else 0.0
    if (anchorFix != null && anchorFix.isValid) {
      val coord = OdometerCoordinate(anchorFix.latitude, anchorFix.longitude)
      val v = maxOf(anchorFix.accuracy * anchorFix.accuracy, MIN_POSITIVE_VARIANCE)
      return OdometerState(
        total = safeTotal,
        error = 0.0,
        anchor = coord,
        estimate = coord,
        variance = v,
        lastElapsedTimeMs = anchorFix.elapsedRealtimeMs,
        bootId = currentBootId,
      )
    }
    return OdometerState(
      total = safeTotal,
      error = 0.0,
      anchor = null,
      estimate = null,
      variance = null,
      lastElapsedTimeMs = null,
      bootId = null,
    )
  }

  fun toJson(): String {
    val map = LinkedHashMap<String, Any?>()
    map["version"] = 1
    map["total"] = total
    map["error"] = error
    anchor?.let {
      map["anchorLat"] = it.latitude
      map["anchorLon"] = it.longitude
    }
    estimate?.let {
      map["estimateLat"] = it.latitude
      map["estimateLon"] = it.longitude
    }
    variance?.let { map["variance"] = it }
    lastElapsedTimeMs?.let { map["lastElapsedTimeMs"] = it }
    bootId?.let { map["bootId"] = it }
    anchorElapsedTimeMs?.let { map["anchorElapsedTimeMs"] = it }
    anchorBootId?.let { map["anchorBootId"] = it }
    return LocationJsonSerializer.serialize(map)
  }

  companion object {
    const val MIN_POSITIVE_VARIANCE: Double = 1.0
    const val GAP_THRESHOLD_SECONDS: Double = 60.0

    fun processNoise(speed: Double?, profile: KalmanProfile): Double {
      val s = if (speed != null && speed.isFinite() && speed >= 0.0) speed else 0.0
      return when (profile) {
        KalmanProfile.AGGRESSIVE -> maxOf(4.0, (s * 2.0) * (s * 2.0))
        KalmanProfile.DEFAULT -> maxOf(1.0, s * s)
        KalmanProfile.CONSERVATIVE -> maxOf(0.25, (s * 0.5) * (s * 0.5))
      }
    }

    fun interpolateInLocalMeters(
      from: OdometerCoordinate,
      to: OdometerCoordinate,
      gain: Double,
    ): OdometerCoordinate {
      val g = gain.coerceIn(0.0, 1.0)
      val metersPerDegLat = 111_320.0
      val metersPerDegLon = 111_320.0 * cos(from.latitude * PI / 180.0)
      val dy = (to.latitude - from.latitude) * metersPerDegLat
      var dLon = to.longitude - from.longitude
      if (dLon > 180.0) dLon -= 360.0
      if (dLon < -180.0) dLon += 360.0
      val dx = dLon * metersPerDegLon
      val nextLat = from.latitude + (dy * g) / metersPerDegLat
      var nextLon =
        if (abs(metersPerDegLon) > 1e-9) {
          from.longitude + (dx * g) / metersPerDegLon
        } else {
          from.longitude
        }
      if (nextLon > 180.0) nextLon -= 360.0
      if (nextLon < -180.0) nextLon += 360.0
      return OdometerCoordinate(nextLat, nextLon)
    }

    fun shouldHold(rawStep: Double, fix: LocationFix, isMoving: Boolean): Boolean {
      if (!isMoving) {
        val stationaryHold = maxOf(25.0, fix.accuracy * 2.5)
        if (rawStep < stationaryHold) return true
      }
      val hasValidSpeed = fix.speed != null && fix.speed.isFinite() && fix.speed >= 0.5
      if (!hasValidSpeed) {
        val noSpeedHold = maxOf(15.0, fix.accuracy * 4.5)
        if (rawStep < noSpeedHold) return true
      }
      return false
    }

    fun updateError(currentError: Double, rawStep: Double, fix: LocationFix, isGap: Boolean): Double =
      if (isGap) {
        currentError + fix.accuracy * 2.0 + rawStep * 0.05
      } else {
        currentError + fix.accuracy * 0.1
      }

    fun fromJson(json: String): OdometerState? {
      val map = FlatJsonParser.parseObject(json) ?: return null
      val total = (map["total"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 } ?: return null
      val error = (map["error"] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
      val anchorLat = (map["anchorLat"] as? Number)?.toDouble()
      val anchorLon = (map["anchorLon"] as? Number)?.toDouble()
      val anchor =
        if (anchorLat != null && anchorLon != null && anchorLat.isFinite() && anchorLon.isFinite()) {
          OdometerCoordinate(anchorLat, anchorLon)
        } else {
          null
        }
      val estLat = (map["estimateLat"] as? Number)?.toDouble()
      val estLon = (map["estimateLon"] as? Number)?.toDouble()
      val estimate =
        if (estLat != null && estLon != null && estLat.isFinite() && estLon.isFinite()) {
          OdometerCoordinate(estLat, estLon)
        } else {
          null
        }
      val variance = (map["variance"] as? Number)?.toDouble()?.takeIf { it.isFinite() }
      val lastElapsedTimeMs = (map["lastElapsedTimeMs"] as? Number)?.toLong()
      val bootId = map["bootId"] as? String
      val anchorElapsedTimeMs = (map["anchorElapsedTimeMs"] as? Number)?.toLong() ?: lastElapsedTimeMs
      val anchorBootId = (map["anchorBootId"] as? String) ?: bootId
      return OdometerState(
        total = total,
        error = error,
        anchor = anchor,
        estimate = estimate,
        variance = variance,
        lastElapsedTimeMs = lastElapsedTimeMs,
        bootId = bootId,
        anchorElapsedTimeMs = anchorElapsedTimeMs,
        anchorBootId = anchorBootId,
      )
    }
  }
}

private object FlatJsonParser {
  fun parseObject(text: String): Map<String, Any?>? {
    val s = text.trim()
    if (!s.startsWith("{") || !s.endsWith("}")) return null
    var i = 1
    val out = LinkedHashMap<String, Any?>()

    fun skipWs() {
      while (i < s.length && s[i].isWhitespace()) i++
    }

    fun parseString(): String? {
      if (i >= s.length || s[i] != '"') return null
      i++
      val sb = StringBuilder()
      while (i < s.length) {
        val c = s[i++]
        when (c) {
          '"' -> return sb.toString()
          '\\' -> {
            if (i >= s.length) return null
            when (val esc = s[i++]) {
              '"', '\\', '/' -> sb.append(esc)
              'b' -> sb.append('\b')
              'f' -> sb.append('\u000C')
              'n' -> sb.append('\n')
              'r' -> sb.append('\r')
              't' -> sb.append('\t')
              'u' -> {
                if (i + 4 > s.length) return null
                val code = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                sb.append(code.toChar())
                i += 4
              }
              else -> return null
            }
          }
          else -> sb.append(c)
        }
      }
      return null
    }

    fun parseValue(): Any? {
      skipWs()
      if (i >= s.length) return null
      return when (s[i]) {
        '"' -> parseString()
        't' -> if (s.startsWith("true", i)) { i += 4; true } else null
        'f' -> if (s.startsWith("false", i)) { i += 5; false } else null
        'n' -> if (s.startsWith("null", i)) { i += 4; null } else null
        else -> {
          val start = i
          while (i < s.length && s[i] !in ",}\r\n\t ") i++
          val token = s.substring(start, i)
          if (token.contains('.') || token.contains('e') || token.contains('E')) {
            token.toDoubleOrNull()
          } else {
            token.toLongOrNull() ?: token.toDoubleOrNull()
          }
        }
      }
    }

    skipWs()
    if (i < s.length && s[i] == '}') return out
    while (i < s.length) {
      skipWs()
      val key = parseString() ?: return null
      skipWs()
      if (i >= s.length || s[i] != ':') return null
      i++
      val value = parseValue()
      out[key] = value
      skipWs()
      if (i >= s.length) return null
      when (s[i]) {
        ',' -> i++
        '}' -> return out
        else -> return null
      }
    }
    return null
  }
}
