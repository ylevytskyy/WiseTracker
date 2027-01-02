package test.invalid.wisetracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AlarmManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.DetectedActivity
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import java.util.concurrent.TimeUnit
import wisetracker.core.ActivityRecognitionPort
import wisetracker.core.AlarmKind
import wisetracker.core.AlarmPort
import wisetracker.core.BootIds
import wisetracker.core.DiagSink
import wisetracker.core.MotionAnchor
import wisetracker.core.StationaryGeofencePort
import wisetracker.core.StationaryWatchdogPort

/** Android BOOT_COUNT as text; "0" when unreadable (the core treats that as unknown, never a reboot). */
internal object AndroidBootId {
  fun current(context: Context): String =
    BootIds.readOrUnknown {
      android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 0)
    }
}

/**
 * One-shot alarms that run in Doze (Decision 3): exact when the OS allows it (always on API 29-30),
 * otherwise inexact. Exact scheduling is never requested through a permission this library declares.
 */
class AndroidAlarmPort(private val context: Context) : AlarmPort {
  private val manager = context.getSystemService(AlarmManager::class.java)

  override val canScheduleExact: Boolean
    get() = Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()

  @SuppressLint("ScheduleExactAlarm")
  override fun schedule(kind: AlarmKind, token: Long, triggerAtElapsedMs: Long) {
    val pending = TrackingIntents.alarm(context, kind, token)
    if (canScheduleExact) {
      try {
        manager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pending)
        return
      } catch (_: SecurityException) {
        // The grant went away between the check and the call: fall back to the inexact alarm.
      }
    }
    manager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAtElapsedMs, pending)
  }

  override fun cancel(kind: AlarmKind) {
    val existing = TrackingIntents.findAlarm(context, kind) ?: return
    manager.cancel(existing)
    existing.cancel()
  }
}

/** The Activity Recognition Transition API (Decision 12). No permission prompt here (Slice 12.2). */
class AndroidActivityRecognitionPort(private val context: Context, private val diag: DiagSink? = null) : ActivityRecognitionPort {
  private val client = ActivityRecognition.getClient(context)

  override val hasPermission: Boolean
    get() = context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

  @SuppressLint("MissingPermission")
  override fun register(callback: (Boolean) -> Unit) {
    try {
      val enter = ActivityTransition.ACTIVITY_TRANSITION_ENTER
      val transitions =
        listOf(
          DetectedActivity.IN_VEHICLE, DetectedActivity.ON_BICYCLE, DetectedActivity.ON_FOOT,
          DetectedActivity.RUNNING, DetectedActivity.WALKING, DetectedActivity.STILL,
        ).map { ActivityTransition.Builder().setActivityType(it).setActivityTransition(enter).build() } +
          ActivityTransition.Builder()
            .setActivityType(DetectedActivity.STILL)
            .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT)
            .build()
      client
        .requestActivityTransitionUpdates(ActivityTransitionRequest(transitions), TrackingIntents.activity(context))
        .addOnCompleteListener { callback(it.isSuccessful) }
    } catch (_: SecurityException) {
      callback(false)
    }
  }

  @SuppressLint("MissingPermission")
  override fun unregister() {
    try {
      client.removeActivityTransitionUpdates(TrackingIntents.activity(context))
    } catch (_: SecurityException) {
      // Nothing registered without the grant.
    }
  }
}

/** The 150 m EXIT geofence (Decision 13). Every owned geofence shares one PendingIntent. */
class AndroidStationaryGeofencePort(private val context: Context) : StationaryGeofencePort {
  private val client = LocationServices.getGeofencingClient(context)

  @SuppressLint("MissingPermission")
  override fun arm(id: String, anchor: MotionAnchor, radiusMeters: Double, callback: (Boolean) -> Unit) {
    try {
      val geofence =
        Geofence.Builder()
          .setRequestId(id)
          .setCircularRegion(anchor.latitude, anchor.longitude, radiusMeters.toFloat())
          .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_EXIT)
          .setExpirationDuration(Geofence.NEVER_EXPIRE)
          .build()
      // Also report an exit when the phone is already outside as this is added: it may have left while the geofence was
      // being replaced. The engine checks every exit against the anchor, so an early one does no harm.
      val request = GeofencingRequest.Builder().setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_EXIT).addGeofence(geofence).build()
      client.addGeofences(request, TrackingIntents.geofence(context)).addOnCompleteListener { callback(it.isSuccessful) }
    } catch (_: Exception) {
      callback(false)
    }
  }

  override fun remove(id: String) {
    try {
      client.removeGeofences(listOf(id))
    } catch (_: Exception) {
      // Nothing to remove.
    }
  }

  override fun removeAllOwned() {
    try {
      client.removeGeofences(TrackingIntents.geofence(context))
    } catch (_: Exception) {
      // Nothing to remove.
    }
  }
}

/** WorkManager stationary watchdog (Decision 15): unique periodic work, 60 minutes, default initialization. */
class AndroidStationaryWatchdogPort(private val context: Context, private val diag: DiagSink? = null) : StationaryWatchdogPort {
  override fun enqueue() {
    try {
      val request = PeriodicWorkRequest.Builder(StationaryWatchdogWorker::class.java, PERIOD_MINUTES, TimeUnit.MINUTES).build()
      WorkManager.getInstance(context).enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
    } catch (_: Exception) {
      diag?.log("event=watchdogWork state=enqueueFailed")
    }
  }

  override fun cancel() {
    try {
      WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
    } catch (_: Exception) {
      diag?.log("event=watchdogWork state=cancelFailed")
    }
  }

  companion object {
    const val UNIQUE_NAME = "wisetracker.stationary-watchdog"
    const val PERIOD_MINUTES = 60L
  }
}

/** True when the last process start was after a force stop (API 35+); false when unknown. */
internal fun wasForceStopped(context: Context): Boolean {
  if (Build.VERSION.SDK_INT < 35) return false
  return try {
    context.getSystemService(ActivityManager::class.java).getHistoricalProcessStartReasons(1).firstOrNull()?.wasForceStopped() == true
  } catch (_: Exception) {
    false
  }
}
