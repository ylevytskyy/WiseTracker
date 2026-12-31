package test.invalid.wisetracker

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import wisetracker.core.Cancellable
import wisetracker.core.DiagSink
import wisetracker.core.EntryReason
import wisetracker.core.GeofenceHighAccuracyPort
import wisetracker.core.HeldDelivery
import wisetracker.core.MergedStreamSettings
import wisetracker.core.ProximityTriggerPort
import wisetracker.core.RestoreEntry
import wisetracker.core.TFix

/**
 * The proximity trigger of geofences-only mode over capacity (slice 10.2d design section 4): one Play geofence with a fixed request id
 * (never a user id, so the user receiver and user removal ignore it), EXIT only, no expiry; an initial EXIT only when [arm] asks for it. Every call blocks the
 * geofence worker for at most [timeoutMs]; a failure throws and the coordinator tries again at its next evaluation. Never logs the centre.
 */
internal class AndroidProximityTriggerPort(private val context: Context, private val timeoutMs: Long = 10_000L) : ProximityTriggerPort {
  private val client = LocationServices.getGeofencingClient(context)

  @SuppressLint("MissingPermission")
  override fun arm(centreLat: Double, centreLon: Double, radiusM: Double, exitIfOutside: Boolean) {
    await(client.addGeofences(buildRequest(centreLat, centreLon, radiusM, exitIfOutside), TrackingIntents.proximityGeofence(context)))
  }

  override fun disarm() {
    await(client.removeGeofences(listOf(REQUEST_ID)))
  }

  /** [requestId] differs only in the device test, so a test run never replaces the app's own proximity geofence. */
  internal fun buildRequest(
    centreLat: Double,
    centreLon: Double,
    radiusM: Double,
    exitIfOutside: Boolean = false,
    requestId: String = REQUEST_ID,
  ): GeofencingRequest =
    GeofencingRequest.Builder()
      .setInitialTrigger(if (exitIfOutside) GeofencingRequest.INITIAL_TRIGGER_EXIT else 0)
      .addGeofence(
        Geofence.Builder()
          .setRequestId(requestId)
          .setCircularRegion(centreLat, centreLon, radiusM.toFloat())
          .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_EXIT)
          .setExpirationDuration(Geofence.NEVER_EXPIRE)
          .build()
      )
      .build()

  private fun <T> await(task: Task<T>): T = Tasks.await(task, timeoutMs, TimeUnit.MILLISECONDS)

  companion object {
    /** Not [wisetracker.core.GeofenceRequestId] shaped, so it can never be taken for a user geofence. */
    const val REQUEST_ID = "wisetracker-proximity"
  }
}

/** The proximity EXIT from Play services (a PendingIntent). Not exported. Hands over to the coordinator, then finishes. */
class ProximityGeofenceReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val event = try { GeofencingEvent.fromIntent(intent) } catch (_: Exception) { null } ?: return
    val diag = AndroidMotion.diag(context)
    if (event.hasError()) {
      diag?.log("geofence proximity error: code=${event.errorCode}")
      return
    }
    if (event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_EXIT) return
    if (event.triggeringGeofences.orEmpty().none { it.requestId == AndroidProximityTriggerPort.REQUEST_ID }) return
    val trigger = event.triggeringLocation?.let { TFix(it.latitude, it.longitude, it.accuracy.toDouble(), it.time) }
    val pending: PendingResult? = goAsync()
    val app = context.applicationContext
    // Finishes only when the exit's evaluation and re-arm are done, on a throw, or after the guard (as the transition receiver).
    HeldDelivery.run(
      execute = { SavedCommandRunner.pool.execute(it) },
      schedule = { ms, fire ->
        val task = TIMERS.schedule({ fire() }, ms, TimeUnit.MILLISECONDS)
        Cancellable { task.cancel(false) }
      },
      guardMs = GUARD_MS,
      finish = { pending?.finish() },
      work = { done ->
        var handed = false
        // Restores the runtime in a cold process, then hands over; the coordinator works on its own thread and calls done after the evaluation.
        AndroidRestore.coordinator(app).process(
          entries = emptyList(),
          liveLocation = null,
          restoreEntry = RestoreEntry.WAKE,
          reason = EntryReason.GEOFENCE,
          onLive = {
            val runtime = RuntimeHolder.geofenceRuntime
            if (runtime != null) {
              handed = true
              runtime.onProximityExit(trigger, done)
            }
          },
        )
        if (!handed) done()
      },
    )
  }

  private companion object {
    const val GUARD_MS = 25_000L
    val TIMERS =
      ScheduledThreadPoolExecutor(1) { Thread(it, "wisetracker-proximity-guard").apply { isDaemon = true } }.apply { removeOnCancelPolicy = true }
  }
}

/**
 * Fused updates for geofences-only mode (option `geofenceModeHighAccuracy`, slice 10.2d design section 4). They go to
 * [GeofenceLocationReceiver] through their own PendingIntent, not the hub, so they survive a frozen process and never mix with tracking
 * leases. [stop] removes that PendingIntent and works from a fresh process. Never logs a location.
 */
internal class AndroidGeofenceHighAccuracy(private val context: Context, private val diag: DiagSink?) : GeofenceHighAccuracyPort {
  private val client = LocationServices.getFusedLocationProviderClient(context)

  private fun pendingIntent(): PendingIntent = TrackingIntents.geofenceLocation(context)

  @SuppressLint("MissingPermission")
  override fun start(settings: MergedStreamSettings) {
    client.requestLocationUpdates(AndroidLocationRequestMapper.buildLocationRequest(settings), pendingIntent()).addOnFailureListener {
      diag?.log("geofence high accuracy failed: ${it.javaClass.simpleName}")
    }
  }

  override fun stop() {
    client.removeLocationUpdates(pendingIntent()).addOnFailureListener { diag?.log("geofence high accuracy stop failed: ${it.javaClass.simpleName}") }
  }
}

/** The high-accuracy fixes of geofences-only mode. Not exported. Each fix feeds the geofence coordinator only; none becomes a record. */
class GeofenceLocationReceiver : SavedCommandReceiver() {
  override fun commands(context: Context, intent: Intent): ReceivedCommands? {
    if (!LocationResult.hasResult(intent)) return null
    val locations = LocationResult.extractResult(intent)?.locations?.filterNotNull().orEmpty()
    if (locations.isEmpty()) return null
    val receivedProtected = SystemClock.elapsedRealtime()
    val receivedWall = System.currentTimeMillis()
    return ReceivedCommands(
      entries = emptyList(),
      reason = EntryReason.GEOFENCE,
      onLive = { app ->
        val runtime = RuntimeHolder.get(app)
        val done =
          locations.map { runtime.processGeofenceSourceFix(AndroidLocationRequestMapper.toLocationFix(it, receivedProtected, receivedWall)) }
        // The runner finishes the broadcast when this returns: wait for the runtime queue, bounded by its own timeout.
        runCatching { CompletableFuture.allOf(*done.toTypedArray()).get(5, TimeUnit.SECONDS) }
      },
    )
  }
}
