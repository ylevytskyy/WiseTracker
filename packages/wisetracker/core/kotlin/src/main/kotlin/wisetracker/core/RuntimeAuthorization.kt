package wisetracker.core

import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * [AuthConfigPort] over the runtime: reads the committed config and swaps tokens on the runtime queue. The sync
 * worker blocks here for at most [timeoutMs]; the runtime queue never waits on the sync worker, so this cannot
 * deadlock. A timeout or failure throws; the authorization service treats a thrown swap as not saved.
 */
class RuntimeAuthConfigPort(
  private val runtime: TrackingRuntimeCore,
  private val timeoutMs: Long = 10_000,
) : AuthConfigPort {
  override fun read(): AuthState = AuthState.from(runtime.currentConfig)

  override fun compareAndSwap(
    expectedAccessToken: String,
    expectedRefreshToken: String,
    accessToken: String,
    refreshToken: String,
    expiresAtSeconds: Long,
  ): Boolean =
    try {
      runtime
        .compareAndSwapAuthorization(expectedAccessToken, expectedRefreshToken, accessToken, refreshToken, expiresAtSeconds)
        .get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: ExecutionException) {
      // The cause text could carry config values; keep only its type.
      throw IllegalStateException("authorization swap failed: ${(e.cause ?: e).javaClass.simpleName}")
    }
}

object AuthorizationEvents {
  /** The `authorization` event payload: success and status always, response and error only when present. */
  fun payload(event: AuthorizationEvent): Map<String, Any?> {
    val out = LinkedHashMap<String, Any?>()
    out["success"] = event.success
    out["status"] = event.status
    event.response?.let { out["response"] = it }
    event.error?.let { out["error"] = it }
    return out
  }
}
