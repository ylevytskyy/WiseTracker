package test.invalid.wisetracker

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import wisetracker.core.HttpSyncConfig
import wisetracker.core.InsertLocationResult
import wisetracker.core.LocationRecordInput
import wisetracker.core.NetworkState
import wisetracker.core.NetworkStatePort
import wisetracker.core.NormalizedConfig
import wisetracker.core.OdometerSnapshot
import wisetracker.core.SortOrder
import wisetracker.core.TrackingLocationStorePort
import wisetracker.core.UploadClaim
import wisetracker.core.UploadStorePort

/**
 * The upload queue port over the encrypted location database. Opening it frees rows claimed by an earlier
 * process session (decision 10); [sessionId] is the one id of this process.
 */
class TrackingDatabaseUploadStore(
  private val db: TrackingDatabase,
  private val sessionId: String,
  private val retention: () -> Pair<Int, Int>,
  private val nowMs: () -> Long = System::currentTimeMillis,
) : UploadStorePort {
  init {
    db.recoverStaleClaims(sessionId)
  }

  /** The order each open claim was taken in, so a reload returns its rows the same way. */
  private val claimOrders = HashMap<String, SortOrder>()

  /** Claims whose order is still remembered (tests check nothing is kept once a claim is closed or empty). */
  internal val rememberedClaimCount: Int
    get() = synchronized(claimOrders) { claimOrders.size }

  override fun claim(limit: Int?, order: SortOrder, sessionId: String, nowMs: Long): UploadClaim =
    db.claim(limit, order, sessionId, nowMs).also {
      // An empty claim is never unlocked or destroyed, so only a claim that holds rows is remembered.
      if (it.records.isNotEmpty()) synchronized(claimOrders) { claimOrders[it.claimId] = order }
    }

  override fun reloadClaim(claimId: String): UploadClaim {
    val order = synchronized(claimOrders) { claimOrders[claimId] } ?: SortOrder.ASC
    return db.reloadClaim(claimId, order, sessionId)
  }

  override fun destroyClaim(claimId: String): Int {
    synchronized(claimOrders) { claimOrders.remove(claimId) }
    return db.destroyClaim(claimId)
  }

  override fun unlockClaim(claimId: String): Int {
    synchronized(claimOrders) { claimOrders.remove(claimId) }
    return db.unlockClaim(claimId)
  }

  override fun uploadableCount(): Int = db.uploadableCount()

  override fun prune() {
    val (maxDays, maxRecords) = retention()
    db.prune(nowMs(), maxDays, maxRecords)
  }
}

/** Passes every call to [inner]; after a row was inserted it calls [onInserted] (the new-record sync trigger). */
class SyncTriggeringStore(
  private val inner: TrackingDatabase,
  private val onInserted: () -> Unit,
) : TrackingLocationStorePort {
  override fun insertLocation(
    input: LocationRecordInput,
    enabled: Boolean,
    config: NormalizedConfig,
    nowMs: Long,
  ): InsertLocationResult = inner.insertLocation(input, enabled, config, nowMs).also { notify(it) }

  override fun insertLocationWithOdometerState(
    input: LocationRecordInput,
    odometerStateJson: String?,
    enabled: Boolean,
    config: NormalizedConfig,
    nowMs: Long,
  ): InsertLocationResult =
    inner.insertLocationWithOdometerState(input, odometerStateJson, enabled, config, nowMs).also { notify(it) }

  override fun saveOdometerState(stateJson: String, updatedAtMs: Long) = inner.saveOdometerState(stateJson, updatedAtMs)

  override fun loadOdometerState(): OdometerSnapshot? = inner.loadOdometerState()

  private fun notify(result: InsertLocationResult) {
    if (result is InsertLocationResult.Inserted) onInserted()
  }
}

/** Reads the http and persistence settings one sync request needs from the committed config. */
object HttpSyncConfigReader {
  fun from(config: NormalizedConfig): HttpSyncConfig {
    val d = HttpSyncConfig()
    fun int(key: String, default: Int) = (config.valueAt(key) as? Number)?.toInt() ?: default

    fun map(key: String): Map<String, Any?> =
      (config.valueAt(key) as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: emptyMap()
    return HttpSyncConfig(
      url = config.valueAt("http.url") as? String ?: d.url,
      method = config.valueAt("http.method") as? String ?: d.method,
      autoSync = config.valueAt("http.autoSync") as? Boolean ?: d.autoSync,
      autoSyncThreshold = int("http.autoSyncThreshold", d.autoSyncThreshold),
      batchSync = config.valueAt("http.batchSync") as? Boolean ?: d.batchSync,
      maxBatchSize = int("http.maxBatchSize", d.maxBatchSize),
      timeoutMs = int("http.timeout", d.timeoutMs),
      headers = map("http.headers"),
      params = map("http.params"),
      rootProperty = config.valueAt("http.httpRootProperty") as? String ?: d.rootProperty,
      disableAutoSyncOnCellular = config.valueAt("http.disableAutoSyncOnCellular") as? Boolean ?: d.disableAutoSyncOnCellular,
      order = config.locationsOrderDirection,
    )
  }
}

/** Turns stored record_json text into the plain maps, lists and scalars the JS bridge accepts. */
object RecordJson {
  fun parseAll(json: List<String>): List<Map<String, Any?>> =
    json.map { text -> (try { convert(JSONObject(text)) } catch (_: Exception) { null }) as? Map<String, Any?> ?: emptyMap() }

  private fun convert(value: Any?): Any? =
    when (value) {
      null, JSONObject.NULL -> null
      is JSONObject -> LinkedHashMap<String, Any?>().also { out -> value.keys().forEach { out[it] = convert(value.get(it)) } }
      is JSONArray -> (0 until value.length()).map { convert(value.get(it)) }
      else -> value
    }
}

/** Log text for the sync path: never a query string, userinfo, header value, body or coordinate (decision 13). */
object SyncDiag {
  fun host(url: String): String =
    try {
      URI(url).host?.lowercase() ?: "none"
    } catch (_: Exception) {
      "none"
    }
}

class CapabilityFlags(val internet: Boolean, val validated: Boolean, val wifi: Boolean)

/** Says when connectivity comes back (false to true) or Wi-Fi becomes available while connected. */
class RestoreDetector(initiallyConnected: Boolean, initiallyWifi: Boolean = false) {
  private var last = initiallyConnected
  private var lastWifi = initiallyConnected && initiallyWifi

  /** True when connectivity comes back or Wi-Fi becomes available (cellular to Wi-Fi) while connected. */
  @Synchronized
  fun update(connected: Boolean, wifi: Boolean = false): Boolean {
    val onWifi = connected && wifi
    val fire = (!last && connected) || (onWifi && !lastWifi)
    last = connected
    lastWifi = onWifi
    return fire
  }
}

/**
 * Connected means the default network has internet and the system validated it. Registers a default-network
 * callback; [onRestored] runs when connectivity comes back.
 */
class ConnectivityNetworkState(context: Context, private val onRestored: () -> Unit) : NetworkStatePort {
  private val cm: ConnectivityManager? = context.applicationContext.getSystemService(ConnectivityManager::class.java)
  private val detector = state().let { RestoreDetector(it.connected, it.onWifi) }

  override fun state(): NetworkState {
    val manager = cm ?: return NetworkState(false, false)
    return try {
      map(manager.activeNetwork?.let { manager.getNetworkCapabilities(it) }?.let(::flags))
    } catch (_: SecurityException) {
      NetworkState(false, false)
    }
  }

  fun start() {
    val manager = cm ?: return
    try {
      manager.registerDefaultNetworkCallback(
        object : ConnectivityManager.NetworkCallback() {
          override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val net = map(flags(caps))
            if (detector.update(net.connected, net.onWifi)) onRestored()
          }

          override fun onLost(network: Network) {
            detector.update(false, false)
          }
        }
      )
    } catch (_: SecurityException) {
      // No ACCESS_NETWORK_STATE: automatic restore triggers are off; state() then reports no connection.
    }
  }

  companion object {
    fun map(flags: CapabilityFlags?): NetworkState =
      if (flags == null || !flags.internet || !flags.validated) NetworkState(false, false) else NetworkState(true, flags.wifi)

    private fun flags(caps: NetworkCapabilities) =
      CapabilityFlags(
        internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
      )
  }
}
