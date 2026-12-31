package test.invalid.wisetracker

import android.content.Context
import java.util.UUID
import java.util.concurrent.Executors
import wisetracker.core.AuthorizationEventSink
import wisetracker.core.AuthorizationEvents
import wisetracker.core.AuthorizationService
import wisetracker.core.InProcessRefreshLock
import wisetracker.core.RuntimeAuthConfigPort
import wisetracker.core.DiagSink
import wisetracker.core.GeofenceService
import wisetracker.core.HttpEvent
import wisetracker.core.HttpEventSink
import wisetracker.core.MotionRuntime
import wisetracker.core.RpcService
import wisetracker.core.RuntimeRpcDispatcher
import wisetracker.core.SyncCoordinator
import wisetracker.core.SyncExecutor
import wisetracker.core.SyncResult
import wisetracker.core.SyncTrigger
import wisetracker.core.TrackingRuntimeCore

/**
 * The one sync worker of this process: the coordinator, its single serial thread, the transport and the network
 * state. Every trigger of slice 8.2 funnels into [request]; nothing here blocks the caller.
 */
class AndroidSync private constructor(
  private val coordinator: SyncCoordinator,
  private val store: TrackingDatabaseUploadStore,
) {
  @Volatile private var firstReadyDone = false

  fun sync(completion: (SyncResult) -> Unit) = coordinator.sync(completion)

  /** The first ready() of this process with rows waiting. Later calls do nothing. */
  fun firstReady() {
    if (firstReadyDone) return
    firstReadyDone = true
    if (store.uploadableCount() > 0) request(SyncTrigger.FIRST_READY)
  }

  companion object {
    @Volatile var instance: AndroidSync? = null
      private set

    /** Asks for an automatic check; safe from any thread, a no-op until the runtime is installed. */
    fun request(trigger: SyncTrigger) {
      try {
        instance?.coordinator?.requestAutoSync(trigger)
      } catch (_: RuntimeException) {
        // The worker refused the task; the trigger stays pending and the next one wakes it.
      }
    }

    /** The boot trigger after a restore that succeeded; a failed restore fires nothing. */
    fun requestAfterRestore(error: Throwable?, request: (SyncTrigger) -> Unit = ::request) {
      if (error == null) request(SyncTrigger.BOOT)
    }

    @Synchronized
    fun install(context: Context, runtime: TrackingRuntimeCore, db: TrackingDatabase, geofences: GeofenceService): AndroidSync {
      instance?.let { return it }
      val app = context.applicationContext
      val diag: DiagSink? = AndroidMotion.diag(app)
      val sessionId = UUID.randomUUID().toString()
      val store =
        TrackingDatabaseUploadStore(
          db,
          sessionId,
          { Pair(runtime.currentConfig.maxDaysToPersist, runtime.currentConfig.maxRecordsToPersist) },
        )
      val network = ConnectivityNetworkState(app) { request(SyncTrigger.CONNECTIVITY_RESTORED) }
      val worker = Executors.newSingleThreadExecutor { Thread(it, "wisetracker-sync").apply { isDaemon = true } }
      val events =
        object : HttpEventSink {
          override fun http(event: HttpEvent) {
            val host = SyncDiag.host(HttpSyncConfigReader.from(runtime.currentConfig).url)
            diag?.log("event=http success=${event.success} status=${event.status} host=$host")
            runtime.emitEvent("http", mapOf("success" to event.success, "status" to event.status, "responseText" to event.responseText))
          }
        }
      // RPC commands run on their own worker, never on the sync worker (slice 9.1 decision 5).
      val rpcWorker = Executors.newSingleThreadExecutor { Thread(it, "wisetracker-rpc").apply { isDaemon = true } }
      val rpc =
        RpcService(
          executor = SyncExecutor { rpcWorker.execute(it) },
          dispatcher = RuntimeRpcDispatcher(runtime, geofences) { db.destroyLocations() },
          diag = diag,
        )
      // The refresh POST uses its own transport instance; like the upload transport it never follows a redirect.
      val auth =
        AuthorizationService(
          config = RuntimeAuthConfigPort(runtime),
          transport = HttpUrlConnectionTransport(),
          clockMs = System::currentTimeMillis,
          events = AuthorizationEventSink { runtime.emitEvent("authorization", AuthorizationEvents.payload(it)) },
          lock = InProcessRefreshLock(),
          diag = diag,
        )
      val coordinator =
        SyncCoordinator(
          store = store,
          transport = HttpUrlConnectionTransport(),
          network = network,
          events = events,
          rpc = rpc,
          clock = System::currentTimeMillis,
          executor = SyncExecutor { worker.execute(it) },
          config = { HttpSyncConfigReader.from(runtime.currentConfig) },
          sessionId = sessionId,
          auth = auth,
          diag = diag,
        )
      return AndroidSync(coordinator, store).also {
        instance = it
        network.start()
      }
    }
  }
}

/** Wraps the runtime the effect executor sees: a heartbeat it emits also asks for a sync check. */
internal class HeartbeatSyncRuntime(private val delegate: MotionRuntime) : MotionRuntime by delegate {
  override fun emitEvent(name: String, payload: Any?, watchId: String?) {
    delegate.emitEvent(name, payload, watchId)
    if (name == "heartbeat") AndroidSync.request(SyncTrigger.HEARTBEAT)
  }
}
