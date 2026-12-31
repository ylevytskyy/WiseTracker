package test.invalid.wisetracker

import java.io.File
import wisetracker.core.BoundedLogQueue
import wisetracker.core.EngineLog
import wisetracker.core.EngineLogger
import wisetracker.core.LazyLogStore
import wisetracker.core.LogLevelStore

/**
 * Installs the engine logger that writes to logs.db next to tracking.db. Installed once per process, before the first
 * restore applies `logger.logLevel`. The level starts at the one the last apply saved in `logger-level.json` (so lines
 * that arrive before the config is restored are kept) and is Off on a first run. A logs.db that cannot be opened is
 * tried again on a later write, at most every 5 s; the engine never fails because of the log.
 */
internal object AndroidEngineLog {
  @Volatile private var installed: EngineLogger? = null

  fun install(directory: File): EngineLogger {
    installed?.let { return it }
    return synchronized(this) {
      installed?.let { return it }
      val store = LazyLogStore { try { LogsDatabase(directory) } catch (_: Exception) { null } }
      val logger =
        EngineLogger(BoundedLogQueue(store), LogLevelStore(File(directory, LogLevelStore.FILE_NAME)))
      EngineLog.install(logger)
      installed = logger
      logger
    }
  }

  /** How long the service stop waits for the log writer. */
  const val STOP_FLUSH_TIMEOUT_MS = 500L
}
