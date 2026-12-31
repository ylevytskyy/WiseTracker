package wisetracker.core

import kotlin.math.floor

enum class ConfigPlatform(val raw: String) {
  IOS("ios"),
  ANDROID("android");

  companion object {
    fun fromString(raw: String): ConfigPlatform? = entries.firstOrNull { it.raw == raw.lowercase() }
  }
}

enum class PersistMode(val raw: String) {
  ALL("All"),
  LOCATION("Location"),
  GEOFENCE("Geofence"),
  NONE("None");

  companion object {
    fun fromString(raw: String): PersistMode? = entries.firstOrNull { it.raw == raw }
  }
}

enum class SortOrder(val raw: String) {
  ASC("ASC"),
  DESC("DESC");

  companion object {
    fun fromString(raw: String): SortOrder? = entries.firstOrNull { it.raw == raw.uppercase() }
  }
}

/**
 * Plaintext runtime flags stored separately from encrypted config so minimal runtime state remains
 * readable even when encrypted config cannot be decrypted yet (e.g. before first unlock).
 */
data class RuntimeFlags(
  val enabled: Boolean = false,
  val isMoving: Boolean = false,
  val trackingMode: String = "location",
) {
  fun toMap(): Map<String, Any?> =
    linkedMapOf(
      "enabled" to enabled,
      "isMoving" to isMoving,
      "trackingMode" to trackingMode,
    )

  companion object {
    fun fromMap(map: Map<String, Any?>): RuntimeFlags? {
      val enabled = map["enabled"] as? Boolean ?: return null
      val isMoving = map["isMoving"] as? Boolean ?: return null
      val trackingMode = map["trackingMode"] as? String ?: return null
      return RuntimeFlags(enabled = enabled, isMoving = isMoving, trackingMode = trackingMode)
    }
  }
}

sealed interface ConfigLoadResult {
  data class Loaded(val config: NormalizedConfig) : ConfigLoadResult
  data object NotFound : ConfigLoadResult
  data class Unreadable(val reason: String) : ConfigLoadResult
}

/** Port for encrypted config persistence and separate plaintext runtime flags. */
interface ConfigStorePort {
  fun loadConfig(): ConfigLoadResult
  fun saveConfig(config: NormalizedConfig)
  fun loadRuntimeFlags(): RuntimeFlags?
  fun saveRuntimeFlags(flags: RuntimeFlags)
}

/** Canonical normalized configuration represented as dotted v5 paths + structured dictionary. */
data class NormalizedConfig(
  val platform: ConfigPlatform,
  val values: Map<String, Any?>,
  val explicitFilterPolicy: Boolean = false,
  val explicitHeartbeatInterval: Boolean = false,
) {
  fun valueAt(keyPath: String): Any? = values[keyPath]

  val persistMode: PersistMode
    get() = (values["persistence.persistMode"] as? String)?.let(PersistMode::fromString) ?: PersistMode.ALL

  val maxDaysToPersist: Int
    get() = (values["persistence.maxDaysToPersist"] as? Number)?.toInt() ?: 1

  val maxRecordsToPersist: Int
    get() = (values["persistence.maxRecordsToPersist"] as? Number)?.toInt() ?: -1

  val locationsOrderDirection: SortOrder
    get() = (values["persistence.locationsOrderDirection"] as? String)?.let(SortOrder::fromString) ?: SortOrder.ASC

  val disableProviderChangeRecord: Boolean
    get() = (values["geolocation.disableProviderChangeRecord"] as? Boolean) ?: false

  /** Nested v5 compound map representation suitable for `getState()`. */
  fun toNestedMap(): Map<String, Any?> {
    val root = LinkedHashMap<String, Any?>()
    for ((path, v) in values) {
      insert(v, path.split('.'), root)
    }
    return root
  }

  fun toPersistenceMap(): Map<String, Any?> =
    linkedMapOf(
      "version" to 1,
      "platform" to platform.raw,
      "explicitFilterPolicy" to explicitFilterPolicy,
      "explicitHeartbeatInterval" to explicitHeartbeatInterval,
      "values" to MapCopier.deepCopy(values),
    )

  @Suppress("UNCHECKED_CAST")
  private fun insert(value: Any?, parts: List<String>, target: MutableMap<String, Any?>) {
    if (parts.isEmpty()) return
    val head = parts[0]
    if (parts.size == 1) {
      target[head] = value
      return
    }
    val child = (target[head] as? MutableMap<String, Any?>) ?: LinkedHashMap<String, Any?>().also { target[head] = it }
    insert(value, parts.subList(1, parts.size), child)
  }

  companion object {
    @Suppress("UNCHECKED_CAST")
    fun fromPersistenceMap(map: Map<String, Any?>): NormalizedConfig? {
      val platformRaw = map["platform"] as? String ?: return null
      val platform = ConfigPlatform.fromString(platformRaw) ?: return null
      val rawValues = map["values"] as? Map<String, Any?> ?: return null
      val explicitFilter = map["explicitFilterPolicy"] as? Boolean ?: false
      val explicitHeartbeat = map["explicitHeartbeatInterval"] as? Boolean ?: false
      return NormalizedConfig(
        platform = platform,
        values = MapCopier.deepCopy(rawValues),
        explicitFilterPolicy = explicitFilter,
        explicitHeartbeatInterval = explicitHeartbeat,
      )
    }
  }
}

data class ConfigCommitResult(
  val previous: NormalizedConfig,
  val current: NormalizedConfig,
  val changedKeys: Set<String>,
  val warnings: List<String>,
)

object ConfigNormalizer {
  private val v5Groups = setOf("geolocation", "activity", "http", "persistence", "app", "logger", "authorization")

  private val v4ToV5: Map<String, String> =
    mapOf(
      // geolocation
      "desiredAccuracy" to "geolocation.desiredAccuracy",
      "distanceFilter" to "geolocation.distanceFilter",
      "stationaryRadius" to "geolocation.stationaryRadius",
      "locationUpdateInterval" to "geolocation.locationUpdateInterval",
      "fastestLocationUpdateInterval" to "geolocation.fastestLocationUpdateInterval",
      "deferTime" to "geolocation.deferTime",
      "elasticityMultiplier" to "geolocation.elasticityMultiplier",
      "disableElasticity" to "geolocation.disableElasticity",
      "useSignificantChangesOnly" to "geolocation.useSignificantChangesOnly",
      "pausesLocationUpdatesAutomatically" to "geolocation.pausesLocationUpdatesAutomatically",
      "locationTimeout" to "geolocation.locationTimeout",
      "geofenceProximityRadius" to "geolocation.geofenceProximityRadius",
      "geofenceInitialTriggerEntry" to "geolocation.geofenceInitialTriggerEntry",
      "geofenceModeHighAccuracy" to "geolocation.geofenceModeHighAccuracy",
      "stopAfterElapsedMinutes" to "geolocation.stopAfterElapsedMinutes",
      "disableProviderChangeRecord" to "geolocation.disableProviderChangeRecord",
      // geolocation.filter
      "trackingAccuracyThreshold" to "geolocation.filter.trackingAccuracyThreshold",
      "maxImpliedSpeed" to "geolocation.filter.maxImpliedSpeed",
      "burstWindow" to "geolocation.filter.burstWindow",
      "maxBurstDistance" to "geolocation.filter.maxBurstDistance",
      "rollingWindow" to "geolocation.filter.rollingWindow",
      "odometerAccuracyThreshold" to "geolocation.filter.odometerAccuracyThreshold",
      "odometerUseKalmanFilter" to "geolocation.filter.odometerUseKalmanFilter",
      "odometerPolicy" to "geolocation.filter.odometerPolicy",
      "kalmanProfile" to "geolocation.filter.kalmanProfile",
      "filterDebug" to "geolocation.filter.filterDebug",
      // activity
      "stopTimeout" to "activity.stopTimeout",
      "stopDetectionDelay" to "activity.stopDetectionDelay",
      "motionTriggerDelay" to "activity.motionTriggerDelay",
      "disableStopDetection" to "activity.disableStopDetection",
      "stopOnStationary" to "activity.stopOnStationary",
      "triggerActivities" to "activity.triggerActivities",
      "minimumActivityRecognitionConfidence" to "activity.minimumActivityRecognitionConfidence",
      // http
      "url" to "http.url",
      "method" to "http.method",
      "autoSync" to "http.autoSync",
      "autoSyncThreshold" to "http.autoSyncThreshold",
      "batchSync" to "http.batchSync",
      "maxBatchSize" to "http.maxBatchSize",
      "httpRootProperty" to "http.httpRootProperty",
      "httpTimeout" to "http.timeout",
      "timeout" to "http.timeout",
      "headers" to "http.headers",
      "params" to "http.params",
      "disableAutoSyncOnCellular" to "http.disableAutoSyncOnCellular",
      // persistence
      "persistMode" to "persistence.persistMode",
      "maxDaysToPersist" to "persistence.maxDaysToPersist",
      "maxRecordsToPersist" to "persistence.maxRecordsToPersist",
      "locationsOrderDirection" to "persistence.locationsOrderDirection",
      "locationTemplate" to "persistence.locationTemplate",
      "geofenceTemplate" to "persistence.geofenceTemplate",
      "extras" to "persistence.extras",
      "timestampFormat" to "persistence.timestampFormat",
      // app
      "stopOnTerminate" to "app.stopOnTerminate",
      "startOnBoot" to "app.startOnBoot",
      "enableHeadless" to "app.enableHeadless",
      "heartbeatInterval" to "app.heartbeatInterval",
      "preventSuspend" to "app.preventSuspend",
      "schedule" to "app.schedule",
      "scheduleUseAlarmManager" to "app.scheduleUseAlarmManager",
      "notification" to "app.notification",
      // logger
      "logLevel" to "logger.logLevel",
      "logMaxDays" to "logger.logMaxDays",
      "debug" to "logger.debug",
      // authorization
      "strategy" to "authorization.strategy",
      "accessToken" to "authorization.accessToken",
      "refreshToken" to "authorization.refreshToken",
      "refreshUrl" to "authorization.refreshUrl",
      "refreshPayload" to "authorization.refreshPayload",
      "refreshHeaders" to "authorization.refreshHeaders",
      "expires" to "authorization.expires",
    )

  fun defaults(platform: ConfigPlatform): NormalizedConfig {
    val values =
      linkedMapOf<String, Any?>(
        // geolocation
        "geolocation.desiredAccuracy" to 10,
        "geolocation.distanceFilter" to 10,
        "geolocation.stationaryRadius" to 25,
        "geolocation.locationUpdateInterval" to 1000,
        "geolocation.fastestLocationUpdateInterval" to -1,
        "geolocation.deferTime" to 0,
        "geolocation.elasticityMultiplier" to 1,
        "geolocation.disableElasticity" to false,
        "geolocation.useSignificantChangesOnly" to false,
        "geolocation.pausesLocationUpdatesAutomatically" to true,
        "geolocation.locationTimeout" to 60,
        "geolocation.geofenceProximityRadius" to if (platform == ConfigPlatform.IOS) 2000 else 1000,
        "geolocation.geofenceInitialTriggerEntry" to true,
        "geolocation.geofenceModeHighAccuracy" to false,
        "geolocation.stopAfterElapsedMinutes" to 0,
        "geolocation.disableProviderChangeRecord" to false,
        // geolocation.filter
        "geolocation.filter.policy" to "Conservative",
        "geolocation.filter.trackingAccuracyThreshold" to 100,
        "geolocation.filter.maxImpliedSpeed" to 60,
        "geolocation.filter.burstWindow" to 10,
        "geolocation.filter.maxBurstDistance" to 300,
        "geolocation.filter.rollingWindow" to 5,
        "geolocation.filter.odometerAccuracyThreshold" to 20,
        "geolocation.filter.odometerUseKalmanFilter" to true,
        "geolocation.filter.odometerPolicy" to "Adjust",
        "geolocation.filter.kalmanProfile" to "Default",
        "geolocation.filter.filterDebug" to false,
        // activity
        "activity.stopTimeout" to 5,
        "activity.stopDetectionDelay" to 0,
        "activity.motionTriggerDelay" to 0,
        "activity.disableStopDetection" to false,
        "activity.stopOnStationary" to false,
        "activity.triggerActivities" to "in_vehicle,on_bicycle,on_foot,running,walking",
        "activity.minimumActivityRecognitionConfidence" to 75,
        // http
        "http.url" to "",
        "http.method" to "POST",
        "http.autoSync" to true,
        "http.autoSyncThreshold" to 0,
        "http.batchSync" to false,
        "http.maxBatchSize" to -1,
        "http.httpRootProperty" to "location",
        "http.timeout" to 60000,
        "http.headers" to emptyMap<String, Any?>(),
        "http.params" to emptyMap<String, Any?>(),
        "http.disableAutoSyncOnCellular" to false,
        // persistence
        "persistence.persistMode" to "All",
        "persistence.maxDaysToPersist" to 1,
        "persistence.maxRecordsToPersist" to -1,
        "persistence.locationsOrderDirection" to "ASC",
        "persistence.locationTemplate" to "",
        "persistence.geofenceTemplate" to "",
        "persistence.extras" to emptyMap<String, Any?>(),
        "persistence.timestampFormat" to "iso",
        // app
        "app.stopOnTerminate" to true,
        "app.startOnBoot" to false,
        "app.enableHeadless" to false,
        "app.heartbeatInterval" to -1,
        "app.preventSuspend" to false,
        "app.schedule" to emptyList<Any?>(),
        "app.scheduleUseAlarmManager" to false,
        // logger
        "logger.logLevel" to "Off",
        "logger.logMaxDays" to 3,
        "logger.debug" to false,
        // authorization (refreshHeaders is absent by default: no key)
        "authorization.strategy" to "JWT",
        "authorization.accessToken" to "",
        "authorization.refreshToken" to "",
        "authorization.refreshUrl" to "",
        "authorization.refreshPayload" to emptyMap<String, Any?>(),
        "authorization.expires" to -1,
      )
    return NormalizedConfig(platform = platform, values = values)
  }

  @Suppress("UNCHECKED_CAST")
  fun commit(
    current: NormalizedConfig,
    incoming: Map<String, Any?>,
    reset: Boolean,
    platform: ConfigPlatform,
  ): ConfigCommitResult {
    val defaultConfig = defaults(platform)
    val base = if (reset) defaultConfig else current
    val merged = LinkedHashMap<String, Any?>(base.values)
    var explicitFilterPolicy = if (reset) false else current.explicitFilterPolicy
    var explicitHeartbeat = if (reset) false else current.explicitHeartbeatInterval
    val warnings = mutableListOf<String>()

    // 1. Collect v5 compound entries first
    val v5Entries = LinkedHashMap<String, Any?>()
    for ((key, value) in incoming) {
      if (key == "reset") continue
      if (key in v5Groups && value is Map<*, *>) {
        flattenGroup(key, value as Map<String, Any?>, v5Entries)
      }
    }

    // 2. Collect legacy v4 flat entries; detect conflicts with v5
    val v4Entries = LinkedHashMap<String, Any?>()
    for ((key, value) in incoming) {
      if (key == "reset" || key in v5Groups) continue
      val canonical = v4ToV5[key] ?: continue
      if (v5Entries.containsKey(canonical)) {
        warnings.add("Conflict for '$canonical': both v5 and legacy v4 key '$key' provided; using v5 value")
      } else {
        v4Entries[canonical] = value
      }
    }

    // 3. Apply v4 then v5 (v5 always wins)
    val combined = LinkedHashMap<String, Any?>(v4Entries)
    combined.putAll(v5Entries)
    for ((path, rawValue) in combined) {
      if (path == "geolocation.filter.policy") explicitFilterPolicy = true
      if (path == "app.heartbeatInterval") explicitHeartbeat = true
      if (path == "authorization.refreshHeaders" && stringMapOrNull(rawValue) == null) {
        merged.remove(path)
      } else {
        merged[path] = sanitize(path, rawValue, defaultConfig.values)
      }
    }

    // 4. Apply coupled defaults and platform invariants
    if (merged["geolocation.pausesLocationUpdatesAutomatically"] == false) {
      merged["activity.disableStopDetection"] = true
      merged["app.preventSuspend"] = false
    }

    if (!explicitHeartbeat) {
      if (platform == ConfigPlatform.IOS && merged["app.preventSuspend"] == true) {
        merged["app.heartbeatInterval"] = 60
      } else {
        merged["app.heartbeatInterval"] = -1
      }
    }

    if (!explicitFilterPolicy) {
      val acc = merged["geolocation.desiredAccuracy"]
      val isBelowHigh =
        when (acc) {
          is Number -> acc.toDouble() > 10.0
          is String -> acc.lowercase() in setOf("medium", "low", "lowest")
          else -> false
        }
      merged["geolocation.filter.policy"] = if (isBelowHigh) "PassThrough" else "Conservative"
    }

    val next =
      NormalizedConfig(
        platform = platform,
        values = merged,
        explicitFilterPolicy = explicitFilterPolicy,
        explicitHeartbeatInterval = explicitHeartbeat,
      )

    // 5. Compute diff against previous config
    val changedKeys = LinkedHashSet<String>()
    val allKeys = current.values.keys + next.values.keys
    for (key in allKeys) {
      if (!valuesEqual(current.values[key], next.values[key])) {
        changedKeys.add(key)
      }
    }

    return ConfigCommitResult(
      previous = current,
      current = next,
      changedKeys = changedKeys,
      warnings = warnings,
    )
  }

  @Suppress("UNCHECKED_CAST")
  private fun flattenGroup(prefix: String, map: Map<String, Any?>, out: MutableMap<String, Any?>) {
    for ((key, value) in map) {
      val path = "$prefix.$key"
      if (path == "geolocation.filter" && value is Map<*, *>) {
        flattenGroup(path, value as Map<String, Any?>, out)
      } else if (path == "http.httpTimeout") {
        out["http.timeout"] = value
      } else {
        out[path] = value
      }
    }
  }

  private fun sanitize(path: String, value: Any?, defaults: Map<String, Any?>): Any? =
    when (path) {
      "http.timeout" -> intValue(value)?.takeIf { it > 0 } ?: defaults["http.timeout"]
      "persistence.maxDaysToPersist" -> intValue(value) ?: defaults["persistence.maxDaysToPersist"]
      "persistence.maxRecordsToPersist" -> intValue(value) ?: defaults["persistence.maxRecordsToPersist"]
      "http.method" -> (value as? String)?.uppercase()?.takeIf { it == "POST" || it == "PUT" } ?: defaults["http.method"]
      "persistence.persistMode" ->
        (value as? String)?.takeIf { PersistMode.fromString(it) != null } ?: defaults["persistence.persistMode"]
      "persistence.locationsOrderDirection" ->
        (value as? String)?.let { SortOrder.fromString(it)?.raw } ?: defaults["persistence.locationsOrderDirection"]
      "persistence.timestampFormat" ->
        (value as? String)?.lowercase()?.takeIf { it == "iso" || it == "epoch" }
          ?: defaults["persistence.timestampFormat"]
      "logger.logLevel" -> LoggerSettings.levelName(value) ?: "Off"
      "logger.logMaxDays" -> LoggerSettings.maxDays(value) ?: LoggerSettings.DEFAULT_MAX_DAYS
      "authorization.strategy" ->
        (value as? String)?.uppercase()?.takeIf { it == "JWT" || it == "SAS" } ?: defaults["authorization.strategy"]
      "authorization.accessToken",
      "authorization.refreshToken",
      "authorization.refreshUrl" -> value as? String ?: ""
      "authorization.refreshPayload" -> stringMapOrNull(value) ?: emptyMap<String, Any?>()
      "authorization.refreshHeaders" -> stringMapOrNull(value)
      "authorization.expires" -> unixSecondsValue(value) ?: defaults["authorization.expires"]
      else -> value
    }

  /** An object reduced to its string-valued entries, or null when [value] is not an object. */
  private fun stringMapOrNull(value: Any?): Map<String, Any?>? {
    if (value !is Map<*, *>) return null
    val out = LinkedHashMap<String, Any?>()
    for ((k, v) in value) if (k is String && v is String) out[k] = v
    return out
  }

  /** Whole Unix seconds from a finite number (a fraction is cut off); null for anything else. */
  private fun unixSecondsValue(value: Any?): Long? =
    when (value) {
      is Int -> value.toLong()
      is Long -> value
      is Double -> value.takeIf { it.isFinite() && Math.abs(it) < 9.0e15 }?.toLong()
      is Float -> value.toDouble().takeIf { it.isFinite() && Math.abs(it) < 9.0e15 }?.toLong()
      else -> null
    }

  private fun intValue(value: Any?): Int? =
    when (value) {
      is Int -> value
      is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
      is Double ->
        if (value.isFinite() && floor(value) == value && value >= Int.MIN_VALUE.toDouble() && value < Int.MAX_VALUE.toDouble()) {
          value.toInt()
        } else null
      is Float -> {
        val d = value.toDouble()
        if (d.isFinite() && floor(d) == d && d >= Int.MIN_VALUE.toDouble() && d < Int.MAX_VALUE.toDouble()) {
          d.toInt()
        } else null
      }
      else -> null
    }

  private fun valuesEqual(a: Any?, b: Any?): Boolean {
    if (a == null && b == null) return true
    if (a is Number && b is Number) return a.toDouble() == b.toDouble()
    return a == b
  }
}
