package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.fail

/**
 * Token values never go into a failure message: [same] reports only [what] differs. Use it for anything that
 * holds a token, an Authorization value, a payload or a body.
 */
fun same(what: String, expected: Any?, actual: Any?) {
  if (expected != actual) fail("$what differs (values not shown)")
}

fun isTrue(what: String, condition: Boolean) {
  if (!condition) fail("$what is false")
}

const val REFRESH_URL = "https://auth.example.com/oauth/refresh"

fun authState(
  access: String = "AT-old",
  refresh: String = "RT-old",
  expires: Long = -1,
  strategy: String = "JWT",
  url: String = REFRESH_URL,
  payload: Map<String, String> = mapOf("refresh_token" to "{refreshToken}"),
  headers: Map<String, String>? = null,
) = AuthState(strategy, access, refresh, url, payload, headers, expires)

/** In-memory authorization config with a real compare-and-swap. */
class FakeAuthConfig(@Volatile var state: AuthState) : AuthConfigPort {
  class Write(val access: String, val refresh: String, val expiresAt: Long)

  val writes = CopyOnWriteArrayList<Write>()
  @Volatile var casFailure: Throwable? = null
  @Volatile var order: MutableList<String>? = null

  override fun read(): AuthState = state

  @Synchronized
  override fun compareAndSwap(
    expectedAccessToken: String,
    expectedRefreshToken: String,
    accessToken: String,
    refreshToken: String,
    expiresAtSeconds: Long,
  ): Boolean {
    casFailure?.let { throw it }
    if (state.accessToken != expectedAccessToken || state.refreshToken != expectedRefreshToken) return false
    state = state.copy(accessToken = accessToken, refreshToken = refreshToken, expires = expiresAtSeconds)
    writes.add(Write(accessToken, refreshToken, expiresAtSeconds))
    order?.add("save")
    return true
  }
}

class SentRequest(val method: String, val url: String, val headers: Map<String, String>, val body: String, val timeoutMs: Int)

/** A scripted transport. A Throwable in the script is thrown; after the script every call answers 200. */
class ScriptedTransport : HttpTransportPort {
  val requests = CopyOnWriteArrayList<SentRequest>()
  private val script = ConcurrentLinkedQueue<Any>()
  @Volatile var handler: ((SentRequest) -> HttpResponse)? = null
  @Volatile var order: MutableList<String>? = null

  fun script(vararg items: Any) {
    items.forEach { script.add(it) }
  }

  override fun send(method: String, url: String, headers: Map<String, String>, body: String, timeoutMs: Int): HttpResponse {
    val sent = SentRequest(method, url, headers, body, timeoutMs)
    requests.add(sent)
    order?.add("send:$url")
    handler?.let { return it(sent) }
    val item = script.poll() ?: return HttpResponse(200)
    if (item is Throwable) throw item
    return item as HttpResponse
  }
}

class AuthEvents : AuthorizationEventSink {
  val list = CopyOnWriteArrayList<AuthorizationEvent>()
  @Volatile var order: MutableList<String>? = null

  override fun authorization(event: AuthorizationEvent) {
    list.add(event)
    order?.add("auth:${event.success}")
  }
}

class CapturingDiag : DiagSink {
  val lines = CopyOnWriteArrayList<String>()

  override fun log(line: String) {
    lines.add(line)
  }
}
