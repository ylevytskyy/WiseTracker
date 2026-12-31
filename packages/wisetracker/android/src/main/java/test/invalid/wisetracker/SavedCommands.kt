package test.invalid.wisetracker

import android.content.Context
import android.content.pm.ApplicationInfo
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import wisetracker.core.DiagSink
import wisetracker.core.DurableInbox
import wisetracker.core.EntryReason
import wisetracker.core.InboxEntry
import wisetracker.core.MotionAnchor
import wisetracker.core.RestoreAction
import wisetracker.core.RestoreEntry
import wisetracker.core.RestoreInput
import wisetracker.core.SyncTrigger
import wisetracker.core.RestorePolicy
import wisetracker.core.WakeCoordinator
import wisetracker.core.WakeHost

/** What a receiver found in its broadcast: inbox entries to save first, and any in-memory extras. */
class ReceivedCommands(
  val entries: List<InboxEntry>,
  /** The geofence exit's triggering location. Memory only; never saved. */
  val liveLocation: MotionAnchor? = null,
  val restoreEntry: RestoreEntry = RestoreEntry.WAKE,
  val reason: EntryReason = EntryReason.ACTIVITY,
  /** Work that has no inbox kind (a significant-change fix), run once the runtime is restored. */
  val onLive: ((Context) -> Unit)? = null,
)

internal object AndroidMotion {
  fun inbox(context: Context): DurableInbox =
    DurableInbox(
      SharedPrefsInboxStore(context.getSharedPreferences(SharedPrefsInboxStore.FILE, Context.MODE_PRIVATE)),
      diag(context),
    )

  fun bootIdStore(context: Context) =
    SharedPrefsBootIdStore(context.getSharedPreferences(SharedPrefsBootIdStore.FILE, Context.MODE_PRIVATE))

  /** Diagnostics only for a debuggable build, like the journey host. */
  fun diag(context: Context): DiagSink? =
    if ((context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) null else AndroidDiag
}

/**
 * Runs a wake: save to the inbox, restore the runtime if this process has not, hand each entry to the
 * executor, delete it when done. finish() is called exactly once, when processing ends or after
 * [TIMEOUT_MS], whichever is first; a timed-out entry stays in the inbox for replay (Decision 9).
 */
object SavedCommandRunner {
  const val TIMEOUT_MS = 8_000L

  internal val pool = Executors.newCachedThreadPool { Thread(it, "wisetracker-wake").apply { isDaemon = true } }
  private val timers = ScheduledThreadPoolExecutor(1) { Thread(it, "wisetracker-wake-timeout").apply { isDaemon = true } }

  fun run(
    context: Context,
    commands: ReceivedCommands,
    finish: () -> Unit,
    timeoutMs: Long = TIMEOUT_MS,
    processor: (Context, ReceivedCommands) -> Unit = ::process,
  ) {
    val finished = AtomicBoolean(false)
    val finishOnce = { if (finished.compareAndSet(false, true)) finish() }
    val timeout = timers.schedule({ finishOnce() }, timeoutMs, TimeUnit.MILLISECONDS)
    pool.execute {
      try {
        processor(context, commands)
      } catch (_: Throwable) {
        // Whatever was saved stays in the inbox for the next restore.
      } finally {
        timeout.cancel(false)
        finishOnce()
      }
    }
  }

  fun process(context: Context, commands: ReceivedCommands) {
    val app = context.applicationContext
    AndroidRestore.coordinator(app)
      .process(
        entries = commands.entries,
        liveLocation = commands.liveLocation,
        restoreEntry = commands.restoreEntry,
        reason = commands.reason,
        onLive = commands.onLive?.let { live -> { live(app) } },
      )
  }
}

/** Restore policy applied on Android (Decision 11), once per process for wakes and at every launch, boot and update. */
internal object AndroidRestore {
  @Volatile private var instance: WakeCoordinator? = null

  /** The one coordinator of this process: it holds the first-restore and claimed-entry state. */
  fun coordinator(context: Context): WakeCoordinator =
    instance ?: synchronized(this) {
      instance ?: WakeCoordinator(AndroidMotion.inbox(context), AndroidWakeHost(context)).also { instance = it }
    }

  /** For callers that already awaited the runtime restore (the module's APP_LAUNCH). */
  fun afterRestore(context: Context, entry: RestoreEntry) = coordinator(context.applicationContext).afterRestore(entry)

  /** The sticky service restarted: restore policy as the process's first restore, then replay leftovers. */
  fun afterServiceRestart(context: Context) = coordinator(context.applicationContext).afterServiceRestart()
}

private class AndroidWakeHost(private val context: Context) : WakeHost {
  private val runtime get() = RuntimeHolder.get(context)

  override fun executorReady(): Boolean {
    runtime
    return FgsWiring.executor != null
  }

  override fun restoreRuntime(reason: EntryReason) {
    runtime.restore(reason).get(RESTORE_WAIT_SECONDS, TimeUnit.SECONDS)
    AndroidSync.request(SyncTrigger.BOOT)
  }

  override val configUnreadable: Boolean get() = runtime.lastConfigLoadUnreadable

  override val appVisible: Boolean get() = AppVisibilityTracker.isVisible

  override fun applyRestorePolicy(entry: RestoreEntry, startedInBackground: Boolean) {
    val executor = FgsWiring.executor ?: return
    val runtime = runtime
    val state = runtime.motionStateSnapshot().get(RESTORE_WAIT_SECONDS, TimeUnit.SECONDS)
    val config = runtime.currentConfig
    val store = AndroidMotion.bootIdStore(context)
    val currentBootId = AndroidBootId.current(context)
    val decision =
      RestorePolicy.decide(
        RestoreInput(
          savedBootId = store.load(),
          currentBootId = currentBootId,
          entry = entry,
          startOnBoot = (config.valueAt("app.startOnBoot") as? Boolean) ?: false,
          stopOnTerminate = (config.valueAt("app.stopOnTerminate") as? Boolean) ?: true,
          startedInBackground = startedInBackground,
          wasForceStopped = wasForceStopped(context),
          enabled = state.enabled,
          configUnreadable = runtime.lastConfigLoadUnreadable,
        )
      )
    RestorePolicy.apply(decision, currentBootId, state.enabled, executor, store, entry, startedInBackground)
    if (decision.action != RestoreAction.NONE_UNREADABLE) FgsWiring.refreshAfterRestore(context, runtime)
  }

  override fun handle(entry: InboxEntry, liveLocation: MotionAnchor?) {
    FgsWiring.executor?.handleInboxEntry(entry, liveLocation)
  }

  /** The runtime queue is first-in-first-out: once a snapshot answers, every earlier input was reduced. */
  override fun awaitQueue(): Boolean =
    try {
      runtime.motionStateSnapshot().get(BARRIER_SECONDS, TimeUnit.SECONDS)
      true
    } catch (_: Exception) {
      false
    }

  private companion object {
    const val RESTORE_WAIT_SECONDS = 15L
    const val BARRIER_SECONDS = 5L
  }
}
