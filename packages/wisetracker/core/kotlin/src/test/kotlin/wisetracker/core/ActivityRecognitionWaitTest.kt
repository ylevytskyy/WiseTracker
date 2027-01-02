package wisetracker.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Review round 2: the effect path never waits for Play services; only reconcile does, outside the lock. */
class ActivityRecognitionWaitTest {
  private val anchor = MotionAnchor(10.0, 20.0, 5.0, timestampMs = 1, elapsedRealtimeMs = 1)
  private val stationary =
    MotionState(enabled = true, phase = MotionPhase.STATIONARY, transitionId = 7, stationaryAnchor = anchor)

  @Test
  fun executingStartMotionRecognitionReturnsWhileTheOsHasNotAnsweredYet() {
    val h = ExecutorHarness()
    h.ar.answerGate = CountDownLatch(1)
    val done = CompletableFuture.runAsync { h.exec(MotionEffect.StartMotionRecognition) }
    try {
      done.get(2, TimeUnit.SECONDS)
    } finally {
      h.ar.answerGate?.countDown()
    }
    assertEquals(1, h.ar.registers)
  }

  @Test
  fun aMainThreadCallerIsNotBlockedByTheExecutorLockWhileAnEffectWaitsForActivityRecognition() {
    val h = ExecutorHarness()
    h.ar.answerGate = CountDownLatch(1)
    val effect = CompletableFuture.runAsync { h.exec(MotionEffect.StartMotionRecognition) }
    val other = CompletableFuture.runAsync { h.executor.removeOwnedRegistrations() }
    try {
      other.get(2, TimeUnit.SECONDS)
    } finally {
      h.ar.answerGate?.countDown()
    }
    effect.get(2, TimeUnit.SECONDS)
  }

  @Test
  fun removingOwnedRegistrationsAlsoRemovesAStreamLeftByADeadProcess() {
    val h = ExecutorHarness()
    val before = h.provider.stopCount
    h.executor.removeOwnedRegistrations()
    assertEquals(before + 1, h.provider.stopCount)
  }

  @Test
  fun reconcileIsAcceptedWhenTheOsLaterConfirmsActivityRecognition() {
    val h = ExecutorHarness(geofenceAckTimeoutMs = 2_000)
    h.geofence.autoResult = true
    h.ar.answerGate = CountDownLatch(1)
    val result = CompletableFuture.supplyAsync { h.executor.reconcile(stationary, h.runtime.currentConfig) }
    Thread.sleep(100)
    assertFalse(result.isDone)
    h.ar.answerGate!!.countDown()
    assertTrue(result.get(3, TimeUnit.SECONDS))
  }

  @Test
  fun reconcileIsNotAcceptedWhenTheOsRefusesActivityRecognition() {
    val h = ExecutorHarness(geofenceAckTimeoutMs = 2_000)
    h.geofence.autoResult = true
    h.ar.registerResult = false
    assertFalse(h.executor.reconcile(stationary, h.runtime.currentConfig))
  }
}
