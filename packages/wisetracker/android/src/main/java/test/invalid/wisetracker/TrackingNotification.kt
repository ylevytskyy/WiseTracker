package test.invalid.wisetracker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import wisetracker.core.Status

/** The ongoing notification of the tracking service. Never contains a location. */
object TrackingNotification {
  const val CHANNEL_ID = "wisetracker_tracking"
  const val ID = 7301

  /** The line under the title. While ending, the end has not been saved yet (it is retried). */
  fun body(status: Status): String =
    when (status) {
      Status.ENDING -> "Could not save the end of the journey yet. Trying again. Tap End to retry."
      Status.PAUSED -> "Location is paused. Tap End to stop the journey."
      else -> "Recording your journey. Tap End to stop."
    }

  fun ensureChannel(context: Context) {
    val nm = context.getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel(CHANNEL_ID) == null) {
      nm.createNotificationChannel(
        NotificationChannel(CHANNEL_ID, "Journey tracking", NotificationManager.IMPORTANCE_LOW)
      )
    }
  }

  /** The notification while only the runtime (not a journey) holds the service. */
  fun buildRuntime(context: Context): Notification {
    ensureChannel(context)
    val open =
      context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
        PendingIntent.getActivity(context, 2, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
      }
    return Notification.Builder(context, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.ic_menu_mylocation)
      .setContentTitle("Location tracking")
      .setContentText("Tracking is on.")
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setCategory(Notification.CATEGORY_SERVICE)
      .setContentIntent(open)
      .build()
  }

  fun build(context: Context, status: Status): Notification {
    ensureChannel(context)
    val endIntent =
      PendingIntent.getService(
        context, 1,
        Intent(context, TrackingService::class.java).setAction(TrackingService.ACTION_END),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )
    val open =
      context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
        PendingIntent.getActivity(context, 2, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
      }
    return Notification.Builder(context, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.ic_menu_mylocation)
      .setContentTitle("Journey in progress")
      .setContentText(body(status))
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setCategory(Notification.CATEGORY_SERVICE)
      .setContentIntent(open)
      .addAction(Notification.Action.Builder(null, "End", endIntent).build())
      .build()
  }
}
