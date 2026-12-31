package test.invalid.wisetracker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.LocationResult
import java.util.UUID
import wisetracker.core.AlarmKind
import wisetracker.core.EntryReason
import wisetracker.core.InboxEntry
import wisetracker.core.InboxKind
import wisetracker.core.LaunchSource
import wisetracker.core.MotionActivityType
import wisetracker.core.MotionAnchor
import wisetracker.core.RestoreEntry
import wisetracker.core.StationaryRegionId

/**
 * Base of every wake receiver (Decision 9): [commands] reads the broadcast, then goAsync() keeps the
 * process alive while [SavedCommandRunner] saves, processes and finishes exactly once. Nothing slow
 * runs on the main thread.
 */
abstract class SavedCommandReceiver : BroadcastReceiver() {
  /** What the broadcast asks for, or null when it asks for nothing. Must be quick: runs on the main thread. */
  protected abstract fun commands(context: Context, intent: Intent): ReceivedCommands?

  override fun onReceive(context: Context, intent: Intent) {
    val received = try { commands(context, intent) } catch (_: Exception) { null } ?: return
    val pending = goAsync()
    SavedCommandRunner.run(context.applicationContext, received, { pending.finish() })
  }

  protected fun entry(kind: InboxKind, build: (InboxEntry) -> InboxEntry = { it }): InboxEntry =
    build(InboxEntry(UUID.randomUUID().toString(), kind, System.currentTimeMillis()))
}

/** BOOT_COMPLETED and MY_PACKAGE_REPLACED. Not exported: the system delivers these two broadcasts to it regardless. */
class BootReceiver : SavedCommandReceiver() {
  override fun commands(context: Context, intent: Intent): ReceivedCommands? =
    when (intent.action) {
      Intent.ACTION_BOOT_COMPLETED ->
        ReceivedCommands(listOf(entry(InboxKind.BOOT)), restoreEntry = RestoreEntry.BOOT, reason = EntryReason.BOOT)
      Intent.ACTION_MY_PACKAGE_REPLACED ->
        // An update is never a reboot; it reconciles. There is no separate entry reason, so it restores as a boot wake.
        ReceivedCommands(listOf(entry(InboxKind.PACKAGE_REPLACED)), restoreEntry = RestoreEntry.PACKAGE_REPLACED, reason = EntryReason.BOOT)
      else -> null
    }
}

/** Activity Recognition transitions (a PendingIntent that Play services fills in). Not exported. */
class MotionActivityReceiver : SavedCommandReceiver() {
  override fun commands(context: Context, intent: Intent): ReceivedCommands? {
    if (!ActivityTransitionResult.hasResult(intent)) return null
    val result = ActivityTransitionResult.extractResult(intent) ?: return null
    val entries =
      result.transitionEvents.mapNotNull { event ->
        val type =
          when (event.activityType) {
            DetectedActivity.IN_VEHICLE -> MotionActivityType.IN_VEHICLE
            DetectedActivity.ON_BICYCLE -> MotionActivityType.ON_BICYCLE
            DetectedActivity.ON_FOOT -> MotionActivityType.ON_FOOT
            DetectedActivity.RUNNING -> MotionActivityType.RUNNING
            DetectedActivity.WALKING -> MotionActivityType.WALKING
            DetectedActivity.STILL -> MotionActivityType.STILL
            else -> return@mapNotNull null
          }
        entry(InboxKind.ACTIVITY_TRANSITION) {
          it.copy(activityType = type, activityEnter = event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER)
        }
      }
    return if (entries.isEmpty()) null else ReceivedCommands(entries, reason = EntryReason.ACTIVITY)
  }
}

/** The stationary geofence EXIT. The triggering location rides along in memory only. Not exported. */
class StationaryGeofenceReceiver : SavedCommandReceiver() {
  override fun commands(context: Context, intent: Intent): ReceivedCommands? {
    val event = GeofencingEvent.fromIntent(intent) ?: return null
    if (event.hasError() || event.geofenceTransition != Geofence.GEOFENCE_TRANSITION_EXIT) return null
    val entries =
      event.triggeringGeofences.orEmpty().map { it.requestId }.filter { StationaryRegionId.isOwned(it) }.map { id ->
        entry(InboxKind.GEOFENCE_EXIT) { it.copy(regionId = id) }
      }
    if (entries.isEmpty()) return null
    val live =
      event.triggeringLocation?.let {
        MotionAnchor.from(AndroidLocationRequestMapper.toLocationFix(it, SystemClock.elapsedRealtime(), System.currentTimeMillis()))
      }
    return ReceivedCommands(entries, liveLocation = live, reason = EntryReason.GEOFENCE)
  }
}

/** Significant-change location updates. A fix has no inbox kind (no coordinates are saved); it goes to the hub. Not exported. */
class SignificantLocationReceiver : SavedCommandReceiver() {
  override fun commands(context: Context, intent: Intent): ReceivedCommands? {
    if (!LocationResult.hasResult(intent)) return null
    val result = LocationResult.extractResult(intent) ?: return null
    return ReceivedCommands(
      entries = emptyList(),
      reason = EntryReason.BACKGROUND_FETCH,
      onLive = {
        RuntimeHolder.provider?.handleLocationResult(result)
        FgsWiring.gate?.retryPending(LaunchSource.LOCATION_UPDATE)
      },
    )
  }
}

/** The one-shot alarms (Decision 3). The kind and token travel as extras; the token is also saved. Not exported. */
class TrackingAlarmReceiver : SavedCommandReceiver() {
  override fun commands(context: Context, intent: Intent): ReceivedCommands? {
    val kind = intent.getStringExtra(TrackingIntents.EXTRA_KIND)?.let { runCatching { AlarmKind.valueOf(it) }.getOrNull() } ?: return null
    val token = if (intent.hasExtra(TrackingIntents.EXTRA_TOKEN)) intent.getLongExtra(TrackingIntents.EXTRA_TOKEN, 0L) else null
    return ReceivedCommands(
      listOf(entry(InboxKind.ALARM) { it.copy(alarmKind = kind, token = token) }),
      reason = EntryReason.ALARM,
    )
  }
}
