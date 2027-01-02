package wisetracker.core

import java.util.concurrent.CompletableFuture

class FakeMotionRuntime : MotionRuntime {
  override var onMotionEffects: ((List<MotionEffect>, MotionState, NormalizedConfig) -> Unit)? = null
  override var onElasticityChanged: ((Double) -> Unit)? = null
  override var onConfigCommitted: ((ConfigCommitResult, NormalizedConfig) -> Unit)? = null
  override var currentMotionState: MotionState = MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7)
  override var currentConfig: NormalizedConfig = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)
  override var currentWakeSource: LaunchSource? = null

  val inputs = mutableListOf<Pair<MotionInput, LaunchSource?>>()
  val events = mutableListOf<Pair<String, Any?>>()
  val fixes = mutableListOf<LocationFix>()
  var decision: LocationFilterDecision = LocationFilterDecision.Ignore("fake")
  var activeDistance = 10.0
  var stopCalls = 0

  val submitted: List<MotionInput> get() = inputs.map { it.first }

  override fun submitMotionInput(input: MotionInput, wakeSource: LaunchSource?): CompletableFuture<MotionReduction> {
    inputs.add(input to wakeSource)
    return CompletableFuture.completedFuture(MotionReduction(currentMotionState, emptyList()))
  }

  override fun processTrackingFix(raw: LocationFix): CompletableFuture<LocationFilterDecision> {
    fixes.add(raw)
    return CompletableFuture.completedFuture(decision)
  }

  override fun activeDistanceFilterMeters(): Double = activeDistance

  override fun emitEvent(name: String, payload: Any?, watchId: String?) {
    events.add(name to payload)
  }

  override fun stop(): CompletableFuture<RuntimeState> {
    stopCalls += 1
    return CompletableFuture.completedFuture(RuntimeState(normalizedConfig = currentConfig))
  }
}

class FakeActivityRecognition : ActivityRecognitionPort {
  override var hasPermission = true
  var registerResult = true
  var registers = 0
  var unregisters = 0

  /** When set, the OS answers only after this latch opens (a Play services Task still in flight). */
  var answerGate: java.util.concurrent.CountDownLatch? = null

  override fun register(callback: (Boolean) -> Unit) {
    registers += 1
    val gate = answerGate
    if (gate == null) {
      callback(registerResult)
    } else {
      Thread {
        gate.await(10, java.util.concurrent.TimeUnit.SECONDS)
        callback(registerResult)
      }.start()
    }
  }

  override fun unregister() {
    unregisters += 1
  }
}

class FakeGeofence : StationaryGeofencePort {
  data class Arm(val id: String, val anchor: MotionAnchor, val radius: Double, val callback: (Boolean) -> Unit)

  /** Answers every arm at once with this result; null leaves the callback for the test to call. */
  var autoResult: Boolean? = null
  val arms = mutableListOf<Arm>()
  val removed = mutableListOf<String>()
  var removeAllOwned = 0

  override fun arm(id: String, anchor: MotionAnchor, radiusMeters: Double, callback: (Boolean) -> Unit) {
    arms.add(Arm(id, anchor, radiusMeters, callback))
    autoResult?.let { callback(it) }
  }

  override fun remove(id: String) {
    removed.add(id)
  }

  override fun removeAllOwned() {
    removeAllOwned += 1
  }
}

class FakeAlarmPort : AlarmPort {
  data class Scheduled(val kind: AlarmKind, val token: Long, val at: Long)

  override var canScheduleExact = true
  val scheduled = mutableListOf<Scheduled>()
  val cancelled = mutableListOf<AlarmKind>()

  override fun schedule(kind: AlarmKind, token: Long, triggerAtElapsedMs: Long) {
    scheduled.add(Scheduled(kind, token, triggerAtElapsedMs))
  }

  override fun cancel(kind: AlarmKind) {
    cancelled.add(kind)
  }

  fun last(kind: AlarmKind): Scheduled? = scheduled.lastOrNull { it.kind == kind }
}

class FakeAlarmStore : AlarmStore {
  val items = linkedMapOf<AlarmKind, SavedAlarm>()

  override fun save(alarm: SavedAlarm) {
    items[alarm.kind] = alarm
  }

  override fun delete(kind: AlarmKind) {
    items.remove(kind)
  }

  override fun all(): List<SavedAlarm> = items.values.toList()
}

class FakeWatchdogWork : StationaryWatchdogPort {
  var enqueues = 0
  var cancels = 0

  override fun enqueue() {
    enqueues += 1
  }

  override fun cancel() {
    cancels += 1
  }
}

class FakeSlcPort : SlcPort {
  var starts = 0
  var stops = 0

  override fun start() {
    starts += 1
  }

  override fun stop() {
    stops += 1
  }
}

class FakeDepartureSensors : DepartureSensorPort {
  var onSteps: ((Long, Long) -> Unit)? = null
  var onMotion: (() -> Unit)? = null
  var counts = true

  /** False: registered, but the system delivers nothing. */
  var answers = true
  var lastTotal = 1_000L
  var polls = 0
  val awake = mutableListOf<Long>()
  override var canStartTrip = true

  val running get() = onSteps != null

  override fun start(onSteps: (Long, Long) -> Unit, onSignificantMotion: () -> Unit): Boolean {
    this.onSteps = onSteps
    onMotion = onSignificantMotion
    return counts
  }

  override fun poll(awakeMs: Long) {
    awake += awakeMs
    polls += 1
    if (answers && counts) onSteps?.invoke(lastTotal, 0)
  }

  override fun stop() {
    onSteps = null
    onMotion = null
  }
}

/** Everything the Android executor needs, faked, with the real [FgsLaunchGate] behind [GateHarness]. */
class ExecutorHarness(
  config: NormalizedConfig? = null,
  geofenceAckTimeoutMs: Long = 0L,
  val departure: FakeDepartureSensors? = null,
) {
  val runtime = FakeMotionRuntime()
  val provider = FakeLocationProvider()
  val hub = LocationHub(provider)
  val ar = FakeActivityRecognition()
  val geofence = FakeGeofence()
  val alarms = FakeAlarmPort()
  val alarmStore = FakeAlarmStore()
  val work = FakeWatchdogWork()
  val slc = FakeSlcPort()
  val gateHarness = GateHarness()
  val clock = FakeProtectedClock(1_000_000L)
  val timers = FakeTimerScheduler()
  val diag = RecordingDiag()
  var bootId = "boot-1"

  init {
    if (config != null) runtime.currentConfig = config
  }

  val executor =
    AndroidMotionEffectExecutor(
      runtime = runtime,
      locationHub = hub,
      activityRecognition = ar,
      geofence = geofence,
      alarms = alarms,
      alarmStore = alarmStore,
      watchdogWork = work,
      slc = slc,
      gate = gateHarness.gate,
      visibility = gateHarness.visibility,
      clock = clock,
      bootIdProvider = { bootId },
      timerScheduler = timers,
      diag = diag,
      geofenceAckTimeoutMs = geofenceAckTimeoutMs,
      departure = departure,
      wallClockMs = { 1_700_000_000_000L + clock.currentMs },
    )

  var state: MotionState
    get() = runtime.currentMotionState
    set(value) {
      runtime.currentMotionState = value
    }

  fun exec(vararg effects: MotionEffect, state: MotionState = runtime.currentMotionState) {
    executor.execute(effects.toList(), state, runtime.currentConfig)
  }

  fun fix(accuracy: Double = 5.0, elapsedMs: Long = 1_000L, lat: Double = 10.0, lon: Double = 20.0) =
    LocationFix(
      latitude = lat,
      longitude = lon,
      accuracy = accuracy,
      timestampMs = 1_700_000_000_000L + elapsedMs,
      elapsedRealtimeMs = elapsedMs,
    )

  fun timer(delayMs: Long) = timers.scheduled.first { it.delayMs == delayMs }

  companion object {
    fun config(vararg groups: Pair<String, Map<String, Any?>>): NormalizedConfig =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming = mapOf(*groups),
        reset = false,
        platform = ConfigPlatform.ANDROID,
      ).current
  }
}
