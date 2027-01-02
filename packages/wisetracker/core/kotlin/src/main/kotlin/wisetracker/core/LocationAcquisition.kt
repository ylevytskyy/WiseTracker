package wisetracker.core

import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Typed accuracy enum converted immediately at the native boundary so plugin values
 * (e.g. `100` = Low in Core Location terms) can never collide with Android `Priority` integers
 * (where `PRIORITY_HIGH_ACCURACY == 100`).
 */
enum class DesiredAccuracy(val wireName: String, val rank: Int) {
  NAVIGATION("navigation", 0),
  HIGH("high", 1),
  MEDIUM("medium", 2),
  LOW("low", 3),
  VERY_LOW("veryLow", 4),
  LOWEST("lowest", 5);

  companion object {
    fun finest(a: DesiredAccuracy, b: DesiredAccuracy): DesiredAccuracy =
      if (a.rank <= b.rank) a else b

    fun fromPluginValue(value: Any?): DesiredAccuracy =
      when (value) {
        null -> HIGH
        is Number -> {
          val d = value.toDouble()
          if (!d.isFinite()) HIGH else fromNumeric(d)
        }
        is String -> fromString(value)
        else -> HIGH
      }

    fun fromNumeric(value: Double): DesiredAccuracy =
      when {
        value <= -2.0 -> NAVIGATION
        value <= 0.0 -> HIGH
        value <= 10.0 -> MEDIUM
        value <= 100.0 -> LOW
        value <= 1000.0 -> VERY_LOW
        else -> LOWEST
      }

    fun fromString(raw: String): DesiredAccuracy =
      when (raw.trim().lowercase()) {
        "navigation" -> NAVIGATION
        "high" -> HIGH
        "medium" -> MEDIUM
        "low" -> LOW
        "verylow", "very_low" -> VERY_LOW
        "lowest" -> LOWEST
        else -> HIGH
      }
  }
}

enum class LocationErrorCode(val code: Int) {
  LOCATION_UNKNOWN(0),
  PERMISSION_DENIED(1),
  NETWORK_ERROR(2),
  TIMEOUT(408),
  LOCATION_SERVICES_DISABLED(499),
}

class LocationRequestException(val errorCode: LocationErrorCode, message: String? = null) :
  Exception(message ?: "Location error ${errorCode.code}")

data class LocationStreamSettings(
  val accuracy: DesiredAccuracy = DesiredAccuracy.HIGH,
  val distanceFilterMeters: Double = 0.0,
  val intervalMs: Long? = null,
  val fastestIntervalMs: Long = -1L,
  val deferTimeMs: Long = 0L,
  val allowsBackgroundUpdates: Boolean = false,
  val allowIdenticalLocations: Boolean = false,
  val enforceClientIntervalThrottle: Boolean = true,
) {
  val safeDistanceFilterMeters: Double
    get() = if (distanceFilterMeters.isFinite() && distanceFilterMeters > 0.0) distanceFilterMeters else 0.0

  val safeDeferTimeMs: Long
    get() = if (deferTimeMs > 0L) deferTimeMs else 0L
}

data class MergedStreamSettings(
  val accuracy: DesiredAccuracy,
  val distanceFilterMeters: Double,
  val intervalMs: Long,
  val fastestIntervalMs: Long,
  val deferTimeMs: Long,
  val allowsBackgroundUpdates: Boolean,
) {
  companion object {
    fun merge(list: List<LocationStreamSettings>): MergedStreamSettings? {
      if (list.isEmpty()) return null
      var accuracy = list[0].accuracy
      var minDistance = list[0].safeDistanceFilterMeters
      var minInterval: Long? = list[0].intervalMs?.coerceAtLeast(0L)
      var minFastest: Long? = list[0].fastestIntervalMs.takeIf { it > 0L }
      var minDefer = list[0].safeDeferTimeMs
      var background = list[0].allowsBackgroundUpdates

      for (i in 1 until list.size) {
        val item = list[i]
        accuracy = DesiredAccuracy.finest(accuracy, item.accuracy)
        minDistance = minOf(minDistance, item.safeDistanceFilterMeters)
        item.intervalMs?.coerceAtLeast(0L)?.let { iv ->
          minInterval = minInterval?.let { minOf(it, iv) } ?: iv
        }
        item.fastestIntervalMs.takeIf { it > 0L }?.let { f ->
          minFastest = minFastest?.let { minOf(it, f) } ?: f
        }
        minDefer = minOf(minDefer, item.safeDeferTimeMs)
        background = background || item.allowsBackgroundUpdates
      }

      val effectiveInterval = (minInterval ?: 1000L).coerceAtLeast(1L)
      val effectiveFastest = minFastest?.let { minOf(it, effectiveInterval) } ?: -1L
      return MergedStreamSettings(
        accuracy = accuracy,
        distanceFilterMeters = minDistance.coerceAtLeast(0.0),
        intervalMs = effectiveInterval,
        fastestIntervalMs = effectiveFastest,
        deferTimeMs = minDefer.coerceAtLeast(0L),
        allowsBackgroundUpdates = background,
      )
    }
  }
}

data class LocationFix(
  val uuid: String = UUID.randomUUID().toString(),
  val latitude: Double,
  val longitude: Double,
  val accuracy: Double,
  val altitude: Double? = null,
  val altitudeAccuracy: Double? = null,
  val speed: Double? = null,
  val speedAccuracy: Double? = null,
  val heading: Double? = null,
  val headingAccuracy: Double? = null,
  val timestampMs: Long,
  val elapsedRealtimeMs: Long,
  val isMock: Boolean = false,
  val isMoving: Boolean = false,
  val odometer: Double = 0.0,
  val odometerError: Double = 0.0,
  val sample: Boolean = false,
  val extras: Map<String, Any?> = emptyMap(),
) {
  val isValid: Boolean
    get() =
      latitude.isFinite() &&
        longitude.isFinite() &&
        latitude in -90.0..90.0 &&
        longitude in -180.0..180.0 &&
        accuracy.isFinite() &&
        accuracy >= 0.0

  /**
   * Duplicate comparison per spec §4.1 / Phase 3 §3.2: compares timestamp, coordinates,
   * accuracy, speed, and heading so a new fix at the same coordinates is kept.
   */
  fun isIdentical(other: LocationFix): Boolean =
    timestampMs == other.timestampMs &&
      latitude == other.latitude &&
      longitude == other.longitude &&
      accuracy == other.accuracy &&
      speed == other.speed &&
      heading == other.heading

  fun toRecordMap(nowElapsedMs: Long? = null): Map<String, Any?> {
    val coords = LinkedHashMap<String, Any?>()
    coords["latitude"] = latitude
    coords["longitude"] = longitude
    coords["accuracy"] = accuracy
    altitude?.let { coords["altitude"] = it }
    altitudeAccuracy?.let { coords["altitude_accuracy"] = it }
    speed?.let { coords["speed"] = it }
    speedAccuracy?.let { coords["speed_accuracy"] = it }
    heading?.let { coords["heading"] = it }
    headingAccuracy?.let { coords["heading_accuracy"] = it }

    val ageSec =
      if (nowElapsedMs != null) maxOf(0.0, (nowElapsedMs - elapsedRealtimeMs).toDouble() / 1000.0)
      else 0.0

    return LinkedHashMap<String, Any?>().apply {
      put("uuid", uuid)
      put("timestamp", DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(timestampMs)))
      put("age", ageSec)
      put("is_moving", isMoving)
      put("odometer", odometer)
      put("odometer_error", odometerError)
      put("sample", sample)
      put("mock", isMock)
      put("coords", coords)
      put("extras", extras)
      put("elapsed_realtime_ms", elapsedRealtimeMs)
    }
  }
}

interface LocationProviderPort {
  val hasForegroundPermission: Boolean
  val isApproximateOnly: Boolean

  fun startOrUpdateStream(settings: MergedStreamSettings)

  fun stopStream()
}

data class LocationLease(val leaseId: String, val owner: String)

/**
 * Lease-based location multiplexer. Shares one native provider across continuous tracking,
 * transition fixes, `getCurrentPosition`, and `watchPosition`:
 * - Always requests the finest active accuracy, smallest distance filter, and smallest deferTime.
 * - Re-issues native requests only when merged settings actually change.
 * - Stopping one client never stops another.
 * - Processes every delivered fix in order and applies per-client duplicate & interval rules.
 */
class LocationHub(private val provider: LocationProviderPort) {
  private class ClientEntry(
    val lease: LocationLease,
    var settings: LocationStreamSettings,
    val onLocation: (LocationFix) -> Unit,
    val onError: (LocationErrorCode) -> Unit,
    var lastDeliveredFix: LocationFix? = null,
  )

  private val lock = Any()
  private val providerLock = Any()
  private val clients = LinkedHashMap<String, ClientEntry>()
  private var currentMerged: MergedStreamSettings? = null
  private var appliedMerged: MergedStreamSettings? = null
  @Volatile var freshestFix: LocationFix? = null
    private set

  val hasForegroundPermission: Boolean
    get() = provider.hasForegroundPermission

  val isApproximateOnly: Boolean
    get() = provider.isApproximateOnly

  val activeLeaseCount: Int
    get() = synchronized(lock) { clients.size }

  val activeMergedSettings: MergedStreamSettings?
    get() = synchronized(lock) { currentMerged }

  fun acquire(
    owner: String,
    settings: LocationStreamSettings,
    onLocation: (LocationFix) -> Unit,
    onError: (LocationErrorCode) -> Unit,
  ): LocationLease {
    val lease = LocationLease(UUID.randomUUID().toString(), owner)
    synchronized(lock) {
      clients[lease.leaseId] = ClientEntry(lease, settings, onLocation, onError)
      currentMerged = MergedStreamSettings.merge(clients.values.map { it.settings })
    }
    try {
      reconcileProviderSerialized()
    } catch (t: Throwable) {
      // The caller never gets the lease, so it could never release it: drop it here.
      synchronized(lock) {
        clients.remove(lease.leaseId)
        currentMerged = MergedStreamSettings.merge(clients.values.map { it.settings })
      }
      throw t
    }
    return lease
  }

  fun update(leaseId: String, settings: LocationStreamSettings) {
    synchronized(lock) {
      val entry = clients[leaseId] ?: return
      entry.settings = settings
      currentMerged = MergedStreamSettings.merge(clients.values.map { it.settings })
    }
    reconcileProviderSerialized()
  }

  fun release(leaseId: String) {
    synchronized(lock) {
      if (clients.remove(leaseId) == null) return
      currentMerged = MergedStreamSettings.merge(clients.values.map { it.settings })
    }
    reconcileProviderSerialized()
  }

  /**
   * Removes the provider's stream when no client wants locations. The stream can outlive the process that asked for it,
   * so a fresh hub may be handed fixes it never requested; [release] cannot remove those, because nothing was applied here.
   */
  fun dropUnownedStream() {
    synchronized(providerLock) {
      if (synchronized(lock) { currentMerged } != null) return
      provider.stopStream()
      appliedMerged = null
    }
  }

  /** Processes every fix in [fixes] in order, updating cache and dispatching per-client rules. */
  fun deliverLocations(fixes: List<LocationFix>) {
    for (fix in fixes) {
      if (!fix.isValid) continue
      val toNotify = mutableListOf<(LocationFix) -> Unit>()
      synchronized(lock) {
        val current = freshestFix
        if (current == null || fix.elapsedRealtimeMs >= current.elapsedRealtimeMs) {
          freshestFix = fix
        }
        for (entry in clients.values) {
          val last = entry.lastDeliveredFix
          if (last != null) {
            if (!entry.settings.allowIdenticalLocations && fix.isIdentical(last)) {
              continue
            }
            val minDist = entry.settings.safeDistanceFilterMeters
            if (minDist > 0.0) {
              val moved = LocationDistance.meters(last.latitude, last.longitude, fix.latitude, fix.longitude)
              if (moved < minDist) {
                continue
              }
            }
            val iv = entry.settings.intervalMs
            if (entry.settings.enforceClientIntervalThrottle && minDist == 0.0 && iv != null && iv > 0L) {
              if (fix.elapsedRealtimeMs - last.elapsedRealtimeMs < iv) {
                continue
              }
            }
          }
          entry.lastDeliveredFix = fix
          toNotify.add(entry.onLocation)
        }
      }
      for (cb in toNotify) {
        cb(fix)
      }
    }
  }

  fun deliverError(code: LocationErrorCode) {
    val callbacks = synchronized(lock) { clients.values.map { it.onError } }
    for (cb in callbacks) {
      cb(code)
    }
  }

  private fun reconcileProviderSerialized() {
    synchronized(providerLock) {
      val target = synchronized(lock) { currentMerged }
      if (target == appliedMerged) return
      if (target == null) {
        provider.stopStream()
      } else {
        provider.startOrUpdateStream(target)
      }
      // Only after the provider accepted it: a failed start must be retried by the next reconcile.
      appliedMerged = target
    }
  }
}

object LocationDistance {
  private const val EARTH_RADIUS_METERS = 6_371_000.0

  fun meters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val rLat1 = Math.toRadians(lat1)
    val rLat2 = Math.toRadians(lat2)
    val sinLat = kotlin.math.sin(dLat / 2.0)
    val sinLon = kotlin.math.sin(dLon / 2.0)
    val a = sinLat * sinLat + kotlin.math.cos(rLat1) * kotlin.math.cos(rLat2) * sinLon * sinLon
    val c = 2.0 * kotlin.math.atan2(kotlin.math.sqrt(a.coerceAtMost(1.0)), kotlin.math.sqrt((1.0 - a).coerceAtLeast(0.0)))
    return EARTH_RADIUS_METERS * c
  }
}

// --- Slice 3.2: Timer, Store Port, and Request Options ---

class WallFallbackClock : ProtectedClock {
  override fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

class CancellableTimer(private val cancelBlock: () -> Unit) {
  @Volatile private var cancelled = false

  fun cancel() {
    if (cancelled) return
    cancelled = true
    cancelBlock()
  }
}

interface LocationTimerScheduler {
  fun schedule(delayMs: Long, block: () -> Unit): CancellableTimer
}

class DefaultLocationTimerScheduler : LocationTimerScheduler, AutoCloseable {
  private val scheduler =
    java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "wisetracker-location-timers").apply { isDaemon = true }
    }

  override fun schedule(delayMs: Long, block: () -> Unit): CancellableTimer {
    val future =
      scheduler.schedule(
        { block() },
        delayMs.coerceAtLeast(0L),
        java.util.concurrent.TimeUnit.MILLISECONDS,
      )
    return CancellableTimer { future.cancel(false) }
  }

  override fun close() {
    scheduler.shutdownNow()
  }
}

interface TrackingLocationStorePort {
  fun insertLocation(
    input: LocationRecordInput,
    enabled: Boolean,
    config: NormalizedConfig,
    nowMs: Long,
  ): InsertLocationResult

  fun insertLocationWithOdometerState(
    input: LocationRecordInput,
    odometerStateJson: String?,
    enabled: Boolean,
    config: NormalizedConfig,
    nowMs: Long,
  ): InsertLocationResult {
    if (odometerStateJson != null) {
      saveOdometerState(odometerStateJson, nowMs)
    }
    return insertLocation(input, enabled, config, nowMs)
  }

  fun saveOdometerState(stateJson: String, updatedAtMs: Long) {}

  fun loadOdometerState(): OdometerSnapshot? = null
}

data class CurrentPositionOptions(
  val samples: Int,
  val explicitDesiredAccuracy: Double?,
  val timeoutSeconds: Double,
  val maximumAgeMs: Long,
  val persist: Boolean?,
  val extras: Map<String, Any?>,
) {
  fun effectiveTargetAccuracy(config: NormalizedConfig): Double =
    explicitDesiredAccuracy
      ?: (config.valueAt("geolocation.stationaryRadius") as? Number)?.toDouble()
      ?: 25.0

  companion object {
    @Suppress("UNCHECKED_CAST")
    fun parse(raw: Map<String, Any?>, config: NormalizedConfig): CurrentPositionOptions {
      val samples = ((raw["samples"] as? Number)?.toInt() ?: 3).coerceAtLeast(1)
      val explicitAcc = (raw["desiredAccuracy"] as? Number)?.toDouble()?.takeIf { it.isFinite() }
      val defaultTimeout =
        (config.valueAt("geolocation.locationTimeout") as? Number)?.toDouble() ?: 60.0
      val rawTimeout = (raw["timeout"] as? Number)?.toDouble() ?: defaultTimeout
      val timeoutSeconds = (if (rawTimeout.isFinite()) rawTimeout else 60.0).coerceAtLeast(1.0)
      val maximumAgeMs = ((raw["maximumAge"] as? Number)?.toLong() ?: 0L).coerceAtLeast(0L)
      val persist = raw["persist"] as? Boolean
      val extras = (raw["extras"] as? Map<String, Any?>) ?: emptyMap()
      return CurrentPositionOptions(
        samples = samples,
        explicitDesiredAccuracy = explicitAcc,
        timeoutSeconds = timeoutSeconds,
        maximumAgeMs = maximumAgeMs,
        persist = persist,
        extras = extras,
      )
    }
  }
}

data class WatchPositionOptionsParsed(
  val intervalMs: Long,
  val desiredAccuracy: DesiredAccuracy,
  val persist: Boolean?,
  val timeoutMs: Long,
  val extras: Map<String, Any?>,
) {
  companion object {
    @Suppress("UNCHECKED_CAST")
    fun parse(raw: Map<String, Any?>): WatchPositionOptionsParsed {
      val intervalMs = ((raw["interval"] as? Number)?.toLong() ?: 1000L).coerceAtLeast(0L)
      val accuracy = DesiredAccuracy.fromPluginValue(raw["desiredAccuracy"])
      val persist = raw["persist"] as? Boolean
      val timeoutMs = ((raw["timeout"] as? Number)?.toLong() ?: 60_000L).coerceAtLeast(1000L)
      val extras = (raw["extras"] as? Map<String, Any?>) ?: emptyMap()
      return WatchPositionOptionsParsed(
        intervalMs = intervalMs,
        desiredAccuracy = accuracy,
        persist = persist,
        timeoutMs = timeoutMs,
        extras = extras,
      )
    }
  }
}

object LocationJsonSerializer {
  fun serialize(value: Any?): String =
    when (value) {
      null -> "null"
      is Boolean -> if (value) "true" else "false"
      is Number -> value.toString()
      is String -> escapeString(value)
      is Map<*, *> ->
        value.entries
          .sortedBy { it.key.toString() }
          .joinToString(prefix = "{", postfix = "}") { (k, v) ->
            "${escapeString(k.toString())}:${serialize(v)}"
          }
      is List<*> -> value.joinToString(prefix = "[", postfix = "]") { serialize(it) }
      else -> escapeString(value.toString())
    }

  private fun escapeString(s: String): String {
    val sb = StringBuilder(s.length + 2)
    sb.append('"')
    for (ch in s) {
      when (ch) {
        '"' -> sb.append("\\\"")
        '\\' -> sb.append("\\\\")
        '\b' -> sb.append("\\b")
        '\u000C' -> sb.append("\\f")
        '\n' -> sb.append("\\n")
        '\r' -> sb.append("\\r")
        '\t' -> sb.append("\\t")
        else -> {
          if (ch.code < 0x20) sb.append(String.format("\\u%04x", ch.code))
          else sb.append(ch)
        }
      }
    }
    sb.append('"')
    return sb.toString()
  }
}
