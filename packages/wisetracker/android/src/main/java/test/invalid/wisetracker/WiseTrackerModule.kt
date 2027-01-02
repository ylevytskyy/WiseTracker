package test.invalid.wisetracker

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.SystemClock
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.util.UUID
import wisetracker.core.ConfigPlatform
import wisetracker.core.DebugGeofenceInjection
import wisetracker.core.DebugGeofenceTarget
import wisetracker.core.EntryReason
import wisetracker.core.GeofenceFix
import wisetracker.core.GeofenceNativeTransition
import wisetracker.core.GeofenceError
import wisetracker.core.GeofenceLog
import wisetracker.core.GeofencePayload
import wisetracker.core.GeofenceRuntime
import wisetracker.core.GeofenceService
import wisetracker.core.LocationHub
import wisetracker.core.LaunchSource
import wisetracker.core.LocationRequestException
import wisetracker.core.MapCopier
import wisetracker.core.RestoreEntry
import wisetracker.core.SyncTrigger
import wisetracker.core.TrackingRuntimeCore
import wisetracker.core.WiseTrackerCore

/** Process-wide runtime holder that outlives React Native bridge instances across JS reloads. */
internal object RuntimeHolder {
  @Volatile private var instance: TrackingRuntimeCore? = null

  /** The Fused provider behind the hub; the significant-change receiver feeds its fixes here. */
  @Volatile var provider: AndroidLocationProvider? = null
    private set

  /** The tracking database behind the runtime; read only by the debug-build queue hook. */
  @Volatile var database: TrackingDatabase? = null
    private set

  /** The geofence coordinator's runtime; a transition from the OS goes through it. Null when the database could not be opened. */
  @Volatile var geofenceRuntime: GeofenceRuntime? = null
    private set

  /** The geofence API over [database]; null when the database could not be opened. */
  @Volatile var geofences: GeofenceService? = null
    private set

  fun get(context: Context?): TrackingRuntimeCore {
    instance?.let { return it }
    return synchronized(this) {
      instance?.let { return it }
      val appCtx = context?.applicationContext
      if (appCtx != null) {
        val dir = LocationStore.defaultDirectory(appCtx)
        AndroidEngineLog.install(dir)
        val provider = AndroidLocationProvider(appCtx)
        val hub = LocationHub(provider).also { provider.hub = it }
        val db = try { TrackingDatabase(dir) } catch (_: Exception) { null }
        val runtime = TrackingRuntimeCore(
          platform = ConfigPlatform.ANDROID,
          configStore = EncryptedConfigStore(dir),
          locationHub = hub,
          locationStore = db?.let { SyncTriggeringStore(it) { AndroidSync.request(SyncTrigger.NEW_RECORD) } },
          clock = MonotonicClock(),
          bootIdProvider = { AndroidBootId.current(appCtx) },
          diag = AndroidMotion.diag(appCtx),
          geofenceHighAccuracy = AndroidGeofenceHighAccuracy(appCtx, AndroidMotion.diag(appCtx)),
          // High accuracy starts only after the foreground service start is accepted (FgsWiring reports it).
          geofenceHighAccuracyNeedsService = true,
        )
        FgsWiring.install(appCtx, runtime, hub, SlcLocationProvider(appCtx))
        val diag = AndroidMotion.diag(appCtx)
        // The coordinator and its hooks exist before any restore runs; a store write forces an evaluation through `changed`.
        val geofenceRuntime = db?.let { GeofenceAndroid.install(appCtx, runtime, it, diag) }
        val geofences = db?.let { GeofenceService(it, GeofenceLog { line -> diag?.log(line) }) { change -> geofenceRuntime?.handle(change) } }
        if (db != null && geofences != null) AndroidSync.install(appCtx, runtime, db, geofences)
        this.provider = provider
        this.database = db
        this.geofences = geofences
        this.geofenceRuntime = geofenceRuntime
        runtime.also { instance = it }
      } else {
        // Do not cache an unbacked instance when context is unavailable yet.
        TrackingRuntimeCore(platform = ConfigPlatform.ANDROID, configStore = null)
      }
    }
  }
}

class WiseTrackerModule : Module() {
  private val bridgeId = UUID.randomUUID().toString()

  private fun runtime(): TrackingRuntimeCore = RuntimeHolder.get(appContext.reactContext)

  private fun host(): TrackerHost =
    TrackerHost.get(appContext.reactContext ?: throw TrackerError("STORE_UNAVAILABLE"))

  /**
   * Runs a geofence operation and settles [promise]. The functions below run on Expo's default background thread, never the
   * main one. A [GeofenceError] rejects with its code and message; anything else rejects UNKNOWN with a fixed message.
   */
  private fun geofenceCall(promise: Promise, block: (GeofenceService) -> Any?) {
    runtime()
    val service = RuntimeHolder.geofences
    if (service == null) {
      promise.reject("UNKNOWN", "geofence store unavailable", null)
      return
    }
    try {
      promise.resolve(block(service))
    } catch (e: GeofenceError) {
      promise.reject(e.code, e.message, e)
    } catch (e: Exception) {
      promise.reject("UNKNOWN", "geofence operation failed", e)
    }
  }

  /** Runs on the main thread (inline when already there), where the journey runner lives. */
  private fun <T> onMain(block: (TrackerHost) -> T): T = MainThread.gate.call { block(host()) }

  override fun definition() = ModuleDefinition {
    Name("WiseTracker")

    Events("status", "location", "gap", "delayed", "error", "nativeEvent")

    OnActivityEntersForeground { AndroidSync.request(SyncTrigger.APP_RESUME) }

    OnActivityEntersBackground { AndroidSync.request(SyncTrigger.APP_PAUSE) }

    // The module is created once per JavaScript runtime; the tracker and runtime outlive it.
    OnCreate {
      onMain { it.attach { name, body -> sendEvent(name, body) } }
      val rt = runtime()
      rt.attachBridge(bridgeId) { event ->
        sendEvent(
          "nativeEvent",
          mapOf(
            "name" to event.name,
            "payload" to mapOf("value" to event.payload),
            "watchId" to event.watchId,
          ),
        )
      }
      rt.restore(EntryReason.APP_LAUNCH).whenComplete { _, err ->
        AndroidSync.requestAfterRestore(err)
        val ctx = appContext.reactContext ?: return@whenComplete
        // Off the runtime queue: the policy and the executor wait on that queue.
        SavedCommandRunner.pool.execute {
          // Every launch reconciles (a force stop drops all registrations) and replays the inbox.
          if (err == null) runCatching { AndroidRestore.afterRestore(ctx, RestoreEntry.APP_LAUNCH) }
          FgsWiring.refreshAfterRestore(ctx, rt)
          FgsWiring.gate?.retryPending(LaunchSource.APP_FOREGROUND)
        }
      }
    }

    OnDestroy {
      runtime().detachBridge(bridgeId)
      // Like iOS: queue it on the main thread and don't wait.
      MainThread.gate.postAsync { TrackerHost.get(appContext.reactContext ?: return@postAsync).detach() }
    }

    Function("getLibraryVersion") {
      "${WiseTrackerCore.libraryVersion()}-android"
    }

    // Milestone 1 Runtime & Bridge Contract (v5/v4 surface).
    // Incoming maps are deep-copied synchronously on the caller thread before hitting CommandQueue.

    AsyncFunction("ready") { config: Map<String, Any?>, promise: Promise ->
      val copied = MapCopier.deepCopy(config)
      runtime().ready(bridgeId, copied).whenComplete { state, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else {
          AndroidSync.instance?.firstReady()
          promise.resolve(state.toMap())
        }
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("setConfig") { config: Map<String, Any?>, promise: Promise ->
      val copied = MapCopier.deepCopy(config)
      runtime().setConfig(copied).whenComplete { state, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(state.toMap())
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("reset") { config: Map<String, Any?>, promise: Promise ->
      val copied = MapCopier.deepCopy(config)
      runtime().reset(copied).whenComplete { state, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(state.toMap())
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("getState") { promise: Promise ->
      runtime().getState().whenComplete { state, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(state.toMap())
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("start") { promise: Promise ->
      runtime().start().whenComplete { state, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(state.toMap())
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("stop") { promise: Promise ->
      runtime().stop().whenComplete { state, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(state.toMap())
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("startGeofences") { promise: Promise ->
      runtime().startGeofences().whenComplete { state, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(state.toMap())
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("changePace") { isMoving: Boolean, promise: Promise ->
      runtime().changePace(isMoving).whenComplete { state, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(state.toMap())
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("getCurrentPosition") { options: Map<String, Any?>, promise: Promise ->
      val copied = MapCopier.deepCopy(options)
      runtime().getCurrentPosition(copied).whenComplete { location, err ->
        if (err != null) {
          val cause = (err as? java.util.concurrent.CompletionException)?.cause ?: err
          val locErr = cause as? LocationRequestException
          if (locErr != null) {
            promise.reject(locErr.errorCode.code.toString(), locErr.message, locErr)
          } else {
            promise.reject("UNKNOWN", cause.message, cause)
          }
        } else {
          promise.resolve(location)
        }
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("watchPosition") { watchId: String, options: Map<String, Any?>, promise: Promise ->
      if (watchId.isEmpty()) throw TrackerError("INVALID_ARGUMENT")
      val copied = MapCopier.deepCopy(options)
      runtime().watchPosition(bridgeId, watchId, copied).whenComplete { _, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("stopWatchPosition") { watchId: String, promise: Promise ->
      if (watchId.isEmpty()) throw TrackerError("INVALID_ARGUMENT")
      runtime().stopWatchPosition(watchId).whenComplete { removed, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(removed)
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("getOdometer") { promise: Promise ->
      runtime().getOdometer().whenComplete { total, err ->
        if (err != null) promise.reject("UNKNOWN", err.message, err)
        else promise.resolve(total)
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("setOdometer") { value: Double, promise: Promise ->
      if (!value.isFinite() || value < 0.0) throw TrackerError("INVALID_ARGUMENT")
      runtime().setOdometer(value).whenComplete { location, err ->
        if (err != null) {
          val cause = (err as? java.util.concurrent.CompletionException)?.cause ?: err
          val locErr = cause as? LocationRequestException
          if (locErr != null) {
            promise.reject(locErr.errorCode.code.toString(), locErr.message, locErr)
          } else {
            promise.reject("UNKNOWN", cause.message, cause)
          }
        } else {
          promise.resolve(location)
        }
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("resetOdometer") { promise: Promise ->
      runtime().resetOdometer().whenComplete { location, err ->
        if (err != null) {
          val cause = (err as? java.util.concurrent.CompletionException)?.cause ?: err
          val locErr = cause as? LocationRequestException
          if (locErr != null) {
            promise.reject(locErr.errorCode.code.toString(), locErr.message, locErr)
          } else {
            promise.reject("UNKNOWN", cause.message, cause)
          }
        } else {
          promise.resolve(location)
        }
      }
    }.runOnQueue(Queues.MAIN)

    // Uploads the queue now (slice 8.2). Resolves with the uploaded rows' record_json; rejects NO_URL or SYNC_FAILED.
    // Expo's promise carries no extra fields, so the HTTP status (0 for network or timeout) is in the message as status=N.
    AsyncFunction("sync") { promise: Promise ->
      runtime()
      val sync = AndroidSync.instance
      if (sync == null) {
        promise.reject("SYNC_FAILED", "status=0", null)
      } else {
        sync.sync { result ->
          val error = result.error
          when {
            error == null -> promise.resolve(RecordJson.parseAll(result.uploadedRecordJson))
            error.code == "NO_URL" -> promise.reject("NO_URL", "http.url is blank", null)
            else -> promise.reject("SYNC_FAILED", "status=${error.status}", null)
          }
        }
      }
    }

    // Public in every build (the RPC command destroyLocations runs the same deletion). Resolves the deleted row count.
    AsyncFunction("destroyLocations") { promise: Promise ->
      runtime()
      val db = RuntimeHolder.database
      if (db == null) {
        promise.reject("UNKNOWN", "The location queue is not available", null)
      } else {
        runCatching { db.destroyLocations() }
          .onSuccess { promise.resolve(it) }
          .onFailure { promise.reject("UNKNOWN", "destroyLocations failed", it) }
      }
    }

    // Debug builds only (FLAG_DEBUGGABLE): scripts/http-matrix.sh fills and reads the upload queue with this.
    // op is insert (count rows, fire = also request a new-record sync check), count or clear. Rows carry no location.
    AsyncFunction("debugQueue") { op: String, count: Int, fire: Boolean, promise: Promise ->
      val ctx = appContext.reactContext
      val debuggable = ctx != null && (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
      runtime()
      val db = RuntimeHolder.database
      if (!debuggable || db == null) {
        promise.reject("UNKNOWN", "debugQueue is not available", null)
      } else {
        runCatching { DebugQueue.run(db, op, count) }
          .onSuccess { promise.resolve(it) }
          .onFailure { promise.reject("UNKNOWN", "debugQueue failed", it) }
        if (fire && op == "insert") AndroidSync.request(SyncTrigger.NEW_RECORD)
      }
    }

    // Debug builds only: scripts/geofence-matrix.sh injects a transition or a fix placed relative to a stored geofence
    // (counts only come back, never a coordinate). Rejects in a non-debuggable build.
    AsyncFunction("debugGeofence") { op: String, identifier: String, action: String, distance: Double, accuracy: Double, promise: Promise ->
      val ctx = appContext.reactContext
      val debuggable = ctx != null && (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
      runtime()
      val rt = RuntimeHolder.geofenceRuntime
      val db = RuntimeHolder.database
      val service = RuntimeHolder.geofences
      if (!debuggable || rt == null || db == null || service == null) {
        promise.reject("UNKNOWN", "debugGeofence is not available", null)
      } else {
        val target =
          object : DebugGeofenceTarget {
            override fun transition(t: GeofenceNativeTransition, done: () -> Unit) = rt.onTransition(t, done)

            override fun fix(fix: GeofenceFix) = rt.onFix(fix)

            override fun pendingCount(): Int = db.activeTransitionRows().count { it.stored.entryState == 2 }
          }
        try {
          val stored = try { service.get(identifier) } catch (_: Exception) { null }
          DebugGeofenceInjection.run(
            true, op, action, distance, accuracy, stored, target, System.currentTimeMillis(), SystemClock.elapsedRealtime(),
          ) { promise.resolve(it) }
        } catch (e: Exception) {
          promise.reject("UNKNOWN", "debugGeofence failed", e)
        }
      }
    }

    // Geofence storage API (slice 10.1b). Add and remove resolve true.
    AsyncFunction("addGeofence") { geofence: Map<String, Any?>, promise: Promise ->
      val copied = MapCopier.deepCopy(geofence)
      geofenceCall(promise) { it.add(copied); true }
    }

    AsyncFunction("addGeofences") { geofences: List<Map<String, Any?>>, promise: Promise ->
      val copied = geofences.map { MapCopier.deepCopy(it) }
      geofenceCall(promise) { it.addAll(copied); true }
    }

    AsyncFunction("removeGeofence") { identifier: String, promise: Promise ->
      geofenceCall(promise) { it.remove(identifier); true }
    }

    AsyncFunction("removeGeofences") { identifiers: List<String>, promise: Promise ->
      val copied = identifiers.toList()
      geofenceCall(promise) { it.removeMany(copied); true }
    }

    AsyncFunction("removeAllGeofences") { promise: Promise ->
      geofenceCall(promise) { it.removeMany(null); true }
    }

    AsyncFunction("getGeofences") { promise: Promise ->
      geofenceCall(promise) { s -> s.list().map { GeofencePayload.of(it) } }
    }

    AsyncFunction("getGeofence") { identifier: String, promise: Promise ->
      geofenceCall(promise) { GeofencePayload.of(it.get(identifier)) }
    }

    AsyncFunction("geofenceExists") { identifier: String, promise: Promise ->
      geofenceCall(promise) { it.exists(identifier) }
    }

    // Existing journey API (preserved during migration)

    AsyncFunction("requestAccess") { level: String, promise: Promise ->
      if (level != "whileUsing" && level != "always") throw TrackerError("INVALID_ARGUMENT")
      onMain { h -> h.requestAccess(appContext.permissions, level == "always") { promise.resolve(it) } }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("isIgnoringBatteryOptimizations") {
      BatteryExemption.isGranted(appContext.reactContext ?: throw TrackerError("STORE_UNAVAILABLE"))
    }

    AsyncFunction("requestIgnoreBatteryOptimizations") {
      appContext.currentActivity?.let { BatteryExemption.ask(it) } ?: false
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("startJourney") { options: Map<String, Any?> ->
      val id = options["id"] as? String
      val owner = options["owner"] as? String
      val limit = (options["timeLimitMs"] as? Number)?.toLong()
      if (id == null || owner == null || limit == null) throw TrackerError("INVALID_ARGUMENT")
      onMain { it.start(id, owner, limit) }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("endJourney") { id: String -> onMain { it.end(id) } }.runOnQueue(Queues.MAIN)

    AsyncFunction("resumeJourney") { id: String -> onMain { it.resume(id) } }.runOnQueue(Queues.MAIN)

    AsyncFunction("getStatus") { onMain { it.status() } }.runOnQueue(Queues.MAIN)

    AsyncFunction("getLocations") { options: Map<String, Any?> ->
      val journeyId = options["journeyId"] as? String
      val owner = options["owner"] as? String
      if (journeyId == null || owner == null) throw TrackerError("INVALID_ARGUMENT")
      onMain { it.locations(owner, journeyId) }
    }.runOnQueue(Queues.MAIN)
  }
}
