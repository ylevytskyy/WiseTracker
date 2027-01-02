package test.invalid.wisetracker

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import wisetracker.core.AppVisibility
import wisetracker.core.DepartureSensorPort

/** The step counter and the significant-motion sensor. The step counter needs the ACTIVITY_RECOGNITION permission. */
class AndroidDepartureSensors(
  private val context: Context,
  private val visibility: AppVisibility,
) : DepartureSensorPort {
  private val manager = context.getSystemService(SensorManager::class.java)
  private val stepCounter: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
  private val significantMotion: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
  private val wakeLock =
    context.getSystemService(PowerManager::class.java)
      .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wisetracker:departure")
      .apply { setReferenceCounted(false) }
  private val handler by lazy { Handler(HandlerThread("wisetracker-sensors").apply { start() }.looper) }

  private var awakeUntilMs = 0L
  private var stepsOn = false
  private var motionOn = false
  @Volatile private var onSteps: ((Long, Long) -> Unit)? = null
  @Volatile private var onMotion: (() -> Unit)? = null

  private var stepListener = newStepListener()

  private fun newStepListener() =
    object : SensorEventListener {
      override fun onSensorChanged(event: SensorEvent) {
        onSteps?.invoke(event.values[0].toLong(), event.timestamp / 1_000_000)
      }

      override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

  /** One shot: the sensor switches itself off after each event, so it is asked for again. */
  private val motionListener =
    object : TriggerEventListener() {
      override fun onTrigger(event: TriggerEvent) {
        synchronized(this@AndroidDepartureSensors) {
          holdAwake(HANDOVER_MS)
          if (motionOn) motionOn = manager?.requestTriggerSensor(this, significantMotion) == true
        }
        // Triggers arrive on the main thread; the engine's lock must not be waited for there.
        handler.post { onMotion?.invoke() }
      }
    }

  @Synchronized
  override fun start(onSteps: (Long, Long) -> Unit, onSignificantMotion: () -> Unit): Boolean {
    this.onSteps = onSteps
    onMotion = onSignificantMotion
    val sensors = manager ?: return false
    if (!stepsOn && stepCounter != null) {
      stepsOn = sensors.registerListener(stepListener, stepCounter, SensorManager.SENSOR_DELAY_NORMAL, BATCH_US, handler)
    }
    if (!motionOn && significantMotion != null) motionOn = sensors.requestTriggerSensor(motionListener, significantMotion)
    return stepsOn
  }

  /**
   * From the background a location service needs location access all the time, and on Android 12 and later also the
   * exemption from battery limits.
   */
  override val canStartTrip: Boolean
    get() =
      visibility.isVisible ||
        (context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED &&
          (Build.VERSION.SDK_INT < 31 || BatteryExemption.isGranted(context)))

  @Synchronized
  override fun poll(awakeMs: Long) {
    holdAwake(awakeMs)
    if (stepsOn) {
      // A new registration reports the current total at once, if the system lets this app have sensor events at all. The
      // old one goes last: a counter nobody listens to stops counting.
      val previous = stepListener
      stepListener = newStepListener()
      stepsOn =
        manager?.registerListener(stepListener, stepCounter, SensorManager.SENSOR_DELAY_NORMAL, BATCH_US, handler) == true
      manager?.flush(stepListener)
      manager?.unregisterListener(previous)
    }
    if (motionOn) {
      // The system drops the event of an app it holds idle but still uses up the one-shot request.
      manager?.cancelTriggerSensor(motionListener, significantMotion)
      motionOn = manager?.requestTriggerSensor(motionListener, significantMotion) == true
    }
  }

  @Synchronized
  override fun stop() {
    onSteps = null
    onMotion = null
    if (stepsOn) manager?.unregisterListener(stepListener)
    if (motionOn) manager?.cancelTriggerSensor(motionListener, significantMotion)
    stepsOn = false
    motionOn = false
  }

  /** Acquiring again replaces the time limit, so a shorter hold must not cut a longer one. */
  private fun holdAwake(ms: Long) {
    val until = SystemClock.elapsedRealtime() + ms
    if (wakeLock.isHeld && until <= awakeUntilMs) return
    awakeUntilMs = until
    try {
      wakeLock.acquire(ms)
    } catch (_: SecurityException) {
      // Without the WAKE_LOCK permission the event is still handled, only possibly later.
    }
  }

  private companion object {
    const val BATCH_US = 10_000_000
    const val HANDOVER_MS = 3_000L
  }
}
