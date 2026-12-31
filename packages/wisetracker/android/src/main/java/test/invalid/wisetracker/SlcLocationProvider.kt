package test.invalid.wisetracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import wisetracker.core.SignificantChangesPort
import wisetracker.core.SlcPort

/**
 * Coarse "significant changes" location source: a Fused low-power request (about 500 m apart, about
 * 5 minutes) that wakes the app when the phone has moved a long way. Updates arrive at
 * [SignificantLocationReceiver] through a PendingIntent, so they survive process death; the receiver
 * hands them to the same [AndroidLocationProvider] path as every other fix (Slice 7.2, Decision 14).
 */
class SlcLocationProvider(
  private val context: Context,
  private val fusedClient: FusedLocationProviderClient = LocationServices.getFusedLocationProviderClient(context),
) : SignificantChangesPort, SlcPort {
  @Volatile private var active = false

  @SuppressLint("MissingPermission")
  @Synchronized
  override fun startIfAllowed() {
    if (active || !hasLocationPermission()) return
    val request =
      LocationRequest.Builder(Priority.PRIORITY_LOW_POWER, INTERVAL_MS)
        .setMinUpdateDistanceMeters(DISTANCE_METERS)
        .build()
    active = true
    // The same PendingIntent identity replaces any earlier request, including one a dead process made.
    fusedClient.requestLocationUpdates(request, TrackingIntents.significantChanges(context))
      .addOnFailureListener { active = false }
  }

  override fun start() = startIfAllowed()

  /** Always asks the OS to drop the request: after a process restart this object does not know what is registered. */
  @Synchronized
  override fun stop() {
    active = false
    fusedClient.removeLocationUpdates(TrackingIntents.significantChanges(context))
  }

  private fun hasLocationPermission(): Boolean =
    context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
      context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

  companion object {
    const val INTERVAL_MS = 5 * 60 * 1000L
    const val DISTANCE_METERS = 500f
  }
}
