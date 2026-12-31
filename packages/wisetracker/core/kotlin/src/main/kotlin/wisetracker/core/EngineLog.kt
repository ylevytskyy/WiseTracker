package wisetracker.core

import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Severity of an engine log line. [OFF] is only a configured level: no line is ever written at it.
 * [value] (1 error ... 5 verbose) is the `level` column of logs.db.
 */
enum class LogLevel(val value: Int, val label: String) {
  OFF(0, "off"),
  ERROR(1, "error"),
  WARNING(2, "warning"),
  INFO(3, "info"),
  DEBUG(4, "debug"),
  VERBOSE(5, "verbose");

  companion object {
    /** `logger.logLevel` text: Off, Error, Warning, Info, Debug or Verbose, in any letter case. Anything else is Off. */
    fun parse(text: String?): LogLevel =
      when (text?.trim()?.lowercase()) {
        "error" -> ERROR
        "warning" -> WARNING
        "info" -> INFO
        "debug" -> DEBUG
        "verbose" -> VERBOSE
        else -> OFF
      }
  }
}

/**
 * What `logger.logLevel` and `logger.logMaxDays` may hold. The config is committed before it is applied and applied on
 * every launch, so a value that cannot be used must never reach the store (`1e20.toInt()` is Int.MAX_VALUE days).
 */
object LoggerSettings {
  const val DEFAULT_MAX_DAYS = 3
  val MAX_DAYS_RANGE = 1..365

  /** Whole days within [MAX_DAYS_RANGE] from a number (a fraction is cut off, out of range values are clamped); null for NaN, infinity and anything that is not a number. */
  fun maxDays(value: Any?): Int? =
    when (value) {
      is Byte, is Short, is Int, is Long -> clamp((value as Number).toLong())
      is Number -> {
        val days = value.toDouble()
        if (days.isFinite()) clamp(days.coerceIn(MAX_DAYS_RANGE.first.toDouble(), MAX_DAYS_RANGE.last.toDouble()).toLong()) else null
      }
      else -> null
    }

  /** The level name as the config keeps it, or null when it is not one of the level names. */
  fun levelName(value: Any?): String? {
    val text = value as? String ?: return null
    return text.takeIf { name -> LogLevel.entries.any { it.label == name.trim().lowercase() } }
  }

  private fun clamp(days: Long): Int = days.coerceIn(MAX_DAYS_RANGE.first.toLong(), MAX_DAYS_RANGE.last.toLong()).toInt()
}

/**
 * The last level and retention the engine applied, kept in a small file next to logs.db so a fresh process can log from
 * its first line, before the encrypted config has been restored (a boot receiver or a geofence transition can arrive
 * earlier). The config stays the source of truth: every apply rewrites this copy and Off removes it. The file holds no
 * secret and lives in the same no-backup directory as logs.db. Anything unreadable means Off.
 */
class LogLevelStore(private val locate: () -> File?) {
  data class Saved(val level: LogLevel, val maxDays: Int)

  constructor(file: File) : this({ file })

  private val lock = Any()

  fun load(): Saved? =
    synchronized(lock) {
      try {
        val text = locate()?.takeIf { it.isFile }?.readText() ?: return null
        val name = LEVEL.find(text)?.groupValues?.get(1) ?: return null
        val level = LogLevel.parse(name)
        if (level == LogLevel.OFF) return null
        val days = MAX_DAYS.find(text)?.groupValues?.get(1)?.toDoubleOrNull()
        Saved(level, LoggerSettings.maxDays(days) ?: LoggerSettings.DEFAULT_MAX_DAYS)
      } catch (_: Exception) {
        null
      }
    }

  /** Null (or Off) removes the file. A failed write only means the next launch starts at Off. */
  fun save(saved: Saved?) {
    synchronized(lock) {
      try {
        val file = locate() ?: return
        if (saved == null || saved.level == LogLevel.OFF) {
          file.delete()
          return
        }
        file.parentFile?.mkdirs()
        val temp = File(file.path + ".tmp")
        temp.writeText("""{"level":"${saved.level.label}","maxDays":${saved.maxDays}}""")
        if (!temp.renameTo(file)) {
          file.writeText(temp.readText())
          temp.delete()
        }
      } catch (_: Exception) {
      }
    }
  }

  companion object {
    const val FILE_NAME = "logger-level.json"
    private val LEVEL = Regex(""""level"\s*:\s*"([^"]*)"""")
    private val MAX_DAYS = Regex(""""maxDays"\s*:\s*([-+0-9.eE]+)""")
  }
}

/** Where the writer puts lines (`LogsDatabase` on a device). Called only from the queue's writer thread. */
interface LogStore {
  fun append(createdAtMs: Long, level: Int, tag: String?, message: String): Long

  fun prune(nowMs: Long, maxDays: Int)
}

/**
 * A [LogStore] whose backing store is opened on first use and, when that fails (logs.db cannot be opened), tried again on
 * a later write, at most once per [retryIntervalMs]. Lines meanwhile are lost.
 */
class LazyLogStore(
  private val retryIntervalMs: Long = 5_000L,
  private val clock: () -> Long = System::currentTimeMillis,
  private val open: () -> LogStore?,
) : LogStore {
  private val lock = Any()
  private var store: LogStore? = null
  private var lastAttemptMs: Long? = null

  override fun append(createdAtMs: Long, level: Int, tag: String?, message: String): Long =
    resolve().append(createdAtMs, level, tag, message)

  override fun prune(nowMs: Long, maxDays: Int) = resolve().prune(nowMs, maxDays)

  private fun resolve(): LogStore =
    synchronized(lock) {
      store?.let { return it }
      val now = clock()
      val last = lastAttemptMs
      if (last != null && now - last < retryIntervalMs) throw IllegalStateException("log store unavailable")
      lastAttemptMs = now
      val opened = try { open() } catch (_: Exception) { null }
      store = opened
      opened ?: throw IllegalStateException("log store unavailable")
    }
}

/**
 * Non-blocking, bounded hand-off from any thread to a background writer.
 *
 * [enqueue] only takes a lock for a few instructions and never touches the store. When more than [capacity] lines wait
 * for the writer, Verbose then Debug lines go first (the lowest priority among the waiting lines and the new one, the
 * oldest on a tie); when only Info and above are left, the oldest line goes. The drops are counted and written as one
 * `log dropped=N` warning line. Every line is redacted by the writer right before it is stored. A failing store only
 * loses that line; nothing is thrown to the caller.
 */
class BoundedLogQueue(
  private val store: LogStore,
  capacity: Int = DEFAULT_CAPACITY,
  private val pruneIntervalMs: Long = DEFAULT_PRUNE_INTERVAL_MS,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private class Entry(val createdAtMs: Long, val level: LogLevel, val tag: String, val message: String)

  private val capacity = maxOf(1, capacity)
  private val writer: ExecutorService =
    Executors.newSingleThreadExecutor { task ->
      Thread(task, "wisetracker-log-writer").apply {
        isDaemon = true
        priority = Thread.MIN_PRIORITY
      }
    }
  private val lock = Any()
  private var pending = ArrayList<Entry>()
  private var drainScheduled = false
  private var dropsToReport = 0
  private var dropped = 0
  private var retentionDays: Int? = null
  private var lastPruneMs: Long? = null

  /** Lines dropped because the queue was full, since creation. */
  val droppedTotal: Int get() = synchronized(lock) { dropped }

  fun enqueue(level: LogLevel, tag: String, message: String) {
    if (level == LogLevel.OFF) return
    val entry = Entry(clock(), level, tag, message)
    val schedule =
      synchronized(lock) {
        if (pending.size >= capacity && !makeRoom(entry)) return@synchronized false
        pending.add(entry)
        if (drainScheduled) return@synchronized false
        drainScheduled = true
        true
      }
    if (schedule) writer.execute { drain() }
  }

  /** Prunes lines older than [maxDays] now and then again after every interval of writing. A new value prunes at once. */
  fun setRetention(maxDays: Int) {
    val changed =
      synchronized(lock) {
        val differs = retentionDays != maxDays
        retentionDays = maxDays
        differs
      }
    if (!changed) return
    val now = clock()
    writer.execute { prune(now, maxDays) }
  }

  /** Waits until everything enqueued before this call has been written. For tests and orderly shutdown. */
  fun flush() {
    writer.submit {}.get()
  }

  /** Like [flush] but gives up after [timeoutMs] when the writer is stuck. False means it gave up. */
  fun flush(timeoutMs: Long): Boolean =
    try {
      writer.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
      true
    } catch (_: TimeoutException) {
      false
    } catch (_: Exception) {
      false
    }

  /** Called under the lock when full. False means the new line itself is the one dropped. */
  private fun makeRoom(entry: Entry): Boolean {
    dropped += 1
    dropsToReport += 1
    var worst = -1
    for ((index, queued) in pending.withIndex()) {
      if (queued.level >= LogLevel.DEBUG && (worst < 0 || queued.level > pending[worst].level)) worst = index
    }
    val incomingIsLow = entry.level >= LogLevel.DEBUG
    if (worst >= 0 && (!incomingIsLow || pending[worst].level >= entry.level)) {
      pending.removeAt(worst)
      return true
    }
    if (incomingIsLow) return false
    pending.removeAt(0)
    return true
  }

  private fun drain() {
    while (true) {
      val batch: List<Entry>
      val dropReport: Int
      synchronized(lock) {
        if (pending.isEmpty()) {
          drainScheduled = false
          return
        }
        batch = pending
        pending = ArrayList()
        dropReport = dropsToReport
        dropsToReport = 0
      }
      if (dropReport > 0) write(Entry(clock(), LogLevel.WARNING, "log", "dropped=$dropReport"))
      for (entry in batch) write(entry)
      val now = clock()
      val (days, last) = synchronized(lock) { retentionDays to lastPruneMs }
      if (days != null && (last == null || now - last >= pruneIntervalMs)) prune(now, days)
    }
  }

  // The writer thread must survive anything a store or the redactor throws: a dead drain would stop all logging.
  private fun write(entry: Entry) {
    try {
      store.append(entry.createdAtMs, entry.level.value, entry.tag, LogRedactor.redact(entry.message))
    } catch (_: Throwable) {
    }
  }

  private fun prune(nowMs: Long, maxDays: Int) {
    synchronized(lock) { lastPruneMs = nowMs }
    try {
      store.prune(nowMs, maxDays)
    } catch (_: Throwable) {
    }
  }

  companion object {
    const val DEFAULT_CAPACITY = 1_000
    const val DEFAULT_PRUNE_INTERVAL_MS = 3_600_000L
  }
}

/**
 * Level gate and config hook in front of a [BoundedLogQueue]. The level is read on every call, so a config change takes
 * effect at once. At Off a call costs a volatile read and a comparison; the message is never built. Nothing here throws.
 */
class EngineLogger(private val queue: BoundedLogQueue?, private val levelStore: LogLevelStore? = null) {
  @Volatile private var current: LogLevel = LogLevel.OFF
  private val lock = Any()
  private var persisted: LogLevelStore.Saved? = null

  /** With a [levelStore] the logger starts at the level the last apply persisted, so lines that arrive before the config is restored are not lost. */
  init {
    if (queue != null) {
      levelStore?.load()?.let { saved ->
        current = saved.level
        persisted = saved
        queue.setRetention(saved.maxDays)
      }
    }
  }

  var level: LogLevel
    get() = current
    set(value) {
      if (queue != null) current = value
    }

  fun isEnabled(line: LogLevel): Boolean = line != LogLevel.OFF && line <= current

  fun log(line: LogLevel, tag: String, message: () -> String) {
    if (queue == null || !isEnabled(line)) return
    try {
      queue.enqueue(line, tag, message())
    } catch (_: Throwable) {
    }
  }

  /** Reads `logger.logLevel` and `logger.logMaxDays` from the committed config. */
  fun apply(config: NormalizedConfig) {
    if (queue == null) return
    try {
      val next = LogLevel.parse(config.valueAt("logger.logLevel") as? String)
      val previous = current
      current = next
      val days = LoggerSettings.maxDays(config.valueAt("logger.logMaxDays"))
      if (days != null) queue.setRetention(days)
      persist(next, days ?: LoggerSettings.DEFAULT_MAX_DAYS)
      if (previous != next) log(LogLevel.INFO, "log") { "level ${previous.label}->${next.label}" }
    } catch (_: Throwable) {
    }
  }

  fun flush() {
    queue?.flush()
  }

  /** Waits for the writer, at most [timeoutMs]. For the moment before the process ends. */
  fun flush(timeoutMs: Long): Boolean = queue?.flush(timeoutMs) ?: true

  private fun persist(level: LogLevel, days: Int) {
    val store = levelStore ?: return
    val next = if (level == LogLevel.OFF) null else LogLevelStore.Saved(level, days)
    val changed =
      synchronized(lock) {
        val differs = persisted != next
        persisted = next
        differs
      }
    if (changed) store.save(next)
  }

  companion object {
    /** Never writes and ignores config. The default of [EngineLog]. */
    val DISABLED = EngineLogger(null)
  }
}

/**
 * The process-wide logger the engine writes to. The host installs a logger that writes to logs.db; until then (and in
 * tests that do not install one) lines go nowhere.
 */
object EngineLog {
  @Volatile private var logger: EngineLogger = EngineLogger.DISABLED

  val current: EngineLogger get() = logger

  fun install(next: EngineLogger) {
    logger = next
  }

  fun error(tag: String, message: () -> String) = logger.log(LogLevel.ERROR, tag, message)

  fun warning(tag: String, message: () -> String) = logger.log(LogLevel.WARNING, tag, message)

  fun info(tag: String, message: () -> String) = logger.log(LogLevel.INFO, tag, message)

  fun debug(tag: String, message: () -> String) = logger.log(LogLevel.DEBUG, tag, message)

  fun verbose(tag: String, message: () -> String) = logger.log(LogLevel.VERBOSE, tag, message)
}
