package test.invalid.wisetracker

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.UUID
import wisetracker.core.EntryReason
import wisetracker.core.InboxEntry
import wisetracker.core.InboxKind

/** Hourly: re-registers Activity Recognition and re-checks the stationary geofence, as source WORKER. */
class StationaryWatchdogWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
  override fun doWork(): Result {
    val entry = InboxEntry(UUID.randomUUID().toString(), InboxKind.WORKER, System.currentTimeMillis())
    return try {
      SavedCommandRunner.process(applicationContext, ReceivedCommands(listOf(entry), reason = EntryReason.BACKGROUND_FETCH))
      Result.success()
    } catch (_: Exception) {
      // The entry stays in the inbox and replays on the next restore.
      Result.retry()
    }
  }
}
