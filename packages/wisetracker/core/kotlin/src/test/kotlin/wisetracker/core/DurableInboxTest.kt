package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DurableInboxTest {
  private class FakeInboxStore : InboxStore {
    val items = mutableListOf<InboxEntry>()
    override fun append(entry: InboxEntry) { items.add(entry) }
    override fun delete(id: String) { items.removeAll { it.id == id } }
    override fun all(): List<InboxEntry> = items.toList()
  }

  private class FakeDiag : DiagSink {
    val lines = mutableListOf<String>()
    override fun log(line: String) { lines.add(line) }
  }

  private fun entry(id: String, at: Long, kind: InboxKind = InboxKind.WORKER) = InboxEntry(id, kind, at)

  private val store = FakeInboxStore()
  private val diag = FakeDiag()
  private val inbox = DurableInbox(store, diag)

  @Test
  fun anAppendedEntryIsWrittenToTheStoreBeforeAnythingElseHappens() {
    inbox.append(entry("a", 10))
    assertEquals(listOf("a"), store.items.map { it.id })
    assertEquals(listOf("a"), inbox.pending().map { it.id })
  }

  @Test
  fun replayHandlesLeftoverEntriesInReceiveOrderAndDeletesEachOne() {
    store.items.addAll(listOf(entry("late", 30), entry("early", 10), entry("middle", 20)))
    val handled = mutableListOf<String>()

    inbox.replay { handled.add(it.id) }

    assertEquals(listOf("early", "middle", "late"), handled)
    assertTrue(store.items.isEmpty())
    val again = mutableListOf<String>()
    inbox.replay { again.add(it.id) }
    assertTrue(again.isEmpty())
  }

  @Test
  fun entriesReceivedAtTheSameTimeReplayInTheOrderTheyWereWritten() {
    inbox.append(entry("first", 10))
    inbox.append(entry("second", 10))
    val handled = mutableListOf<String>()
    inbox.replay { handled.add(it.id) }
    assertEquals(listOf("first", "second"), handled)
  }

  @Test
  fun anEntryWhoseHandlerFailsStaysInTheInboxForTheNextReplayAndTheOthersStillRun() {
    store.items.addAll(listOf(entry("bad", 10), entry("good", 20)))
    val handled = mutableListOf<String>()

    inbox.replay {
      if (it.id == "bad") error("boom")
      handled.add(it.id)
    }

    assertEquals(listOf("good"), handled)
    assertEquals(listOf("bad"), store.items.map { it.id })
  }

  @Test
  fun completeDeletesTheEntry() {
    inbox.append(entry("a", 10))
    inbox.complete("a")
    assertTrue(store.items.isEmpty())
  }

  @Test
  fun theInboxKeepsAtMost64EntriesDroppingTheOldestAndLoggingIt() {
    for (i in 1..65) inbox.append(entry("e$i", i.toLong()))

    assertEquals(64, store.items.size)
    assertEquals("e2", inbox.pending().first().id)
    assertEquals("e65", inbox.pending().last().id)
    assertEquals(listOf("event=inboxDrop dropped=1 max=64"), diag.lines)
  }

  @Test
  fun anInboxEntryHasNoFieldThatCouldHoldACoordinate() {
    val names = InboxEntry::class.java.declaredFields.map { it.name.lowercase() }
    val forbidden = Regex("lat|lon|coord|location|accuracy|altitude|position|anchor")
    assertTrue(names.none { forbidden.containsMatchIn(it) }, "fields: $names")
    val alarmNames = SavedAlarm::class.java.declaredFields.map { it.name.lowercase() }
    assertEquals(setOf("kind", "token", "deadlineelapsedms", "bootid"), alarmNames.toSet())
  }

  // --- InboxEntry -> MotionInput -------------------------------------------------------------

  @Test
  fun enteringEachTrackedActivityBecomesAnActivityUpdateStampedWithTheReceiveTime() {
    for (type in listOf(
      MotionActivityType.IN_VEHICLE, MotionActivityType.ON_BICYCLE, MotionActivityType.ON_FOOT,
      MotionActivityType.RUNNING, MotionActivityType.WALKING, MotionActivityType.STILL,
    )) {
      val e = InboxEntry("a", InboxKind.ACTIVITY_TRANSITION, 1234, activityType = type, activityEnter = true)
      assertEquals(
        MotionInput.ActivityUpdate(MotionActivity(type, 100, 1234)),
        InboxMapping.toMotionInput(e, null),
        "type $type",
      )
    }
  }

  @Test
  fun exitingStillBecomesAnUnknownActivityBecauseNothingNewIsKnown() {
    val e = InboxEntry("a", InboxKind.ACTIVITY_TRANSITION, 50, activityType = MotionActivityType.STILL, activityEnter = false)
    assertEquals(
      MotionInput.ActivityUpdate(MotionActivity(MotionActivityType.UNKNOWN, 100, 50)),
      InboxMapping.toMotionInput(e, null),
    )
  }

  @Test
  fun exitingAnyOtherActivityProducesNoInput() {
    val e = InboxEntry("a", InboxKind.ACTIVITY_TRANSITION, 50, activityType = MotionActivityType.WALKING, activityEnter = false)
    assertNull(InboxMapping.toMotionInput(e, null))
  }

  @Test
  fun aGeofenceExitReplayedFromTheInboxCarriesNoLocation() {
    val e = InboxEntry("g", InboxKind.GEOFENCE_EXIT, 5, regionId = StationaryRegionId.make(7))
    assertEquals(
      MotionInput.StationaryExit(location = null, isCurrentRegion = true),
      InboxMapping.toMotionInput(e, activeStationaryRegionId = StationaryRegionId.make(7)),
    )
  }

  @Test
  fun aLiveGeofenceExitKeepsItsTriggeringLocationInMemory() {
    val live = MotionAnchor(1.0, 2.0, 5.0)
    val e = InboxEntry("g", InboxKind.GEOFENCE_EXIT, 5, regionId = StationaryRegionId.make(7))
    assertEquals(
      MotionInput.StationaryExit(location = live, isCurrentRegion = true),
      InboxMapping.toMotionInput(e, StationaryRegionId.make(7), liveLocation = live),
    )
  }

  @Test
  fun aGeofenceExitIsCurrentWhenNoRegionIsActiveYetButNotWhenAnotherOneIs() {
    val e = InboxEntry("g", InboxKind.GEOFENCE_EXIT, 5, regionId = StationaryRegionId.make(7))
    assertEquals(true, (InboxMapping.toMotionInput(e, null) as MotionInput.StationaryExit).isCurrentRegion)
    assertEquals(
      false,
      (InboxMapping.toMotionInput(e, StationaryRegionId.make(9)) as MotionInput.StationaryExit).isCurrentRegion,
    )
  }

  @Test
  fun aGeofenceExitOfARegionThisLibraryDoesNotOwnProducesNoInput() {
    val e = InboxEntry("g", InboxKind.GEOFENCE_EXIT, 5, regionId = "somebody.else.7")
    assertNull(InboxMapping.toMotionInput(e, null))
  }

  @Test
  fun anAlarmBecomesTheMatchingFiredInputWithItsSavedToken() {
    fun alarm(kind: AlarmKind) = InboxEntry("a", InboxKind.ALARM, 5, alarmKind = kind, token = 42)
    assertEquals(MotionInput.StopTimeoutFired(42), InboxMapping.toMotionInput(alarm(AlarmKind.STOP_TIMEOUT), null))
    assertEquals(
      MotionInput.MotionTriggerDelayFired(42),
      InboxMapping.toMotionInput(alarm(AlarmKind.MOTION_TRIGGER_DELAY), null),
    )
    assertEquals(MotionInput.ElapsedLimitFired(42), InboxMapping.toMotionInput(alarm(AlarmKind.ELAPSED_LIMIT), null))
  }

  @Test
  fun heartbeatBootPackageReplacedAndWorkerEntriesProduceNoMotionInput() {
    assertNull(InboxMapping.toMotionInput(InboxEntry("a", InboxKind.ALARM, 5, alarmKind = AlarmKind.HEARTBEAT, token = 1), null))
    assertNull(InboxMapping.toMotionInput(InboxEntry("a", InboxKind.ALARM, 5, alarmKind = AlarmKind.MOVING_WATCHDOG, token = 1), null))
    for (kind in listOf(InboxKind.BOOT, InboxKind.PACKAGE_REPLACED, InboxKind.WORKER)) {
      assertNull(InboxMapping.toMotionInput(InboxEntry("a", kind, 5), null), "kind $kind")
    }
  }

  // --- launch source -----------------------------------------------------------------------------

  @Test
  fun everyEntryKindCarriesItsLaunchSource() {
    fun source(kind: InboxKind, exact: Boolean = true) = InboxMapping.launchSource(InboxEntry("a", kind, 1), exact)
    assertEquals(LaunchSource.ACTIVITY_TRANSITION, source(InboxKind.ACTIVITY_TRANSITION))
    assertEquals(LaunchSource.GEOFENCE, source(InboxKind.GEOFENCE_EXIT))
    assertEquals(LaunchSource.BOOT, source(InboxKind.BOOT))
    assertEquals(LaunchSource.PACKAGE_REPLACED, source(InboxKind.PACKAGE_REPLACED))
    assertEquals(LaunchSource.WORKER, source(InboxKind.WORKER))
    assertEquals(LaunchSource.EXACT_ALARM, source(InboxKind.ALARM, exact = true))
    assertEquals(LaunchSource.INEXACT_ALARM, source(InboxKind.ALARM, exact = false))
  }
}
