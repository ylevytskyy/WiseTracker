package test.invalid.wisetracker

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/** The system's exemption from battery limits. Without it some phones freeze the app while the screen is off. */
internal object BatteryExemption {
  fun isGranted(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

  /**
   * Opens the system's yes/no question. An app that does not declare REQUEST_IGNORE_BATTERY_OPTIMIZATIONS gets the
   * system's battery list instead, where the user finds the app themselves. Returns whether a screen was opened.
   */
  @SuppressLint("BatteryLife")
  fun ask(activity: Activity): Boolean {
    val declared =
      activity.packageManager.getPackageInfo(activity.packageName, PackageManager.GET_PERMISSIONS)
        .requestedPermissions.orEmpty().contains(Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
    val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    val question =
      Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}"))
    return (if (declared) listOf(question, list) else listOf(list)).any { intent ->
      try {
        activity.startActivity(intent)
        true
      } catch (_: Exception) {
        false
      }
    }
  }
}
