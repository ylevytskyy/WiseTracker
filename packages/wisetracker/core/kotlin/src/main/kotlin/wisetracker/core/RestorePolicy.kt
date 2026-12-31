package wisetracker.core

/** What woke the process and is asking for a restore. */
enum class RestoreEntry {
  APP_LAUNCH,
  BOOT,
  PACKAGE_REPLACED,
  SERVICE_RESTART,
  WAKE,
}

enum class RestoreAction {
  /** Config could not be read: change nothing, keep every registration. */
  NONE_UNREADABLE,
  STOP_AND_CLEAN,
  RECONCILE,
  CLEAN_LEFTOVERS,
}

data class RestoreInput(
  val savedBootId: String?,
  val currentBootId: String?,
  val entry: RestoreEntry,
  val startOnBoot: Boolean,
  val stopOnTerminate: Boolean,
  val startedInBackground: Boolean,
  val wasForceStopped: Boolean,
  val enabled: Boolean,
  val configUnreadable: Boolean,
)

data class RestoreDecision(val action: RestoreAction, val rebooted: Boolean, val saveBootId: Boolean)

/** The saved boot id, written only after a restore branch's registrations were accepted. */
interface BootIdStore {
  fun load(): String?

  fun save(bootId: String)
}

/** What a restore branch does to the runtime and the OS registrations. */
interface RestoreActions {
  fun stopTracking()

  fun removeOwnedRegistrations()

  /** Re-registers what the current state needs; false when a registration was refused. */
  fun reconcile(): Boolean
}

/**
 * Phase 6 section 6.2 restore rules as a pure function (mirrors iOS `performRestore`).
 *
 * Boot ids are the Android BOOT_COUNT as text. Null, blank and "0" mean "unknown": never a reboot,
 * and never saved. [RestoreInput.startedInBackground] means a receiver, worker or service restart
 * started this process with no visible Activity; an APP_LAUNCH restore is by definition visible.
 */
object RestorePolicy {
  fun isUsable(bootId: String?): Boolean = bootId != null && bootId.isNotBlank() && bootId != "0"

  /** Runs the branch [decision] chose, then saves [currentBootId] only if it was accepted. */
  fun apply(
    decision: RestoreDecision,
    currentBootId: String?,
    wasEnabled: Boolean,
    actions: RestoreActions,
    store: BootIdStore,
    entry: RestoreEntry? = null,
    startedInBackground: Boolean = false,
  ) {
    val accepted =
      when (decision.action) {
        RestoreAction.NONE_UNREADABLE -> {
          logRestore(decision, "configUnreadable", entry, startedInBackground, wasEnabled)
          return
        }
        RestoreAction.STOP_AND_CLEAN -> {
          if (wasEnabled) actions.stopTracking()
          actions.removeOwnedRegistrations()
          true
        }
        RestoreAction.RECONCILE -> actions.reconcile()
        RestoreAction.CLEAN_LEFTOVERS -> {
          actions.removeOwnedRegistrations()
          true
        }
      }
    val outcome =
      when (decision.action) {
        RestoreAction.NONE_UNREADABLE -> "configUnreadable"
        RestoreAction.STOP_AND_CLEAN -> if (decision.rebooted) "stoppedAfterReboot" else "stoppedBackgroundLaunch"
        RestoreAction.RECONCILE -> if (accepted) "reconciled" else "reconcileRefused"
        RestoreAction.CLEAN_LEFTOVERS -> "idle"
      }
    logRestore(decision, outcome, entry, startedInBackground, wasEnabled)
    if (accepted && decision.saveBootId && currentBootId != null) store.save(currentBootId)
  }

  private fun logRestore(
    decision: RestoreDecision,
    outcome: String,
    entry: RestoreEntry?,
    startedInBackground: Boolean,
    wasEnabled: Boolean,
  ) {
    EngineLog.info("lifecycle") {
      "restore entry=${entryName(entry)} background=$startedInBackground rebooted=${decision.rebooted} enabled=$wasEnabled outcome=$outcome"
    }
  }

  private fun entryName(entry: RestoreEntry?): String =
    when (entry) {
      RestoreEntry.APP_LAUNCH -> "appLaunch"
      RestoreEntry.BOOT -> "boot"
      RestoreEntry.PACKAGE_REPLACED -> "packageReplaced"
      RestoreEntry.SERVICE_RESTART -> "serviceRestart"
      RestoreEntry.WAKE -> "wake"
      null -> "unknown"
    }

  fun decide(input: RestoreInput): RestoreDecision {
    if (input.configUnreadable) return RestoreDecision(RestoreAction.NONE_UNREADABLE, rebooted = false, saveBootId = false)

    val bootIdsDiffer =
      isUsable(input.savedBootId) && isUsable(input.currentBootId) && input.savedBootId != input.currentBootId
    // MY_PACKAGE_REPLACED is never a reboot.
    val rebooted = bootIdsDiffer && input.entry != RestoreEntry.PACKAGE_REPLACED
    // After a package replace the ids are left alone, so the next launch still sees a real reboot.
    val saveBootId = isUsable(input.currentBootId) && !(bootIdsDiffer && !rebooted)

    // A boot broadcast with an unchanged boot count plus a force-stopped start is a reopen after force stop.
    val forceStopReopen = input.entry == RestoreEntry.BOOT && !rebooted && input.wasForceStopped
    val stopOnBackgroundStart =
      input.startedInBackground &&
        input.stopOnTerminate &&
        !rebooted &&
        !forceStopReopen &&
        input.entry != RestoreEntry.PACKAGE_REPLACED

    val action =
      when {
        rebooted && !input.startOnBoot -> RestoreAction.STOP_AND_CLEAN
        stopOnBackgroundStart -> RestoreAction.STOP_AND_CLEAN
        input.enabled -> RestoreAction.RECONCILE
        else -> RestoreAction.CLEAN_LEFTOVERS
      }
    return RestoreDecision(action, rebooted, saveBootId)
  }
}
