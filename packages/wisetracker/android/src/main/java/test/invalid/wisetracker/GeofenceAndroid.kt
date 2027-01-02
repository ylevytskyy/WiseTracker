package test.invalid.wisetracker

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import wisetracker.core.Cancellable
import wisetracker.core.ClientBackedGeofencePort
import wisetracker.core.DefaultLocationTimerScheduler
import wisetracker.core.DiagSink
import wisetracker.core.DwellMode
import wisetracker.core.EntryReason
import wisetracker.core.GeofenceCoordinator
import wisetracker.core.GeofenceGroup
import wisetracker.core.GeofenceNativeTransition
import wisetracker.core.GeofenceRegistrationPlan
import wisetracker.core.GeofenceSpec
import wisetracker.core.GeofenceTransitionType
import wisetracker.core.HubFreshFixPort
import wisetracker.core.InitialCheckMode
import wisetracker.core.LocationHub
import wisetracker.core.RestoreEntry
import wisetracker.core.GeofenceLog
import wisetracker.core.GeofenceOsClient
import wisetracker.core.GeofenceReconciler
import wisetracker.core.GeofenceRequestId
import wisetracker.core.GeofenceRuntime
import wisetracker.core.GeofenceSettings
import wisetracker.core.GeofenceStateProvider
import wisetracker.core.GeofenceTransitionService
import wisetracker.core.HeldDelivery
import wisetracker.core.GeofenceTrackingMode
import wisetracker.core.LoweredCapacity
import wisetracker.core.OsAddResult
import wisetracker.core.RuntimeGeofenceEvents
import wisetracker.core.StoredGeofence
import wisetracker.core.liveRequestIds
import wisetracker.core.RuntimeGeofenceTransitionEvents
import wisetracker.core.SyncExecutor
import wisetracker.core.SyncTrigger
import wisetracker.core.TrackingRuntimeCore

/**
 * Receives user geofence transitions from Play services (a PendingIntent). Not exported. [onReceive] only parses; the work runs on
 * a pool thread under goAsync, which finishes when the service has settled the transition or after [GUARD_MS], whichever is first.
 * Never logs a coordinate, identifier or extras.
 */
class GeofenceTransitionReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val event = try { GeofencingEvent.fromIntent(intent) } catch (_: Exception) { null } ?: return
    val diag = AndroidMotion.diag(context)
    if (event.hasError()) {
      diag?.log("geofence transition error: code=${event.errorCode}")
      return
    }
    val receivedAt = System.currentTimeMillis()
    val location = event.triggeringLocation?.let { AndroidLocationRequestMapper.toLocationFix(it, SystemClock.elapsedRealtime(), receivedAt) }
    val transition = GeofenceTransitionType.transition(event.geofenceTransition, event.triggeringGeofences.orEmpty().map { it.requestId }, location, receivedAt)
    if (transition == null) {
      diag?.log("geofence transition dropped: type=${event.geofenceTransition}")
      return
    }
    // Null when called outside a broadcast (a test calling onReceive directly): then there is nothing to hold open.
    val pending: PendingResult? = goAsync()
    val app = context.applicationContext
    // Finishes only when the transition settles, on a throw (dropped: the OS reports the next one), or after the guard.
    HeldDelivery.run(
      execute = { SavedCommandRunner.pool.execute(it) },
      schedule = { ms, fire ->
        val task = TIMERS.schedule({ fire() }, ms, TimeUnit.MILLISECONDS)
        Cancellable { task.cancel(false) }
      },
      guardMs = GUARD_MS,
      finish = { pending?.finish() },
      work = { done -> deliver(app, transition, done) },
    )
  }

  /** Restores the runtime in a cold process (an unrestored runtime reads as stopped), then hands the transition over. */
  private fun deliver(context: Context, transition: GeofenceNativeTransition, done: () -> Unit) {
    var handed = false
    // Builds the runtime and coordinator, restores once per process, then runs the callback.
    AndroidRestore.coordinator(context).process(
      entries = emptyList(),
      liveLocation = null,
      restoreEntry = RestoreEntry.WAKE,
      reason = EntryReason.GEOFENCE,
      onLive = {
        val runtime = RuntimeHolder.geofenceRuntime
        if (runtime != null) {
          handed = true
          runtime.onTransition(transition, done)
        }
      },
    )
    if (!handed) done()
  }

  private companion object {
    /** The broadcast limit is longer; a fresh fix takes at most 10 s. */
    const val GUARD_MS = 25_000L
    val TIMERS =
      ScheduledThreadPoolExecutor(1) { Thread(it, "wisetracker-geofence-guard").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
  }
}

/**
 * Play services geofencing for user geofences (decision 12). Every call blocks the calling thread (the geofence worker) for at most
 * [timeoutMs]; a timeout throws, because the OS may still have done it. [pendingInitial] says which of the given rows still wait for
 * their first initial check; [initialTriggerEntry] is the `geofenceInitialTriggerEntry` option (slice 10.2c design section 3).
 */
internal class PlayGeofenceOsClient(
  private val context: Context,
  private val timeoutMs: Long = 10_000L,
  private val pendingInitial: (List<Long>) -> Set<Long> = { emptySet() },
  private val initialTriggerEntry: () -> Boolean = { true },
) : GeofenceOsClient {
  private val client = LocationServices.getGeofencingClient(context)

  /**
   * One request per non-empty group; all or none: when a later group fails, the ids of the groups already added are removed again
   * before the failure is reported.
   */
  @SuppressLint("MissingPermission")
  override fun add(geofences: List<StoredGeofence>): OsAddResult {
    val groups = GeofenceRegistrationPlan.split(geofences, pendingInitial(geofences.map { it.id }), initialTriggerEntry())
    val added = mutableListOf<String>()
    for (group in groups) {
      val result =
        try {
          val request = buildRequest(group)
          await(client.addGeofences(request, TrackingIntents.userGeofence(context)))
          OsAddResult.OK
        } catch (e: ExecutionException) {
          val status = (e.cause as? ApiException)?.statusCode
          if (status == GeofenceStatusCodes.GEOFENCE_TOO_MANY_GEOFENCES) OsAddResult.TOO_MANY else OsAddResult.FAILED
        } catch (_: SecurityException) {
          OsAddResult.FAILED
        } catch (_: IllegalArgumentException) {
          OsAddResult.FAILED
        }
      if (result != OsAddResult.OK) {
        if (added.isNotEmpty()) {
          try {
            await(client.removeGeofences(added))
          } catch (_: Exception) {
            // The next reconcile finds them registered with no row of ours and removes them again.
          }
        }
        return result
      }
      added.addAll(group.geofences.map { GeofenceRequestId.of(it.row.id) })
    }
    return OsAddResult.OK
  }

  /** Never removes by PendingIntent: that would take the other registrations on it too. */
  override fun remove(requestIds: List<String>): Boolean =
    try {
      await(client.removeGeofences(requestIds))
      true
    } catch (_: ExecutionException) {
      false
    } catch (_: SecurityException) {
      false
    }

  internal fun buildRequest(group: GeofenceGroup): GeofencingRequest =
    GeofencingRequest.Builder().setInitialTrigger(group.initialTrigger).addGeofences(group.geofences.map { build(it) }).build()

  private fun build(spec: GeofenceSpec): Geofence {
    val row = spec.row
    val builder =
      Geofence.Builder()
        .setRequestId(GeofenceRequestId.of(row.id))
        .setCircularRegion(row.definition.latitude, row.definition.longitude, row.definition.radius.toFloat())
        .setTransitionTypes(spec.transitionTypes)
        .setExpirationDuration(Geofence.NEVER_EXPIRE)
    spec.loiteringDelayMs?.let { builder.setLoiteringDelay(it) }
    return builder.build()
  }

  private fun <T> await(task: Task<T>): T = Tasks.await(task, timeoutMs, TimeUnit.MILLISECONDS)
}

/** What the coordinator reads: runtime flags, the boot id as the registration epoch, and the in-memory capacity. */
internal class AndroidGeofenceState(
  private val context: Context,
  private val settings: () -> GeofenceSettings,
  private val capacity: LoweredCapacity,
) : GeofenceStateProvider {
  override val enabled: Boolean
    get() = settings().enabled

  override val trackingMode: GeofenceTrackingMode
    get() = settings().trackingMode

  override val proximityRadius: Double
    get() = settings().proximityRadius

  override fun capacity(): Int = capacity.capacity()

  override fun epoch(): String = AndroidBootId.current(context)

  override fun maxRegisterableRadius(): Double? = null
}

internal object GeofenceAndroid {
  /**
   * Builds the geofence worker, port, reconciler and coordinator over [db] and installs the runtime hooks. Every native call runs
   * on the worker thread, never on the runtime queue or the main thread.
   */
  fun install(context: Context, runtime: TrackingRuntimeCore, db: TrackingDatabase, diag: DiagSink?): GeofenceRuntime {
    val worker = Executors.newSingleThreadExecutor { Thread(it, "wisetracker-geofence").apply { isDaemon = true } }
    val log = GeofenceLog { line -> diag?.log(line) }
    // Its own hub: a geofence receiver holds its broadcast until the fix is there, so that fix cannot come as a broadcast.
    val fixProvider = AndroidLocationProvider(context, duringBroadcast = true)
    val fixes = LocationHub(fixProvider).also { fixProvider.hub = it }
    val capacity = LoweredCapacity(db, log)
    val osClient =
      PlayGeofenceOsClient(
        context,
        pendingInitial = { ids -> db.transitionRows(ids).filter { it.initialCheckPending }.map { it.stored.id }.toSet() },
        initialTriggerEntry = { runtime.geofenceSettings().initialTriggerEntry },
      )
    var coordinator: GeofenceCoordinator? = null
    val port =
      ClientBackedGeofencePort(
        osClient,
        { // Runs inside an evaluation on the worker: lower the cap, then queue another one.
          capacity.lowerAfterTooMany()
          coordinator?.request(null, true)
        },
        log,
      )
    val events = RuntimeGeofenceEvents { name, payload -> runtime.emitEvent(name, payload) }
    val state = AndroidGeofenceState(context, runtime::geofenceSettings, capacity)
    val transitions =
      GeofenceTransitionService(
        store = db,
        events = RuntimeGeofenceTransitionEvents { name, payload -> runtime.emitEvent(name, payload) },
        freshFix = HubFreshFixPort(fixes, DefaultLocationTimerScheduler(), log = log),
        contextProvider = runtime::geofenceRecordContext,
        dwellMode = DwellMode.NATIVE,
        enabled = { runtime.geofenceSettings().enabled },
        nowMs = System::currentTimeMillis,
        onRecordInserted = { AndroidSync.request(SyncTrigger.NEW_RECORD) },
        log = log,
        initialCheck = InitialCheckMode.OS_TRIGGER,
        initialTriggerEntry = { runtime.geofenceSettings().initialTriggerEntry },
        // A late OS event after stop(): drop the registration. Runs on the geofence worker.
        removeStale = { ids -> osClient.remove(ids) },
        // A late event can arrive while the runtime reads stopped (also before a cold launch restored it): never drop a live registration.
        liveRequestIds = { db.liveRequestIds() },
      )
    val created =
      GeofenceCoordinator(
        SyncExecutor { worker.execute(it) }, state, db, db, GeofenceReconciler(db, port, events, log), log, transitions,
        proximity = AndroidProximityTriggerPort(context),
        evaluationFix = HubFreshFixPort(fixes, DefaultLocationTimerScheduler(), log = log),
        nowWallMs = System::currentTimeMillis,
        nowMonotonicMs = SystemClock::elapsedRealtime,
      )
    coordinator = created
    return GeofenceRuntime(created, db::resetStates).also { runtime.geofenceHooks = it }
  }
}
