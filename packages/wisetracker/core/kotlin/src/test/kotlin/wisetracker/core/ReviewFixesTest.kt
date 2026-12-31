package wisetracker.core

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MainThreadGateTest {
  private val main = Executors.newSingleThreadExecutor { Thread(it, "fake-main") }
  private fun onMain() = Thread.currentThread().name == "fake-main"
  private val gate = MainThreadGate({ onMain() }, { main.execute(it) })

  @Test
  fun aCallFromAnotherThreadRunsOnTheMainThreadAndReturnsItsResult() {
    assertEquals("fake-main", gate.call { Thread.currentThread().name })
  }

  @Test
  fun aCallAlreadyOnTheMainThreadRunsInlineWithoutWaiting() {
    val name = main.submit<String> { gate.call { Thread.currentThread().name } }.get(2, TimeUnit.SECONDS)
    assertEquals("fake-main", name)
  }

  @Test
  fun anExceptionOnTheMainThreadReachesTheCaller() {
    assertFailsWith<IllegalStateException> { gate.call { throw IllegalStateException("x") } }
  }

  @Test
  fun assertOnPassesOnMainAndFailsElsewhere() {
    main.submit { gate.assertOn() }.get(2, TimeUnit.SECONDS)
    assertFailsWith<IllegalStateException> { gate.assertOn() }
  }
}

class FakeAlarm : LimitAlarm {
  val log = mutableListOf<String>()
  override fun set(atProtectedMs: Long) { log.add("set:$atProtectedMs") }
  override fun cancel() { log.add("cancel") }
}

class LimitAlarmSyncTest {
  private val alarm = FakeAlarm()
  private val sync = LimitAlarmSync(alarm)
  private fun rec(status: Status, deadline: Long = 5000) =
    JourneyRecord("j", "u", 1, 1, "development", AccessLevel.ALWAYS, status, null, null, false, 0, deadline, null, emptyList(), null)

  @Test
  fun anAlarmIsSetAtTheDeadlineOfALiveJourneyOnce() {
    sync.sync(rec(Status.ACTIVE))
    sync.sync(rec(Status.ACTIVE))
    sync.sync(rec(Status.PAUSED))
    assertEquals(listOf("set:5000"), alarm.log)
  }

  @Test
  fun aChangedDeadlineMovesTheAlarm() {
    sync.sync(rec(Status.ACTIVE, 5000))
    sync.sync(rec(Status.ACTIVE, 9000))
    assertEquals(listOf("set:5000", "set:9000"), alarm.log)
  }

  @Test
  fun theAlarmIsCancelledWhenTheJourneyEndsOrIsUndone() {
    sync.sync(rec(Status.ACTIVE))
    sync.sync(rec(Status.ENDED))
    sync.sync(null)
    assertEquals(listOf("set:5000", "cancel"), alarm.log)
  }

  @Test
  fun nothingIsCancelledWhenNothingWasSet() {
    sync.sync(null)
    sync.sync(rec(Status.STARTING))
    assertEquals(emptyList<String>(), alarm.log)
  }
}

class TrackingDeadlineTest {
  @Test
  fun theUpdateRequestLastsUntilTheDeadline() {
    assertEquals(60_000L, TrackingDeadline.requestDurationMs(deadlineMs = 160_000, nowMs = 100_000))
  }

  @Test
  fun aDeadlineAtOrBeforeNowRefusesTheRequest() {
    assertNull(TrackingDeadline.requestDurationMs(100_000, 100_000))
    assertNull(TrackingDeadline.requestDurationMs(90_000, 100_000))
  }
}

class ChangeGateTest {
  @Test
  fun aValueIsOfferedOnlyWhenItDiffersFromTheLastOne() {
    val g = ChangeGate<Status>()
    assertTrue(g.changed(Status.ACTIVE))
    assertFalse(g.changed(Status.ACTIVE))
    assertTrue(g.changed(Status.ENDING))
    g.reset()
    assertTrue(g.changed(Status.ENDING))
  }
}

class PostAndServiceSyncTest {
  @Test
  fun postReturnsAtOnceAndRunsTheBlockOnTheMainThreadLater() {
    val main = Executors.newSingleThreadExecutor { Thread(it, "fake-main") }
    val gate = MainThreadGate({ Thread.currentThread().name == "fake-main" }, { main.execute(it) })
    val release = java.util.concurrent.CountDownLatch(1)
    val ran = java.util.concurrent.atomic.AtomicReference<String>()
    main.execute { release.await() }
    gate.postAsync { ran.set(Thread.currentThread().name) }
    assertNull(ran.get())
    release.countDown()
    main.shutdown()
    main.awaitTermination(2, TimeUnit.SECONDS)
    assertEquals("fake-main", ran.get())
  }

  @Test
  fun aLiveJourneyKeepsARunningServiceNotificationUpToDate() {
    assertEquals(setOf(ServiceAction.POST_IF_CHANGED), ServiceSync.actions(wanted = true, serviceRunning = true))
    assertEquals(emptySet(), ServiceSync.actions(wanted = true, serviceRunning = false))
  }

  @Test
  fun anEndedJourneyAlwaysClearsItsNotificationAndStopsARunningService() {
    assertEquals(
      setOf(ServiceAction.STOP_SERVICE, ServiceAction.CANCEL_NOTIFICATION),
      ServiceSync.actions(wanted = false, serviceRunning = true)
    )
    // A stale notification can outlive the service (for example a paused one).
    assertEquals(setOf(ServiceAction.CANCEL_NOTIFICATION), ServiceSync.actions(wanted = false, serviceRunning = false))
  }

  @Test
  fun anEndedJourneyNeverStopsTheServiceOrCancelsItsNotificationWhileTheRuntimeWantsIt() {
    // The runtime keeps the service: the journey notification is replaced by the runtime one.
    assertEquals(
      setOf(ServiceAction.REPOST_RUNTIME_NOTIFICATION),
      ServiceSync.actions(wanted = false, serviceRunning = true, runtimeWants = true)
    )
    // Not running yet (a sticky restart is on its way): nothing to stop, nothing to cancel.
    assertEquals(emptySet(), ServiceSync.actions(wanted = false, serviceRunning = false, runtimeWants = true))
  }

  @Test
  fun aLiveJourneyKeepsItsOwnNotificationEvenWhenTheRuntimeAlsoWantsTheService() {
    assertEquals(
      setOf(ServiceAction.POST_IF_CHANGED),
      ServiceSync.actions(wanted = true, serviceRunning = true, runtimeWants = true)
    )
  }
}
