package wisetracker.core

import kotlin.math.ceil
import kotlin.math.floor

/** Rounding strategy for speed buckets (5 m/s) in distance-filter elasticity. */
enum class ElasticityRoundingStrategy(val wireName: String) {
  /** Default: rounds speed up to the next 5 m/s multiple (`ceil(speed / 5) * 5`). */
  ROUND_UP("roundUp"),
  /** Rounds to nearest 5 m/s multiple using half-up (`floor(speed / 5 + 0.5) * 5`). */
  NEAREST("nearest");

  fun roundSpeed(speedMetersPerSecond: Double): Double =
    when (this) {
      ROUND_UP -> ceil(speedMetersPerSecond / 5.0) * 5.0
      NEAREST -> floor(speedMetersPerSecond / 5.0 + 0.5) * 5.0
    }

  companion object {
    fun fromWireName(raw: String): ElasticityRoundingStrategy =
      entries.firstOrNull { it.wireName.equals(raw, ignoreCase = true) } ?: ROUND_UP
  }
}

data class ElasticitySettings(
  val distanceFilter: Double = 10.0,
  val disableElasticity: Boolean = false,
  val elasticityMultiplier: Double = 1.0,
  val trackingAccuracyThreshold: Double = 100.0,
  val roundingStrategy: ElasticityRoundingStrategy = ElasticityRoundingStrategy.ROUND_UP,
) {
  companion object {
    fun from(
      config: NormalizedConfig,
      roundingStrategy: ElasticityRoundingStrategy = ElasticityRoundingStrategy.ROUND_UP,
    ): ElasticitySettings {
      val base = numeric(config.valueAt("geolocation.distanceFilter")) ?: 10.0
      val disabled = (config.valueAt("geolocation.disableElasticity") as? Boolean) ?: false
      val mult = numeric(config.valueAt("geolocation.elasticityMultiplier")) ?: 1.0
      val accThreshold = numeric(config.valueAt("geolocation.filter.trackingAccuracyThreshold")) ?: 100.0
      return ElasticitySettings(
        distanceFilter = base,
        disableElasticity = disabled,
        elasticityMultiplier = mult,
        trackingAccuracyThreshold = accThreshold,
        roundingStrategy = roundingStrategy,
      )
    }

    private fun numeric(value: Any?): Double? =
      (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
  }
}

data class ElasticityUpdateResult(
  val effectiveDistanceFilter: Double,
  val changed: Boolean,
)

/** Pure distance-filter elasticity calculator per spec §4.2 / Phase 3 §3.6. */
object ElasticityCalculator {
  const val FALLBACK_ACCURACY_THRESHOLD_METERS: Double = 100.0

  fun compute(
    speed: Double?,
    accuracy: Double,
    currentDistanceFilter: Double,
    settings: ElasticitySettings,
  ): Double {
    val base = if (settings.distanceFilter.isFinite() && settings.distanceFilter > 0.0) settings.distanceFilter else 0.0
    if (
      base <= 0.0 ||
        settings.disableElasticity ||
        !settings.elasticityMultiplier.isFinite() ||
        settings.elasticityMultiplier <= 0.0
    ) {
      return base
    }

    val accuracyLimit =
      if (settings.trackingAccuracyThreshold.isFinite() && settings.trackingAccuracyThreshold > 0.0) {
        settings.trackingAccuracyThreshold
      } else {
        FALLBACK_ACCURACY_THRESHOLD_METERS
      }

    if (!accuracy.isFinite() || accuracy < 0.0 || accuracy > accuracyLimit) {
      return currentDistanceFilter
    }

    if (speed == null || !speed.isFinite() || speed < 0.0) {
      return currentDistanceFilter
    }

    val roundedSpeed = settings.roundingStrategy.roundSpeed(speed)
    val scaled = (roundedSpeed / 5.0) * base * settings.elasticityMultiplier
    return maxOf(base, scaled)
  }
}

/**
 * Stateful tracker that remembers the active effective distance filter and reports only real changes
 * so native location requests are not re-issued redundantly.
 */
class ElasticityTracker(settings: ElasticitySettings) {
  var activeDistanceFilter: Double =
    if (settings.distanceFilter.isFinite() && settings.distanceFilter > 0.0) settings.distanceFilter else 0.0
    private set

  fun reset(settings: ElasticitySettings): ElasticityUpdateResult {
    val next =
      if (settings.distanceFilter.isFinite() && settings.distanceFilter > 0.0) settings.distanceFilter else 0.0
    val changed = next != activeDistanceFilter
    activeDistanceFilter = next
    return ElasticityUpdateResult(effectiveDistanceFilter = next, changed = changed)
  }

  fun update(speed: Double?, accuracy: Double, settings: ElasticitySettings): ElasticityUpdateResult {
    val next =
      ElasticityCalculator.compute(
        speed = speed,
        accuracy = accuracy,
        currentDistanceFilter = activeDistanceFilter,
        settings = settings,
      )
    val changed = next != activeDistanceFilter
    activeDistanceFilter = next
    return ElasticityUpdateResult(effectiveDistanceFilter = next, changed = changed)
  }
}
