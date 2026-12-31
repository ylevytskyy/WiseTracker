package wisetracker.core

import java.util.concurrent.CancellationException

data class HttpResponse(val status: Int, val locationHeader: String? = null, val body: String = "")

data class HttpEvent(val success: Boolean, val status: Int, val responseText: String)

interface UploadStorePort {
  fun claim(limit: Int?, order: SortOrder, sessionId: String, nowMs: Long): UploadClaim

  fun destroyClaim(claimId: String): Int

  fun unlockClaim(claimId: String): Int

  /**
   * The rows of [claimId] that still exist and are still held by that claim, in the claim's order, for the retry
   * after a token refresh (rows may have been deleted meanwhile). An empty claim when none is left.
   */
  fun reloadClaim(claimId: String): UploadClaim

  fun uploadableCount(): Int

  fun prune()
}

interface HttpTransportPort {
  fun send(method: String, url: String, headers: Map<String, String>, body: String, timeoutMs: Int): HttpResponse
}

interface NetworkStatePort {
  fun state(): NetworkState
}

interface HttpEventSink {
  fun http(event: HttpEvent)
}

interface RpcSink {
  fun responseBody(status: Int, body: String)
}

fun interface SyncExecutor {
  fun execute(task: Runnable)
}

data class SyncError(val code: String, val status: Int)

data class SyncResult(val uploadedRecordJson: List<String>, val error: SyncError?)

/**
 * Runs one sync worker: every drain (automatic or manual) runs on [executor], which must run its tasks one at
 * a time, in order (decision 2 of slice 8.2). The coordinator holds no lock during a drain, so the serial
 * executor is the only mutex. The [rpc] sink is called on the worker thread after the claim is settled; it must
 * not block waiting for the worker (enqueue, then return).
 */
class SyncCoordinator(
  private val store: UploadStorePort,
  private val transport: HttpTransportPort,
  private val network: NetworkStatePort,
  private val events: HttpEventSink,
  private val rpc: RpcSink,
  private val clock: () -> Long,
  private val executor: SyncExecutor,
  private val config: () -> HttpSyncConfig,
  private val sessionId: String = java.util.UUID.randomUUID().toString(),
  diag: DiagSink? = null,
  private val auth: AuthorizationService? = null,
) {
  /** With an authorization service, every diagnostics line is masked for the secrets it knows. */
  private val diag: DiagSink? = if (auth != null && diag != null) RedactingDiagSink(diag) { auth.knownSecrets() } else diag
  private val lock = Any()
  private var pending: SyncTrigger? = null
  private var workerQueued = false

  /**
   * Asks for an automatic check. Triggers that arrive while one is queued or running merge into one pending
   * check (the threshold bypass sticks) that is queued as its own executor task once the current one ends, so a
   * manual [sync] queued meanwhile runs before it.
   */
  fun requestAutoSync(trigger: SyncTrigger) {
    val start =
      synchronized(lock) {
        pending = pending?.merge(trigger) ?: trigger
        if (workerQueued) {
          false
        } else {
          workerQueued = true
          true
        }
      }
    if (start) submitCheck(rethrow = true)
  }

  /**
   * Queues one manual drain behind whatever is running and calls [completion] on the worker when it ends, also
   * after a JVM Error, which is then rethrown.
   */
  fun sync(completion: (SyncResult) -> Unit) {
    executor.execute {
      var fatal: Error? = null
      val result = runManual { fatal = it }
      try {
        completion(result)
      } finally {
        fatal?.let { throw it }
      }
    }
  }

  /** Queues one automatic check. If the executor refuses it, the worker is free again and the trigger stays pending. */
  private fun submitCheck(rethrow: Boolean) {
    try {
      executor.execute { runAutoCheck() }
    } catch (e: RuntimeException) {
      synchronized(lock) { workerQueued = false }
      if (rethrow) throw e
    }
  }

  /** One conflated check. However it ends, a trigger merged meanwhile gets its own task; otherwise the worker is free. */
  private fun runAutoCheck() {
    val trigger =
      synchronized(lock) {
        val next = pending
        pending = null
        if (next == null) workerQueued = false
        next
      } ?: return
    try {
      automaticCheck(trigger)
    } catch (e: CancellationException) {
      diag?.log("event=syncCancelled")
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    } catch (e: Exception) {
      diag?.log("event=syncHalted error=${e.javaClass.simpleName}")
    } finally {
      val more =
        synchronized(lock) {
          if (pending == null) workerQueued = false
          pending != null
        }
      if (more) submitCheck(rethrow = false)
    }
  }

  private fun automaticCheck(trigger: SyncTrigger) {
    val cfg = config()
    val count = if (cfg.autoSyncThreshold > 0 && !trigger.bypassThreshold) store.uploadableCount() else 0
    if (!SyncTriggerGate.allowed(trigger, cfg, network.state(), count)) return
    drain(manual = false, uploaded = ArrayList())
  }

  private fun runManual(onFatal: (Error) -> Unit): SyncResult {
    val uploaded = ArrayList<String>()
    var interrupted = false
    val failedStatus: Int? =
      try {
        if (config().url.isBlank()) return SyncResult(emptyList(), SyncError("NO_URL", 0))
        drain(manual = true, uploaded = uploaded)
      } catch (e: CancellationException) {
        0
      } catch (e: InterruptedException) {
        interrupted = true
        0
      } catch (e: Exception) {
        diag?.log("event=syncHalted error=${e.javaClass.simpleName}")
        0
      } catch (e: Error) {
        diag?.log("event=syncHalted error=${e.javaClass.simpleName}")
        onFatal(e)
        0
      }
    if (interrupted) Thread.currentThread().interrupt()
    return SyncResult(uploaded, failedStatus?.let { SyncError("SYNC_FAILED", it) })
  }

  /** Uploads until the queue is empty. Returns the failing status (0 for no response), or null when it ended cleanly. */
  private fun drain(manual: Boolean, uploaded: MutableList<String>): Int? {
    store.prune()
    while (true) {
      val cfg = config()
      if (cfg.url.isBlank()) return null
      if (!manual && !(cfg.autoSync && SyncTriggerGate.networkAllows(cfg, network.state()))) return null
      val claim = store.claim(UploadBody.chunkSize(cfg.batchSync, cfg.maxBatchSize), cfg.order, sessionId, clock())
      if (claim.records.isEmpty()) return null
      // Rpc bodies produced while the claim is held wait here and go out, in order, once it is destroyed or unlocked.
      val heldRpc = ArrayList<HttpResponse>()
      val attempt: Attempt
      try {
        attempt = upload(claim, cfg, uploaded, heldRpc)
        if (!attempt.emitted) emit(attempt, heldRpc)
      } finally {
        // The claim is destroyed or unlocked by now: the rpc hand-off runs outside the critical section.
        heldRpc.forEach { rpc.responseBody(it.status, it.body) }
      }
      if (!attempt.success) return attempt.status
    }
  }

  /** One `http` event for one attempt now; its body is queued on [heldRpc] for the rpc hook (see [drain]). */
  private fun emit(attempt: Attempt, heldRpc: MutableList<HttpResponse>) {
    val text = attempt.response?.body ?: ""
    events.http(HttpEvent(attempt.success, attempt.status, capText(redact(text))))
    attempt.response?.takeIf { it.status != 0 }?.let { heldRpc.add(it) }
  }

  /** Masks the tokens the authorization service knows, before the text can leave in an event. */
  private fun redact(text: String): String = auth?.let { SecretRedactor.redact(text, it.knownSecrets()) } ?: text

  /** [emitted]: the attempt's event went out and its rpc body is queued (a 401 that was refreshed after). */
  private class Attempt(val success: Boolean, val status: Int, val response: HttpResponse?, val emitted: Boolean = false)

  /**
   * The requests for one claim. Destroys the claim on success; unlocks it in every case (a no-op after destroy).
   * A 401 with refresh configured is refreshed after once per claim (a proactive refresh counts), then the claim's
   * rows are re-read and sent again; the 401 attempt itself emits its event right away and queues its rpc body on
   * [heldRpc] (decision 8 of slice 8.2: rpc bodies go out only after the claim is settled).
   */
  private fun upload(claim: UploadClaim, cfg: HttpSyncConfig, uploaded: MutableList<String>, heldRpc: MutableList<HttpResponse>): Attempt {
    try {
      var records = claim.records
      var body = bodyFor(records, cfg) ?: return Attempt(false, 0, null)
      val timeoutMs = timeoutOf(cfg)
      var refreshAttempted = auth?.refreshIfNeeded(timeoutMs) ?: false
      while (true) {
        val state = auth?.snapshot()
        val merged = UploadHeaders.merge(cfg.headers, diag)
        val headers = if (state == null) merged else AuthHeader.apply(merged, state.strategy, state.accessToken)
        EngineLog.info("sync") { "attempt count=${records.size}" }
        val response =
          try {
            send(cfg, headers, body)
          } catch (e: CancellationException) {
            throw e
          } catch (e: InterruptedException) {
            throw e
          } catch (e: Exception) {
            diag?.log("event=syncTransportError error=${e.javaClass.simpleName}")
            EngineLog.warning("sync") { "result status=0 count=${records.size} ok=false error=transport" }
            return Attempt(false, 0, null)
          }
        val ok = response.status in SUCCESS_STATUSES
        EngineLog.info("sync") { "result status=${response.status} count=${records.size} ok=$ok" }
        if (ok) {
          store.destroyClaim(claim.claimId)
          records.mapTo(uploaded) { it.recordJson }
          return Attempt(true, response.status, response)
        }
        val failed = Attempt(false, response.status, response)
        if (response.status != 401 || auth == null || state == null || refreshAttempted || !state.canRefresh) return failed
        refreshAttempted = true
        emit(failed, heldRpc)
        if (!auth.refreshAfter(state.accessToken, timeoutMs)) return Attempt(false, response.status, response, emitted = true)
        records = store.reloadClaim(claim.claimId).records
        // Every row was deleted while the token was refreshed: nothing is left to send.
        if (records.isEmpty()) return Attempt(true, response.status, response, emitted = true)
        body = bodyFor(records, cfg) ?: return Attempt(false, 0, null)
      }
    } finally {
      store.unlockClaim(claim.claimId)
    }
  }

  /** The request body for [records], or null (after a diagnostics line) when it cannot be built. */
  private fun bodyFor(records: List<ClaimedLocation>, cfg: HttpSyncConfig): String? {
    val built = UploadBody.build(records.map { it.payloadJson }, cfg.batchSync, cfg.rootProperty, cfg.params)
    if (built.body == null) diag?.log("event=syncBodyError code=${built.errorCode}")
    return built.body
  }

  private fun timeoutOf(cfg: HttpSyncConfig): Int = if (cfg.timeoutMs <= 0) DEFAULT_TIMEOUT_MS else cfg.timeoutMs

  /** Sends the request and follows 307 and 308 as [RedirectPolicy] allows. Returns the last response. */
  private fun send(cfg: HttpSyncConfig, headers: Map<String, String>, body: String): HttpResponse {
    val method = cfg.method.ifBlank { "POST" }
    val timeoutMs = timeoutOf(cfg)
    var url = cfg.url
    var hops = 0
    while (true) {
      val response = transport.send(method, url, headers, body, timeoutMs)
      if (response.status !in 300..399) return response
      when (val decision = RedirectPolicy.next(url, response.status, response.locationHeader, hops)) {
        is RedirectDecision.Follow -> {
          url = decision.url
          hops++
        }
        RedirectDecision.Fail -> return response
      }
    }
  }

  private companion object {
    val SUCCESS_STATUSES = setOf(200, 201, 204)
    const val DEFAULT_TIMEOUT_MS = 60_000
    const val MAX_TEXT_BYTES = 64 * 1024

    /** The longest prefix of [text] whose UTF-8 form fits in 64 KiB, never cutting a character. */
    fun capText(text: String): String {
      var bytes = 0
      var i = 0
      while (i < text.length) {
        val cp = text.codePointAt(i)
        val size =
          when {
            cp < 0x80 -> 1
            cp < 0x800 -> 2
            cp < 0x10000 -> 3
            else -> 4
          }
        if (bytes + size > MAX_TEXT_BYTES) return text.substring(0, i)
        bytes += size
        i += Character.charCount(cp)
      }
      return text
    }
  }
}
