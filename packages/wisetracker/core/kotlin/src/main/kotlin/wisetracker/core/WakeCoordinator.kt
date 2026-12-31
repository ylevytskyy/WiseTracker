package wisetracker.core

/** What the Android adapter provides to [WakeCoordinator]; everything platform-bound lives behind it. */
interface WakeHost {
  /** True when the motion executor exists, so entries can be handled at all. Builds the runtime if needed. */
  fun executorReady(): Boolean

  /** Blocks until the runtime restored its saved state for [reason]. */
  fun restoreRuntime(reason: EntryReason)

  /** The saved config could not be read on the last restore. */
  val configUnreadable: Boolean

  /** An Activity of the app is visible right now. */
  val appVisible: Boolean

  /** Reads the state, decides with [RestorePolicy], applies the branch and refreshes the service. */
  fun applyRestorePolicy(entry: RestoreEntry, startedInBackground: Boolean)

  /** Hands one saved entry to the executor; [liveLocation] exists only on the live path. */
  fun handle(entry: InboxEntry, liveLocation: MotionAnchor?)

  /** Waits until every input submitted so far was reduced; false when that did not happen in time. */
  fun awaitQueue(): Boolean
}

/**
 * Process-wide wake handling (Decisions 8, 9 and 11): save to the inbox, restore once, run the restore
 * policy, replay leftovers, handle and delete entries.
 *
 * Whether the process started in the background is decided once, by its first restore; the
 * stopOnTerminate stop rule applies to that restore only. An entry is handled by one party: a live wake
 * claims its entries before saving them, and replays skip whatever is claimed.
 */
class WakeCoordinator(private val inbox: DurableInbox, private val host: WakeHost) {
  private val lock = Any()
  private var restoredThisProcess = false
  private var processStartedInBackground: Boolean? = null
  private val claimed = HashSet<String>()

  /** Saves [entries], restores if needed, handles each entry, then runs [onLive]. */
  fun process(
    entries: List<InboxEntry>,
    liveLocation: MotionAnchor?,
    restoreEntry: RestoreEntry,
    reason: EntryReason,
    onLive: (() -> Unit)? = null,
  ) {
    val ids = entries.map { it.id }
    synchronized(claimed) { claimed.addAll(ids) }
    try {
      // Before anything else: a death from here on still leaves the entry to replay.
      entries.forEach { inbox.append(it) }
      if (!host.executorReady()) return
      if (!ensure(restoreEntry, reason)) return
      for (entry in entries) {
        val live = if (entry.kind == InboxKind.GEOFENCE_EXIT) liveLocation else null
        host.handle(entry, live)
        // Deleted only once every earlier input was reduced; a timed-out barrier leaves it for replay.
        if (host.awaitQueue()) inbox.complete(entry.id)
      }
      onLive?.invoke()
    } finally {
      synchronized(claimed) { claimed.removeAll(ids.toSet()) }
    }
  }

  /** False when the config is unreadable: nothing may be processed and every entry stays saved. */
  private fun ensure(entry: RestoreEntry, reason: EntryReason): Boolean =
    synchronized(lock) {
      host.restoreRuntime(reason)
      restoreLocked(entry, alwaysReplay = false)
    }

  /** For callers that already awaited the runtime restore (the module's APP_LAUNCH). */
  fun afterRestore(entry: RestoreEntry) {
    synchronized(lock) { restoreLocked(entry, alwaysReplay = false) }
  }

  /** The system restarted the sticky service; the runtime is restored. Always replays leftovers. */
  fun afterServiceRestart() {
    synchronized(lock) { restoreLocked(RestoreEntry.SERVICE_RESTART, alwaysReplay = true) }
  }

  private fun restoreLocked(entry: RestoreEntry, alwaysReplay: Boolean): Boolean {
    if (processStartedInBackground == null) {
      // A launch is visible by definition; anything else with no visible Activity started in the background.
      processStartedInBackground = entry != RestoreEntry.APP_LAUNCH && !host.appVisible
    }
    if (host.configUnreadable) return false
    val first = !restoredThisProcess
    val runPolicy =
      first || entry == RestoreEntry.APP_LAUNCH || entry == RestoreEntry.BOOT || entry == RestoreEntry.PACKAGE_REPLACED
    if (host.executorReady()) {
      if (runPolicy) {
        val background = first && entry != RestoreEntry.APP_LAUNCH && processStartedInBackground == true
        host.applyRestorePolicy(entry, startedInBackground = background)
      }
      if (runPolicy || alwaysReplay) replayLocked()
    }
    restoredThisProcess = true
    return true
  }

  private fun replayLocked() {
    for (entry in inbox.pending()) {
      // Claim it for this replay so a concurrent live wake or replay never handles it too.
      if (!synchronized(claimed) { claimed.add(entry.id) }) continue
      try {
        host.handle(entry, null)
        if (host.awaitQueue()) inbox.complete(entry.id)
      } catch (_: Exception) {
        // Stays for the next replay; the bound keeps a poison entry from growing the inbox.
      } finally {
        synchronized(claimed) { claimed.remove(entry.id) }
      }
    }
  }
}
