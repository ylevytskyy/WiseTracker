package wisetracker.core

import java.util.concurrent.CancellationException
import java.util.concurrent.locks.ReentrantLock

/** The `authorization` config group, read as one snapshot. */
data class AuthState(
  val strategy: String = "JWT",
  val accessToken: String = "",
  val refreshToken: String = "",
  val refreshUrl: String = "",
  val refreshPayload: Map<String, String> = emptyMap(),
  val refreshHeaders: Map<String, String>? = null,
  val expires: Long = -1,
) {
  /** Refresh is configured when the URL, the refresh token and a payload are all set (decision 3). */
  val canRefresh: Boolean
    get() = !AuthText.isBlank(refreshUrl) && !AuthText.isBlank(refreshToken) && refreshPayload.isNotEmpty()

  companion object {
    /** Reads the group from a normalized config; a missing or malformed value reads as its default. */
    fun from(config: NormalizedConfig): AuthState {
      val d = AuthState()
      return AuthState(
        strategy = config.valueAt("authorization.strategy") as? String ?: d.strategy,
        accessToken = config.valueAt("authorization.accessToken") as? String ?: "",
        refreshToken = config.valueAt("authorization.refreshToken") as? String ?: "",
        refreshUrl = config.valueAt("authorization.refreshUrl") as? String ?: "",
        refreshPayload = strings(config.valueAt("authorization.refreshPayload")) ?: emptyMap(),
        refreshHeaders = strings(config.valueAt("authorization.refreshHeaders")),
        expires = (config.valueAt("authorization.expires") as? Number)?.toLong() ?: -1,
      )
    }

    private fun strings(value: Any?): Map<String, String>? {
      if (value !is Map<*, *>) return null
      val out = LinkedHashMap<String, String>()
      for ((k, v) in value) if (k is String && v is String) out[k] = v
      return out
    }
  }
}

/** Reads the authorization config and writes refreshed tokens back (the platform's encrypted store). */
interface AuthConfigPort {
  fun read(): AuthState

  /**
   * Stores the new tokens and expiry only if the stored access and refresh tokens still equal the expected ones
   * (full values), as one atomic step. Returns whether it wrote.
   */
  fun compareAndSwap(
    expectedAccessToken: String,
    expectedRefreshToken: String,
    accessToken: String,
    refreshToken: String,
    expiresAtSeconds: Long,
  ): Boolean
}

/** What the `authorization` event carries (decision 8). [response] is already redacted. */
data class AuthorizationEvent(val success: Boolean, val status: Int, val response: Any? = null, val error: String? = null)

fun interface AuthorizationEventSink {
  fun authorization(event: AuthorizationEvent)
}

/** Serializes refreshes. A platform may back it with a cross-process lock. */
interface RefreshLockPort {
  fun <T> withLock(block: () -> T): T
}

class InProcessRefreshLock : RefreshLockPort {
  private val lock = ReentrantLock()

  override fun <T> withLock(block: () -> T): T {
    lock.lock()
    try {
      return block()
    } finally {
      lock.unlock()
    }
  }
}

/** Masks secrets in diagnostics lines. The secrets are read each time, so a rotated token is covered too. */
class RedactingDiagSink(private val inner: DiagSink, private val secrets: () -> Collection<String>) : DiagSink {
  override fun log(line: String) {
    inner.log(SecretRedactor.redact(line, secrets()))
  }
}

/**
 * Refreshes the access token (slice 8.3). One refresh at a time ([lock]); the tokens it stores are written with a
 * compare-and-swap on the full values it started from, so a token the app set meanwhile is never overwritten.
 * [clockMs] is wall-clock time in Unix milliseconds. Nothing here logs or emits a token, a header value, a
 * payload or a response body.
 */
class AuthorizationService(
  private val config: AuthConfigPort,
  private val transport: HttpTransportPort,
  private val clockMs: () -> Long,
  private val events: AuthorizationEventSink,
  private val lock: RefreshLockPort = InProcessRefreshLock(),
  diag: DiagSink? = null,
) {
  private val seen = LinkedHashSet<String>()
  private val diag: DiagSink? = diag?.let { RedactingDiagSink(it) { knownSecrets() } }

  fun snapshot(): AuthState = config.read().also { remember(it) }

  private fun remember(state: AuthState) {
    remember(state.accessToken)
    remember(state.refreshToken)
    // Static refresh header and payload values may be credentials too (a client secret, an API key).
    for ((name, value) in state.refreshHeaders ?: emptyMap()) {
      if (name.lowercase(java.util.Locale.ROOT) !in BENIGN_HEADERS) rememberStatic(value)
    }
    for (value in state.refreshPayload.values) rememberStatic(value)
  }

  private fun rememberStatic(value: String) {
    if (value.length >= MIN_SECRET_VALUE && '{' !in value) remember(value)
  }

  /**
   * Refreshes first when the token is within [LEAD_SECONDS] of its expiry (decision 3). Returns whether a refresh
   * was attempted, not whether it worked: after a failure the caller still tries the old token.
   */
  fun refreshIfNeeded(timeoutMs: Int): Boolean {
    val state = snapshot()
    if (!state.canRefresh || state.expires <= 0) return false
    if (clockMs() / 1000 < state.expires - LEAD_SECONDS) return false
    refreshAfter(state.accessToken, timeoutMs)
    return true
  }

  /**
   * Refreshes after [rejectedToken] was refused. Returns whether the upload may be retried: a new token was saved,
   * or the app's own newer token is in place. The cancellation and interrupt of the sync worker pass through.
   */
  fun refreshAfter(rejectedToken: String, timeoutMs: Int): Boolean =
    lock.withLock {
      val before = snapshot()
      // Someone (the app, or an earlier refresh) already replaced the rejected token.
      if (before.accessToken != rejectedToken) return@withLock !AuthText.isBlank(before.accessToken)
      if (!before.canRefresh) return@withLock false
      val request =
        RefreshRequestBuilder.build(before.refreshUrl, before.refreshHeaders, before.refreshPayload, before.accessToken, before.refreshToken)
      val response =
        try {
          transport.send("POST", request.url, request.headers, request.body, timeoutMs)
        } catch (e: CancellationException) {
          throw e
        } catch (e: InterruptedException) {
          throw e
        } catch (e: Exception) {
          HttpResponse(0)
        }
      val status = response.status
      val failure =
        when {
          status == 0 -> "NETWORK"
          status in 300..399 -> "REDIRECT_REFUSED"
          status !in 200..299 -> "HTTP_$status"
          else -> null
        }
      if (failure != null) {
        emit(AuthorizationEvent(false, status, null, failure))
        return@withLock false
      }
      val parsed =
        try {
          StrictJson.parse(response.body)
        } catch (_: PayloadJsonException) {
          NOT_JSON
        }
      val tokens = if (parsed === NOT_JSON) ExtractedTokens(null, null, null) else TokenExtractor.extract(parsed, clockMs() / 1000)
      tokens.accessToken?.let { remember(it) }
      tokens.refreshToken?.let { remember(it) }
      val redacted = if (parsed === NOT_JSON) null else SecretRedactor.redactResponse(parsed, knownSecrets())
      val newAccess = tokens.accessToken
      if (newAccess == null) {
        emit(AuthorizationEvent(true, status, redacted, "NO_TOKEN"))
        return@withLock false
      }
      val kept =
        try {
          config.compareAndSwap(
            before.accessToken,
            before.refreshToken,
            newAccess,
            tokens.refreshToken ?: before.refreshToken,
            tokens.expiresAtSeconds ?: -1,
          )
        } catch (e: CancellationException) {
          throw e
        } catch (e: InterruptedException) {
          throw e
        } catch (e: Exception) {
          diag?.log("event=authSaveFailed error=${e.javaClass.simpleName}")
          false
        }
      emit(AuthorizationEvent(true, status, redacted, null))
      if (kept) return@withLock true
      // The app changed the tokens meanwhile; its newer token wins.
      val current = config.read().accessToken
      current != rejectedToken && !AuthText.isBlank(current)
    }

  /** Every secret this service has seen, for masking text: tokens now and before, and static refresh header and payload values of 8 or more characters. */
  fun knownSecrets(): List<String> = synchronized(seen) { seen.toList() }

  private fun emit(event: AuthorizationEvent) {
    diag?.log("event=authRefresh success=${event.success} status=${event.status} error=${event.error ?: "none"}")
    events.authorization(event)
  }

  private fun remember(secret: String) {
    if (AuthText.isBlank(secret)) return
    synchronized(seen) {
      seen.add(secret)
      while (seen.size > MAX_SEEN) seen.remove(seen.first())
    }
  }

  private companion object {
    const val LEAD_SECONDS = 60L
    const val MIN_SECRET_VALUE = 8
    const val MAX_SEEN = 32
    val BENIGN_HEADERS = setOf("content-type", "accept", "user-agent")
    val NOT_JSON = Any()
  }
}
