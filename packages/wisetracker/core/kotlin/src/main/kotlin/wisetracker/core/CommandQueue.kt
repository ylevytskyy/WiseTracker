package wisetracker.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** Why a native entry point woke up and requested state restoration. */
enum class EntryReason(val wireName: String) {
  APP_LAUNCH("appLaunch"),
  JS_READY("jsReady"),
  SERVICE_RESTART("serviceRestart"),
  BOOT("boot"),
  GEOFENCE("geofence"),
  ACTIVITY("activity"),
  ALARM("alarm"),
  BACKGROUND_FETCH("backgroundFetch"),
  MANUAL("manual"),
}

/**
 * Single-threaded FIFO command queue for serialized state transitions.
 * One command finishes completely before the next begins; failures in one command never stall the queue.
 */
class CommandQueue(threadName: String = "wisetracker-command-queue") : AutoCloseable {
  private val workerThread = AtomicReference<Thread?>(null)
  private val executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(
      {
        workerThread.set(Thread.currentThread())
        runnable.run()
      },
      threadName,
    ).apply { isDaemon = true }
  }

  fun isOnQueueThread(): Boolean = Thread.currentThread() === workerThread.get()

  fun <T> submit(block: () -> T): CompletableFuture<T> {
    val future = CompletableFuture<T>()
    try {
      executor.execute {
        try {
          future.complete(block())
        } catch (t: Throwable) {
          future.completeExceptionally(t)
        }
      }
    } catch (e: java.util.concurrent.RejectedExecutionException) {
      future.completeExceptionally(e)
    }
    return future
  }

  fun <T> runBlocking(block: () -> T): T {
    if (isOnQueueThread()) return block()
    return try {
      submit(block).get()
    } catch (e: ExecutionException) {
      throw e.cause ?: e
    }
  }

  override fun close() {
    executor.shutdownNow()
  }
}

/**
 * Native-authoritative runtime shell that serializes all commands and repeatable `restore(reason)`
 * entry points through a single [CommandQueue].
 */
class RuntimeShell<S>(
  val queue: CommandQueue,
  private val onRestore: (EntryReason) -> S,
) {
  @Volatile
  var isRestored: Boolean = false
    private set

  @Volatile
  var lastEntryReason: EntryReason? = null
    private set

  fun restore(reason: EntryReason): CompletableFuture<S> =
    queue.submit {
      val state = onRestore(reason)
      isRestored = true
      lastEntryReason = reason
      state
    }

  fun <T> enqueue(block: () -> T): CompletableFuture<T> = queue.submit(block)
}
