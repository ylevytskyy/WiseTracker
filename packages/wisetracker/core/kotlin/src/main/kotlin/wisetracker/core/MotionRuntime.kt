package wisetracker.core

import java.util.concurrent.CompletableFuture

/**
 * The slice of [TrackingRuntimeCore] the platform effect executors use. An interface so the Android
 * executor can be tested on the JVM against a fake that answers synchronously.
 */
interface MotionRuntime {
  var onMotionEffects: ((List<MotionEffect>, MotionState, NormalizedConfig) -> Unit)?
  var onElasticityChanged: ((Double) -> Unit)?
  var onConfigCommitted: ((ConfigCommitResult, NormalizedConfig) -> Unit)?

  val currentMotionState: MotionState
  val currentConfig: NormalizedConfig

  /** Why this process woke for the input being reduced; set only while that input is reduced. */
  val currentWakeSource: LaunchSource?

  fun submitMotionInput(input: MotionInput, wakeSource: LaunchSource? = null): CompletableFuture<MotionReduction>

  fun processTrackingFix(raw: LocationFix): CompletableFuture<LocationFilterDecision>

  fun activeDistanceFilterMeters(): Double

  fun emitEvent(name: String, payload: Any?, watchId: String? = null)

  fun stop(): CompletableFuture<RuntimeState>
}
