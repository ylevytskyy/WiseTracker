package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals

/** One test per row of Slice 7.2 Decision 11 (Phase 6 section 6.2 restore rules). */
class RestorePolicyTest {
  private class FakeActions(private val log: MutableList<String>, var accepts: Boolean = true) : RestoreActions {
    override fun stopTracking() { log.add("stop") }
    override fun removeOwnedRegistrations() { log.add("removeOwned") }
    override fun reconcile(): Boolean { log.add("reconcile"); return accepts }
  }

  private class FakeBootStore(private val log: MutableList<String>) : BootIdStore {
    var saved: String? = null
    override fun load(): String? = saved
    override fun save(bootId: String) { saved = bootId; log.add("save:$bootId") }
  }

  private fun applyDecision(
    d: RestoreDecision,
    enabled: Boolean = true,
    accepts: Boolean = true,
    current: String? = "6",
  ): List<String> {
    val log = mutableListOf<String>()
    RestorePolicy.apply(d, current, enabled, FakeActions(log, accepts), FakeBootStore(log))
    return log
  }

  private fun restoreLines(
    d: RestoreDecision,
    entry: RestoreEntry = RestoreEntry.APP_LAUNCH,
    background: Boolean = false,
    enabled: Boolean = true,
    accepts: Boolean = true,
  ): List<String> {
    val store = MemoryLogStore()
    val logger = installTestLogger(store, "Info")
    try {
      val log = mutableListOf<String>()
      RestorePolicy.apply(d, "6", enabled, FakeActions(log, accepts), FakeBootStore(log), entry, background)
      logger.flush()
      return store.lines
    } finally {
      uninstallTestLogger()
    }
  }

  @Test
  fun everyRestoreBranchLogsItsEntryBackgroundRebootedEnabledAndOutcome() {
    assertEquals(
      listOf("lifecycle restore entry=appLaunch background=false rebooted=false enabled=true outcome=reconciled"),
      restoreLines(RestoreDecision(RestoreAction.RECONCILE, false, true)),
    )
    assertEquals(
      listOf("lifecycle restore entry=boot background=true rebooted=true enabled=true outcome=stoppedAfterReboot"),
      restoreLines(RestoreDecision(RestoreAction.STOP_AND_CLEAN, true, true), RestoreEntry.BOOT, background = true),
    )
    assertEquals(
      listOf("lifecycle restore entry=wake background=true rebooted=false enabled=true outcome=stoppedBackgroundLaunch"),
      restoreLines(RestoreDecision(RestoreAction.STOP_AND_CLEAN, false, true), RestoreEntry.WAKE, background = true),
    )
    assertEquals(
      listOf("lifecycle restore entry=serviceRestart background=false rebooted=false enabled=false outcome=idle"),
      restoreLines(RestoreDecision(RestoreAction.CLEAN_LEFTOVERS, false, true), RestoreEntry.SERVICE_RESTART, enabled = false),
    )
    assertEquals(
      listOf("lifecycle restore entry=packageReplaced background=false rebooted=false enabled=true outcome=configUnreadable"),
      restoreLines(RestoreDecision(RestoreAction.NONE_UNREADABLE, false, false), RestoreEntry.PACKAGE_REPLACED),
    )
  }

  @Test
  fun aRefusedRegistrationIsLoggedAsARefusedReconcile() {
    assertEquals(
      listOf("lifecycle restore entry=appLaunch background=false rebooted=false enabled=true outcome=reconcileRefused"),
      restoreLines(RestoreDecision(RestoreAction.RECONCILE, false, true), accepts = false),
    )
  }

  @Test
  fun anUnreadableConfigRunsNothingAndSavesNothing() {
    assertEquals(emptyList(), applyDecision(RestoreDecision(RestoreAction.NONE_UNREADABLE, false, false)))
  }

  @Test
  fun stopAndCleanStopsTrackingThenRemovesOwnedRegistrationsThenSavesTheBootId() {
    assertEquals(
      listOf("stop", "removeOwned", "save:6"),
      applyDecision(RestoreDecision(RestoreAction.STOP_AND_CLEAN, true, true)),
    )
  }

  @Test
  fun stopAndCleanDoesNotStopTrackingThatIsAlreadyOff() {
    assertEquals(
      listOf("removeOwned", "save:6"),
      applyDecision(RestoreDecision(RestoreAction.STOP_AND_CLEAN, true, true), enabled = false),
    )
  }

  @Test
  fun reconcileSavesTheBootIdOnlyAfterTheRegistrationsWereAccepted() {
    assertEquals(
      listOf("reconcile", "save:6"),
      applyDecision(RestoreDecision(RestoreAction.RECONCILE, false, true)),
    )
  }

  @Test
  fun aRefusedRegistrationLeavesTheBootIdUnsavedSoTheNextRestoreTriesAgain() {
    assertEquals(
      listOf("reconcile"),
      applyDecision(RestoreDecision(RestoreAction.RECONCILE, false, true), accepts = false),
    )
  }

  @Test
  fun cleanLeftoversRemovesOwnedRegistrationsThenSavesTheBootId() {
    assertEquals(
      listOf("removeOwned", "save:6"),
      applyDecision(RestoreDecision(RestoreAction.CLEAN_LEFTOVERS, false, true), enabled = false),
    )
  }

  @Test
  fun anUnknownBootIdIsNeverSaved() {
    assertEquals(
      listOf("reconcile"),
      applyDecision(RestoreDecision(RestoreAction.RECONCILE, false, false), current = null),
    )
  }

  /** Defaults describe an ordinary visible launch on the same boot with tracking on. */
  private fun input(
    savedBootId: String? = "5",
    currentBootId: String? = "5",
    entry: RestoreEntry = RestoreEntry.APP_LAUNCH,
    startOnBoot: Boolean = false,
    stopOnTerminate: Boolean = true,
    startedInBackground: Boolean = false,
    wasForceStopped: Boolean = false,
    enabled: Boolean = true,
    configUnreadable: Boolean = false,
  ) =
    RestoreInput(
      savedBootId, currentBootId, entry, startOnBoot, stopOnTerminate, startedInBackground,
      wasForceStopped, enabled, configUnreadable,
    )

  @Test
  fun anUnreadableConfigChangesNothingAndDoesNotSaveTheBootId() {
    val d = RestorePolicy.decide(input(configUnreadable = true, savedBootId = "5", currentBootId = "6", startOnBoot = false))
    assertEquals(RestoreAction.NONE_UNREADABLE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(false, d.saveBootId, "saveBootId")
  }

  @Test
  fun aFirstRunWithNoSavedBootIdSavesItWithoutCountingAsAReboot() {
    val d = RestorePolicy.decide(input(savedBootId = null, startOnBoot = false))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aRebootWithoutStartOnBootStopsAndCleans() {
    val d = RestorePolicy.decide(input(currentBootId = "6", startOnBoot = false))
    assertEquals(RestoreAction.STOP_AND_CLEAN, d.action)
    assertEquals(true, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aRebootWithoutStartOnBootStopsAndCleansEvenWhenTrackingIsOffSoLeftoversGo() {
    val d = RestorePolicy.decide(input(currentBootId = "6", startOnBoot = false, enabled = false))
    assertEquals(RestoreAction.STOP_AND_CLEAN, d.action)
    assertEquals(true, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aRebootWithStartOnBootAndTrackingOnReconciles() {
    val d = RestorePolicy.decide(input(currentBootId = "6", startOnBoot = true))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(true, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aRebootWithStartOnBootAndTrackingOffCleansLeftovers() {
    val d = RestorePolicy.decide(input(currentBootId = "6", startOnBoot = true, enabled = false))
    assertEquals(RestoreAction.CLEAN_LEFTOVERS, d.action)
    assertEquals(true, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aBackgroundStartWithStopOnTerminateAndNoRebootStopsAndCleans() {
    val d = RestorePolicy.decide(input(startedInBackground = true, stopOnTerminate = true, entry = RestoreEntry.WAKE))
    assertEquals(RestoreAction.STOP_AND_CLEAN, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aServiceRestartInTheBackgroundWithStopOnTerminateStopsAndCleans() {
    val d = RestorePolicy.decide(input(startedInBackground = true, stopOnTerminate = true, entry = RestoreEntry.SERVICE_RESTART))
    assertEquals(RestoreAction.STOP_AND_CLEAN, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aBackgroundStartWithoutStopOnTerminateReconciles() {
    val d = RestorePolicy.decide(input(startedInBackground = true, stopOnTerminate = false, entry = RestoreEntry.WAKE))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aVisibleAppWithStopOnTerminateStillReconciles() {
    val d = RestorePolicy.decide(input(startedInBackground = false, stopOnTerminate = true))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun trackingOffWithoutRebootCleansLeftovers() {
    val d = RestorePolicy.decide(input(enabled = false))
    assertEquals(RestoreAction.CLEAN_LEFTOVERS, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aBackgroundStartWithStopOnTerminateStillCleansOwnedRegistrationsWhenTrackingIsOff() {
    val d = RestorePolicy.decide(input(startedInBackground = true, stopOnTerminate = true, enabled = false, entry = RestoreEntry.WAKE))
    assertEquals(RestoreAction.STOP_AND_CLEAN, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun anUnusableCurrentBootCountOfZeroIsUnknownNeverAReboot() {
    val d = RestorePolicy.decide(input(currentBootId = "0", startOnBoot = false))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(false, d.saveBootId, "saveBootId")
  }

  @Test
  fun anUnreadableCurrentBootCountIsUnknownNeverARebootAndIsNotSaved() {
    val d = RestorePolicy.decide(input(currentBootId = null, startOnBoot = false))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(false, d.saveBootId, "saveBootId")
  }

  @Test
  fun anUnusableSavedBootCountIsTreatedAsNoSavedValue() {
    val d = RestorePolicy.decide(input(savedBootId = "0", currentBootId = "6", startOnBoot = false))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aPackageReplacedBroadcastIsNeverARebootEvenWhenTheBootIdDiffers() {
    val d = RestorePolicy.decide(input(entry = RestoreEntry.PACKAGE_REPLACED, currentBootId = "6", startOnBoot = false))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(false, d.saveBootId, "saveBootId")
  }

  @Test
  fun aPackageReplacedBroadcastInTheBackgroundReconcilesDespiteStopOnTerminate() {
    val d = RestorePolicy.decide(input(entry = RestoreEntry.PACKAGE_REPLACED, startedInBackground = true, stopOnTerminate = true))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aBootBroadcastWithUnchangedBootCountAfterAForceStopIsAReopenNotAReboot() {
    val d = RestorePolicy.decide(input(entry = RestoreEntry.BOOT, startedInBackground = true, stopOnTerminate = true, wasForceStopped = true))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aBootBroadcastThatStartedTheProcessWithUnchangedBootCountAndNoForceStopFollowsTheBackgroundStopRule() {
    val d = RestorePolicy.decide(input(entry = RestoreEntry.BOOT, startedInBackground = true, stopOnTerminate = true, wasForceStopped = false))
    assertEquals(RestoreAction.STOP_AND_CLEAN, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aForceStoppedReopenWithTrackingOffCleansLeftovers() {
    val d = RestorePolicy.decide(input(entry = RestoreEntry.BOOT, startedInBackground = true, wasForceStopped = true, enabled = false))
    assertEquals(RestoreAction.CLEAN_LEFTOVERS, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun everyAppLaunchReconcilesWhenTrackingIsOnEvenAfterAForceStop() {
    val d = RestorePolicy.decide(input(entry = RestoreEntry.APP_LAUNCH, wasForceStopped = true))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(false, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }

  @Test
  fun aRebootBootBroadcastWithStartOnBootReconcilesAndSavesTheNewBootId() {
    val d = RestorePolicy.decide(input(entry = RestoreEntry.BOOT, startedInBackground = true, currentBootId = "6", startOnBoot = true))
    assertEquals(RestoreAction.RECONCILE, d.action)
    assertEquals(true, d.rebooted, "rebooted")
    assertEquals(true, d.saveBootId, "saveBootId")
  }
}
