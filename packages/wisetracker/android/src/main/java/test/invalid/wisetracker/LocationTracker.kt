package test.invalid.wisetracker

import android.Manifest
import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.common.api.ApiException
import wisetracker.core.AccessLevel
import wisetracker.core.DiagLine
import wisetracker.core.DiagSink
import wisetracker.core.AccessMapper
import wisetracker.core.Mode
import wisetracker.core.PortFailure
import wisetracker.core.TrackingDeadline
import wisetracker.core.TrackingGate
import wisetracker.core.TrackingPort
import wisetracker.core.UpdatesRemoval

/**
 * The Google Play services (Fused Location Provider) side of tracking: starts and stops updates and
 * passes fixes upward. Main thread only. Never logs, prints or stores a location. Starts the
 * foreground service first, so updates keep arriving in the background.
 */
class LocationTracker(private val context: Context) : TrackingPort {
  private val client = LocationServices.getFusedLocationProviderClient(context)
  private val locationManager = context.getSystemService(LocationManager::class.java)

  /** The platform refused or lost the updates request after it was accepted. */
  var onFailure: (() -> Unit)? = null

  /** Diagnostics lines; null in release builds. */
  var diag: DiagSink? = null

  /** The deadline of the journey being tracked (protected clock), so updates stop by themselves. */
  var deadlineMs: () -> Long? = { null }

  /**
   * Updates go to LocationResultReceiver through this PendingIntent, so a frozen process is woken to
   * receive them. Explicit target, stable request code, mutable because Play services adds the result.
   * Stop builds the same one to remove the request.
   */
  private fun pendingIntent(): PendingIntent =
    PendingIntent.getBroadcast(
      context, REQUEST_CODE, Intent(context, LocationResultReceiver::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
    )

  private fun granted(permission: String) =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

  val precise: Boolean get() = granted(Manifest.permission.ACCESS_FINE_LOCATION)

  val accessLevel: AccessLevel
    get() =
      AccessMapper.level(
        fine = precise,
        coarse = granted(Manifest.permission.ACCESS_COARSE_LOCATION),
        background = granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
      )

  val locationServicesOn: Boolean get() = locationManager.isLocationEnabled

  /** True while the app has a visible activity (the system calls its process foreground importance). */
  val appIsActive: Boolean
    get() {
      val info = ActivityManager.RunningAppProcessInfo()
      ActivityManager.getMyMemoryState(info)
      return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

  // MARK: TrackingPort

  override fun requestTracking(mode: Mode) {
    val level = accessLevel
    if (level != AccessLevel.ALWAYS && level != AccessLevel.WHILE_USING) throw PortFailure()
    if (!locationServicesOn) throw PortFailure()
    // Under While Using, wait until the app is open (the core retries); never start from the background.
    if (!TrackingGate.allows(mode, appIsActive)) throw PortFailure()
    try {
      if (!TrackingService.running) context.startForegroundService(TrackingService.startIntent(context))
      val builder =
        LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
          .setMinUpdateIntervalMillis(1000L)
          .setMinUpdateDistanceMeters(0f)
      // The request ends at the time limit even if nothing else runs (the phone asleep, no fixes).
      deadlineMs()?.let { deadline ->
        builder.setDurationMillis(
          TrackingDeadline.requestDurationMs(deadline, SystemClock.elapsedRealtime()) ?: throw PortFailure()
        )
      }
      client.requestLocationUpdates(builder.build(), pendingIntent())
        .addOnFailureListener { e ->
          val code = (e as? ApiException)?.statusCode?.toString() ?: e.javaClass.simpleName
          diag?.log(DiagLine.error(null, "UPDATES_FAILED_$code"))
          onFailure?.invoke()
        }
      diag?.log(DiagLine.locationRequest("start", mode))
    } catch (e: Exception) {
      diag?.log(DiagLine.error(null, "REQUEST_REFUSED_${e.javaClass.simpleName}"))
      throw PortFailure()
    }
  }

  override fun stopTracking() {
    // Removing updates that were never requested is harmless. A failure is logged and retried once.
    UpdatesRemoval.remove(diag) { onFailure ->
      client.removeLocationUpdates(pendingIntent()).addOnFailureListener { onFailure(it) }
    }
    diag?.log(DiagLine.locationRequest("stop", null))
  }

  private companion object {
    // Fixed forever: an older registration can only be removed with the same identity.
    const val REQUEST_CODE = 4
  }
}
