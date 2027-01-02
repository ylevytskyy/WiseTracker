package test.invalid.wisetracker

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import wisetracker.core.AlarmKind

/**
 * Every PendingIntent this library registers with the OS. Each has one stable identity (explicit
 * component, fixed request code), so registering again replaces the old registration and a restarted
 * process can cancel or refresh what an earlier one made. Extras are not part of the identity.
 */
internal object TrackingIntents {
  const val EXTRA_KIND = "test.invalid.wisetracker.ALARM_KIND"
  const val EXTRA_TOKEN = "test.invalid.wisetracker.ALARM_TOKEN"

  private const val ALARM_BASE = 7200
  private const val ACTIVITY_CODE = 7210
  private const val GEOFENCE_CODE = 7211
  private const val SLC_CODE = 7212
  private const val USER_GEOFENCE_CODE = 7213
  private const val PROXIMITY_GEOFENCE_CODE = 7220
  private const val GEOFENCE_LOCATION_CODE = 7221
  private const val TRACKING_LOCATION_CODE = 7222

  private val mutableFlag = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0

  fun alarmIntent(context: Context, kind: AlarmKind, token: Long?): Intent =
    Intent(context, TrackingAlarmReceiver::class.java).putExtra(EXTRA_KIND, kind.name).apply {
      if (token != null) putExtra(EXTRA_TOKEN, token)
    }

  /** Immutable: nothing outside this app fills it in. The token travels as an extra and is also saved. */
  fun alarm(context: Context, kind: AlarmKind, token: Long?): PendingIntent =
    PendingIntent.getBroadcast(
      context, ALARM_BASE + kind.ordinal, alarmIntent(context, kind, token),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

  /** The registered alarm intent of [kind], or null when none exists. Creates nothing. */
  fun findAlarm(context: Context, kind: AlarmKind): PendingIntent? =
    PendingIntent.getBroadcast(
      context, ALARM_BASE + kind.ordinal, alarmIntent(context, kind, null),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
    )

  /** Mutable because Play services fills in the transition result. */
  fun activity(context: Context): PendingIntent =
    PendingIntent.getBroadcast(
      context, ACTIVITY_CODE, Intent(context, MotionActivityReceiver::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
    )

  /** Mutable because Play services fills in the geofence event. */
  fun geofence(context: Context): PendingIntent =
    PendingIntent.getBroadcast(
      context, GEOFENCE_CODE, Intent(context, StationaryGeofenceReceiver::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
    )

  /** User geofences (slice 10.1c). Separate from [geofence] so the stationary `removeAllOwned` cannot remove them. Mutable because Play services fills in the event. */
  fun userGeofence(context: Context): PendingIntent =
    PendingIntent.getBroadcast(
      context, USER_GEOFENCE_CODE, Intent(context, GeofenceTransitionReceiver::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
    )

  /** The geofences-only proximity region (slice 10.2d). Separate from the user and stationary ones so neither removal can touch it. Mutable because Play services fills in the event. */
  fun proximityGeofence(context: Context): PendingIntent =
    PendingIntent.getBroadcast(
      context, PROXIMITY_GEOFENCE_CODE, Intent(context, ProximityGeofenceReceiver::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
    )

  /** The geofences-only high-accuracy location updates (slice 10.2d). Mutable because Play services fills in the location result. */
  fun geofenceLocation(context: Context): PendingIntent =
    PendingIntent.getBroadcast(
      context, GEOFENCE_LOCATION_CODE, Intent(context, GeofenceLocationReceiver::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
    )

  /**
   * The tracking location updates. A foreground broadcast: the background queue is served late, and these arrive about once
   * a second while moving. Mutable because Play services fills in the location result.
   */
  fun trackingLocation(context: Context): PendingIntent =
    PendingIntent.getBroadcast(
      context, TRACKING_LOCATION_CODE,
      Intent(context, TrackingLocationReceiver::class.java).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
      PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
    )

  /** Mutable because Play services fills in the location result. */
  fun significantChanges(context: Context): PendingIntent =
    PendingIntent.getBroadcast(
      context, SLC_CODE, Intent(context, SignificantLocationReceiver::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
    )
}
