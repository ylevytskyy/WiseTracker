package wisetracker.core

enum class InboxKind {
  ACTIVITY_TRANSITION,
  GEOFENCE_EXIT,
  ALARM,
  BOOT,
  PACKAGE_REPLACED,
  WORKER,
}

/**
 * What a receiver writes before it does anything else (Decision 8). Holds kind, ids, tokens, the
 * activity and a receive time. By design there is no field for a coordinate, an accuracy or a place.
 */
data class InboxEntry(
  val id: String,
  val kind: InboxKind,
  val receivedAtMs: Long,
  val regionId: String? = null,
  val alarmKind: AlarmKind? = null,
  val token: Long? = null,
  val activityType: MotionActivityType? = null,
  /** True for an ENTER transition, false for an EXIT. */
  val activityEnter: Boolean? = null,
)

interface InboxStore {
  fun append(entry: InboxEntry)

  fun delete(id: String)

  fun all(): List<InboxEntry>
}

/** Turns an inbox entry into the motion input and launch source it stands for. */
object InboxMapping {
  /**
   * The motion input for [entry], or null when the entry stands for no motion input (boot, package
   * replaced, worker, heartbeat, moving watchdog: the executor or the restore path handles those).
   * A geofence exit takes [liveLocation] only on the live path; replayed from the inbox it has none
   * and the reducer resolves it with a fresh fix.
   */
  fun toMotionInput(
    entry: InboxEntry,
    activeStationaryRegionId: String?,
    liveLocation: MotionAnchor? = null,
  ): MotionInput? =
    when (entry.kind) {
      InboxKind.ACTIVITY_TRANSITION -> {
        val type = entry.activityType
        when {
          type == null -> null
          entry.activityEnter == true -> MotionInput.ActivityUpdate(MotionActivity(type, 100, entry.receivedAtMs))
          // Leaving "still" says only that something changed; the next ENTER names the new activity.
          type == MotionActivityType.STILL ->
            MotionInput.ActivityUpdate(MotionActivity(MotionActivityType.UNKNOWN, 100, entry.receivedAtMs))
          else -> null
        }
      }
      InboxKind.GEOFENCE_EXIT -> {
        val region = entry.regionId
        if (region == null || !StationaryRegionId.isOwned(region)) {
          null
        } else {
          MotionInput.StationaryExit(
            location = liveLocation,
            isCurrentRegion = activeStationaryRegionId == null || activeStationaryRegionId == region,
          )
        }
      }
      InboxKind.ALARM -> {
        val token = entry.token
        when {
          token == null -> null
          entry.alarmKind == AlarmKind.STOP_TIMEOUT -> MotionInput.StopTimeoutFired(token)
          entry.alarmKind == AlarmKind.MOTION_TRIGGER_DELAY -> MotionInput.MotionTriggerDelayFired(token)
          entry.alarmKind == AlarmKind.ELAPSED_LIMIT -> MotionInput.ElapsedLimitFired(token)
          else -> null
        }
      }
      InboxKind.BOOT, InboxKind.PACKAGE_REPLACED, InboxKind.WORKER -> null
    }

  fun launchSource(entry: InboxEntry, canScheduleExact: Boolean): LaunchSource =
    when (entry.kind) {
      InboxKind.ACTIVITY_TRANSITION -> LaunchSource.ACTIVITY_TRANSITION
      InboxKind.GEOFENCE_EXIT -> LaunchSource.GEOFENCE
      InboxKind.ALARM -> if (canScheduleExact) LaunchSource.EXACT_ALARM else LaunchSource.INEXACT_ALARM
      InboxKind.BOOT -> LaunchSource.BOOT
      InboxKind.PACKAGE_REPLACED -> LaunchSource.PACKAGE_REPLACED
      InboxKind.WORKER -> LaunchSource.WORKER
    }
}

/** Receivers write here first, then process, then [complete]. Leftovers replay on every restore. */
class DurableInbox(
  private val store: InboxStore,
  private val diag: DiagSink? = null,
  private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
  /** Writes [entry] and drops the oldest entries beyond the bound. */
  fun append(entry: InboxEntry) {
    store.append(entry)
    val excess = pending().size - maxEntries
    if (excess > 0) {
      pending().take(excess).forEach { store.delete(it.id) }
      diag?.log(DiagLine.inboxDrop(excess, maxEntries))
    }
  }

  fun complete(id: String) = store.delete(id)

  /** The saved entries in receive order (equal times keep the order they were written). */
  fun pending(): List<InboxEntry> = store.all().sortedBy { it.receivedAtMs }

  /**
   * Hands every saved entry to [handle] in receive order and deletes each one that was handled. An
   * entry whose handler throws stays for the next replay; the rest still run.
   */
  fun replay(handle: (InboxEntry) -> Unit) {
    for (entry in pending()) {
      try {
        handle(entry)
        store.delete(entry.id)
      } catch (_: Exception) {
        // Left in place; the bound keeps a poison entry from growing the inbox.
      }
    }
  }

  companion object {
    const val DEFAULT_MAX_ENTRIES = 64
  }
}
