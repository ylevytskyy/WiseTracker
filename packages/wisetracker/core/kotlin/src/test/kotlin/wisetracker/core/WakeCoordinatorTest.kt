package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Slice 7.2 review fixes: one process-wide restore, one handler per entry, nothing lost on a failed barrier. */
class WakeCoordinatorTest {
  private class MemoryInboxStore : InboxStore {
    val items = linkedMapOf<String, InboxEntry>()

    override fun append(entry: InboxEntry) {
      items[entry.id] = entry
    }

    override fun delete(id: String) {
      items.remove(id)
    }

    override fun all(): List<InboxEntry> = items.values.toList()
  }

  private class FakeHost : WakeHost {
    var ready = true
    override var configUnreadable = false
    override var appVisible = false
    var barrierCompletes = true
    var onExecutorReady: (() -> Unit)? = null

    val restores = mutableListOf<EntryReason>()
    val policies = mutableListOf<Pair<RestoreEntry, Boolean>>()
    val handled = mutableListOf<Pair<String, MotionAnchor?>>()

    override fun executorReady(): Boolean {
      onExecutorReady?.invoke()
      return ready
    }

    override fun restoreRuntime(reason: EntryReason) {
      restores.add(reason)
    }

    override fun applyRestorePolicy(entry: RestoreEntry, startedInBackground: Boolean) {
      policies.add(entry to startedInBackground)
    }

    override fun handle(entry: InboxEntry, liveLocation: MotionAnchor?) {
      handled.add(entry.id to liveLocation)
    }

    override fun awaitQueue(): Boolean = barrierCompletes
  }

  private val store = MemoryInboxStore()
  private val host = FakeHost()
  private val coordinator = WakeCoordinator(DurableInbox(store), host)
  private val place = MotionAnchor(10.0, 20.0, 5.0, timestampMs = 1, elapsedRealtimeMs = 1)

  private fun entry(id: String, kind: InboxKind = InboxKind.WORKER, at: Long = 1) = InboxEntry(id, kind, receivedAtMs = at)

  private fun wake(
    vararg entries: InboxEntry,
    restoreEntry: RestoreEntry = RestoreEntry.WAKE,
    live: MotionAnchor? = null,
  ) = coordinator.process(entries.toList(), live, restoreEntry, EntryReason.ACTIVITY)

  // --- Decision 11: background start is a property of the process's first restore ---------------------------

  @Test
  fun aLateBootBroadcastInAProcessTheUserLaunchedNeverCountsAsABackgroundStart() {
    host.appVisible = true
    coordinator.afterRestore(RestoreEntry.APP_LAUNCH)
    host.appVisible = false // the user left the app; tracking keeps running

    wake(entry("boot", InboxKind.BOOT), restoreEntry = RestoreEntry.BOOT)

    assertEquals(listOf(RestoreEntry.APP_LAUNCH to false, RestoreEntry.BOOT to false), host.policies)
  }

  @Test
  fun aWorkerWakeThatRestoredFirstIsTheOnlyBackgroundStartAndALaterBootIsNot() {
    wake(entry("work"))
    wake(entry("boot", InboxKind.BOOT, at = 2), restoreEntry = RestoreEntry.BOOT)

    assertEquals(listOf(RestoreEntry.WAKE to true, RestoreEntry.BOOT to false), host.policies)
  }

  @Test
  fun aLaterWakeInAnAlreadyRestoredProcessRunsNoPolicyAtAll() {
    wake(entry("a"))
    wake(entry("b", at = 2))

    assertEquals(listOf(RestoreEntry.WAKE to true), host.policies)
  }

  @Test
  fun aLaterPackageReplacedBroadcastNeverCountsAsABackgroundStart() {
    wake(entry("a"))
    wake(entry("pkg", InboxKind.PACKAGE_REPLACED, at = 2), restoreEntry = RestoreEntry.PACKAGE_REPLACED)

    assertEquals(false, host.policies.last().second)
  }

  @Test
  fun anAppLaunchAfterABackgroundWakeIsVisibleByDefinition() {
    wake(entry("a"))
    coordinator.afterRestore(RestoreEntry.APP_LAUNCH)

    assertEquals(listOf(RestoreEntry.WAKE to true, RestoreEntry.APP_LAUNCH to false), host.policies)
  }

  @Test
  fun aVisibleAppAtTheFirstWakeIsNotABackgroundStart() {
    host.appVisible = true
    wake(entry("a"))

    assertEquals(listOf(RestoreEntry.WAKE to false), host.policies)
  }

  @Test
  fun aServiceRestartAsTheFirstRestoreRunsThePolicyAsABackgroundStart() {
    coordinator.afterServiceRestart()

    assertEquals(listOf(RestoreEntry.SERVICE_RESTART to true), host.policies)
  }

  @Test
  fun aServiceRestartAfterTheProcessRestoredReplaysLeftoversWithoutRunningThePolicyAgain() {
    wake(entry("a"))
    store.append(entry("left", at = 5))
    coordinator.afterServiceRestart()

    assertEquals(listOf(RestoreEntry.WAKE to true), host.policies)
    assertEquals(listOf("a", "left"), host.handled.map { it.first })
  }

  @Test
  fun aWakeThatRestoredFirstSpendsTheBackgroundStartSoALaterServiceRestartIsNotOne() {
    wake(entry("a"))
    coordinator.afterServiceRestart()

    assertEquals(listOf(RestoreEntry.WAKE to true), host.policies)
  }

  // --- Unreadable config: nothing is processed, everything stays saved ------------------------------------------

  @Test
  fun anUnreadableConfigKeepsEveryEntryInTheInboxAndHandlesNothing() {
    host.configUnreadable = true
    store.append(entry("left", at = 1))

    wake(entry("live", InboxKind.ALARM, at = 2))

    assertTrue(host.handled.isEmpty(), "handled ${host.handled}")
    assertEquals(listOf("left", "live"), store.items.keys.toList())
    assertTrue(host.policies.isEmpty())
  }

  @Test
  fun aWakeAfterTheConfigBecameReadableStillRunsThePolicyAsTheFirstRestoreAndReplaysTheEntries() {
    host.configUnreadable = true
    wake(entry("a"))
    host.configUnreadable = false

    wake(entry("b", at = 2))

    assertEquals(listOf(RestoreEntry.WAKE to true), host.policies)
    assertEquals(listOf("a", "b"), host.handled.map { it.first }.sorted())
    assertTrue(store.items.isEmpty())
  }

  // --- Each entry is handled exactly once -------------------------------------------------------------------------

  @Test
  fun aLiveGeofenceExitIsHandledOnceWithItsLiveLocationEvenWhenAnotherWakeReplaysInBetween() {
    val exit = entry("exit", InboxKind.GEOFENCE_EXIT)
    var interleaved = false
    host.onExecutorReady = {
      if (!interleaved) {
        interleaved = true
        // Another wake restores and replays between this wake's save and its own handling.
        coordinator.process(emptyList(), null, RestoreEntry.WAKE, EntryReason.ALARM)
      }
    }

    wake(exit, live = place)

    assertEquals(listOf<Pair<String, MotionAnchor?>>("exit" to place), host.handled)
    assertTrue(store.items.isEmpty())
  }

  @Test
  fun anEntryAWakeStillHoldsIsLeftAloneByReplayEvenWhenItsOwnBarrierFails() {
    host.barrierCompletes = false
    val first = entry("a")
    host.onExecutorReady = {
      host.onExecutorReady = null
      coordinator.process(emptyList(), null, RestoreEntry.WAKE, EntryReason.ALARM)
    }

    wake(first)

    assertEquals(listOf("a"), host.handled.map { it.first })
  }

  // --- A timed-out barrier keeps the entry for replay --------------------------------------------------------------

  @Test
  fun anEntryWhoseBarrierTimedOutStaysInTheInboxForReplay() {
    host.barrierCompletes = false

    wake(entry("a"))

    assertEquals(listOf("a"), store.items.keys.toList())
  }

  @Test
  fun aReplayedLeftoverWhoseBarrierTimedOutStaysInTheInbox() {
    store.append(entry("left"))
    host.barrierCompletes = false

    wake(entry("a", at = 2))

    assertEquals(setOf("left", "a"), store.items.keys)
  }

  @Test
  fun anEntryWhoseBarrierCompletedIsDeleted() {
    wake(entry("a"))

    assertTrue(store.items.isEmpty())
  }
}
