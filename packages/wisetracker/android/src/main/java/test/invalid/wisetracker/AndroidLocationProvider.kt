package test.invalid.wisetracker

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import android.os.Looper
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import wisetracker.core.DesiredAccuracy
import wisetracker.core.FixTiming
import wisetracker.core.LocationErrorCode
import wisetracker.core.LocationFix
import wisetracker.core.LocationHub
import wisetracker.core.LocationProviderPort
import wisetracker.core.MergedStreamSettings
import wisetracker.core.ProtectedClock

/**
 * Pure mapper from core [DesiredAccuracy] and [MergedStreamSettings] to Google Play Services
 * [LocationRequest] / [CurrentLocationRequest] (Slice 3.1).
 *
 * Guarantees plugin `100` (Low) maps to [Priority.PRIORITY_LOW_POWER] (104), never
 * [Priority.PRIORITY_HIGH_ACCURACY] (100).
 */
object AndroidLocationRequestMapper {
  const val DISTANCE_TRACKING_BASE_INTERVAL_MS = 1000L

  fun toPriority(accuracy: DesiredAccuracy): Int =
    when (accuracy) {
      DesiredAccuracy.NAVIGATION -> Priority.PRIORITY_HIGH_ACCURACY
      DesiredAccuracy.HIGH -> Priority.PRIORITY_HIGH_ACCURACY
      // Not balanced power: that switches GPS off seconds after the start, and the Wi-Fi and cell fixes it falls back to
      // are far from the 10 m asked for, so on a road nearly all of them are rejected.
      DesiredAccuracy.MEDIUM -> Priority.PRIORITY_HIGH_ACCURACY
      DesiredAccuracy.LOW -> Priority.PRIORITY_LOW_POWER
      DesiredAccuracy.VERY_LOW -> Priority.PRIORITY_PASSIVE
      DesiredAccuracy.LOWEST -> Priority.PRIORITY_PASSIVE
    }

  fun buildLocationRequest(settings: MergedStreamSettings): LocationRequest {
    val priority = toPriority(settings.accuracy)
    val isDistanceBased = settings.distanceFilterMeters > 0.0
    val effectiveInterval =
      if (isDistanceBased) DISTANCE_TRACKING_BASE_INTERVAL_MS
      else settings.intervalMs.coerceAtLeast(1L)

    val builder =
      LocationRequest.Builder(priority, effectiveInterval)
        .setMinUpdateDistanceMeters(if (isDistanceBased) settings.distanceFilterMeters.toFloat() else 0f)

    if (settings.fastestIntervalMs > 0L) {
      builder.setMinUpdateIntervalMillis(minOf(settings.fastestIntervalMs, effectiveInterval))
    }
    if (settings.deferTimeMs > 0L) {
      builder.setMaxUpdateDelayMillis(settings.deferTimeMs)
    }
    return builder.build()
  }

  /** Fresh single-fix request with `maxUpdateAgeMillis = 0` per spec §4.1. */
  fun buildFreshCurrentLocationRequest(timeoutMs: Long): CurrentLocationRequest =
    CurrentLocationRequest.Builder()
      .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
      .setMaxUpdateAgeMillis(0L)
      .setDurationMillis(timeoutMs.coerceAtLeast(1000L))
      .build()

  fun toLocationFix(
    location: Location,
    receivedProtectedMs: Long,
    receivedWallMs: Long,
  ): LocationFix {
    val recordedWall = location.time
    val nanos = location.elapsedRealtimeNanos
    val recordedProtected =
      if (nanos > 0L) nanos / 1_000_000L
      else FixTiming.recordedProtectedMs(receivedProtectedMs, receivedWallMs, recordedWall)
    val isMock =
      if (Build.VERSION.SDK_INT >= 31) location.isMock
      else @Suppress("DEPRECATION") location.isFromMockProvider
    val speedAcc =
      if (Build.VERSION.SDK_INT >= 26 && location.hasSpeedAccuracy()) location.speedAccuracyMetersPerSecond.toDouble()
      else null
    val altAcc =
      if (Build.VERSION.SDK_INT >= 26 && location.hasVerticalAccuracy()) location.verticalAccuracyMeters.toDouble()
      else null
    val headingAcc =
      if (Build.VERSION.SDK_INT >= 26 && location.hasBearingAccuracy()) location.bearingAccuracyDegrees.toDouble()
      else null

    return LocationFix(
      latitude = location.latitude,
      longitude = location.longitude,
      accuracy = if (location.hasAccuracy()) location.accuracy.toDouble() else -1.0,
      altitude = if (location.hasAltitude()) location.altitude else null,
      altitudeAccuracy = altAcc,
      speed = if (location.hasSpeed()) location.speed.toDouble() else null,
      speedAccuracy = speedAcc,
      heading = if (location.hasBearing()) location.bearing.toDouble() else null,
      headingAccuracy = headingAcc,
      timestampMs = recordedWall,
      elapsedRealtimeMs = recordedProtected,
      isMock = isMock,
    )
  }
}

/**
 * Fused Location Provider adapter for [LocationHub] (Slice 3.1).
 * Processes every location in [LocationResult.locations] in order (never just `lastLocation`)
 * and supports fresh single-fix requests with `maxUpdateAgeMillis = 0`.
 *
 * The stream is delivered as broadcasts to [TrackingLocationReceiver], never to a callback: some phones (Samsung) freeze
 * the app with the screen off even while its foreground service runs. A callback then waits until the app is thawed by
 * something else, minutes later; a broadcast thaws it. The request also outlives the process.
 *
 * With [duringBroadcast] it is a callback after all: for fixes a receiver waits for while it holds its own broadcast. The
 * app is awake then, and the system hands a process one broadcast at a time, so a broadcast fix would only come afterwards.
 */
class AndroidLocationProvider(
  private val context: Context,
  private val fusedClient: FusedLocationProviderClient = LocationServices.getFusedLocationProviderClient(context),
  private val clock: ProtectedClock = MonotonicClock(),
  private val duringBroadcast: Boolean = false,
) : LocationProviderPort {
  @Volatile var hub: LocationHub? = null

  private val callback =
    object : LocationCallback() {
      override fun onLocationResult(result: LocationResult) {
        handleLocationResult(result)
      }
    }

  internal fun handleLocationResult(result: LocationResult) {
    val receivedProtected = clock.nowMs()
    val receivedWall = System.currentTimeMillis()
    val fixes =
      result.locations.mapNotNull { loc ->
        loc?.let { AndroidLocationRequestMapper.toLocationFix(it, receivedProtected, receivedWall) }
      }
    if (fixes.isNotEmpty()) {
      hub?.deliverLocations(fixes)
    }
  }

  override val hasForegroundPermission: Boolean
    get() =
      granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
        granted(Manifest.permission.ACCESS_COARSE_LOCATION)

  override val isApproximateOnly: Boolean
    get() =
      !granted(Manifest.permission.ACCESS_FINE_LOCATION) &&
        granted(Manifest.permission.ACCESS_COARSE_LOCATION)

  private fun granted(permission: String): Boolean =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

  @SuppressLint("MissingPermission")
  override fun startOrUpdateStream(settings: MergedStreamSettings) {
    if (!hasForegroundPermission) {
      hub?.deliverError(LocationErrorCode.PERMISSION_DENIED)
      return
    }
    val request = AndroidLocationRequestMapper.buildLocationRequest(settings)
    val started =
      if (duringBroadcast) fusedClient.requestLocationUpdates(request, callback, Looper.getMainLooper())
      else fusedClient.requestLocationUpdates(request, TrackingIntents.trackingLocation(context))
    started.addOnFailureListener {
      hub?.deliverError(LocationErrorCode.LOCATION_UNKNOWN)
    }
  }

  override fun stopStream() {
    if (duringBroadcast) fusedClient.removeLocationUpdates(callback)
    else fusedClient.removeLocationUpdates(TrackingIntents.trackingLocation(context))
  }

  /** Requests a single fresh fix (`maxUpdateAgeMillis = 0`) for transition / single-fix use. */
  @SuppressLint("MissingPermission")
  fun requestFreshSingleFix(
    timeoutMs: Long,
    onResult: (LocationFix) -> Unit,
    onError: (LocationErrorCode) -> Unit,
  ): CancellationTokenSource {
    val cts = CancellationTokenSource()
    if (!hasForegroundPermission) {
      onError(LocationErrorCode.PERMISSION_DENIED)
      return cts
    }
    val req = AndroidLocationRequestMapper.buildFreshCurrentLocationRequest(timeoutMs)
    fusedClient.getCurrentLocation(req, cts.token)
      .addOnSuccessListener { location ->
        if (location == null) {
          onError(LocationErrorCode.TIMEOUT)
        } else {
          val fix =
            AndroidLocationRequestMapper.toLocationFix(
              location,
              receivedProtectedMs = clock.nowMs(),
              receivedWallMs = System.currentTimeMillis(),
            )
          onResult(fix)
        }
      }
      .addOnFailureListener {
        onError(LocationErrorCode.LOCATION_UNKNOWN)
      }
    return cts
  }
}
