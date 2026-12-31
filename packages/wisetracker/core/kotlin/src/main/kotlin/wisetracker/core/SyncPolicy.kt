package wisetracker.core

import java.util.Locale

/** Why a sync check is asked for. MANUAL is the JS sync() call; every other value is automatic. */
enum class SyncTrigger(val bypassThreshold: Boolean = false) {
  NEW_RECORD,
  MOTION_CHANGE(bypassThreshold = true),
  APP_RESUME,
  APP_PAUSE,
  BOOT,
  HEARTBEAT,
  CONNECTIVITY_RESTORED,
  BACKGROUND_FETCH,
  FIRST_READY,
  MANUAL;

  /** The trigger that stands for this one and a later one: the threshold bypass sticks. */
  fun merge(other: SyncTrigger): SyncTrigger = if (bypassThreshold) this else other
}

data class NetworkState(val connected: Boolean, val onWifi: Boolean)

/** The http settings one sync check reads. A drain takes a fresh snapshot before each request. */
data class HttpSyncConfig(
  val url: String = "",
  val method: String = "POST",
  val autoSync: Boolean = true,
  val autoSyncThreshold: Int = 0,
  val batchSync: Boolean = false,
  val maxBatchSize: Int = -1,
  val timeoutMs: Int = 60000,
  val headers: Map<String, Any?> = emptyMap(),
  val params: Map<String, Any?> = emptyMap(),
  val rootProperty: String = "location",
  val disableAutoSyncOnCellular: Boolean = false,
  val order: SortOrder = SortOrder.ASC,
)

sealed interface RedirectDecision {
  data class Follow(val url: String) : RedirectDecision

  data object Fail : RedirectDecision
}

/**
 * Decides whether a 307 or 308 response is followed. Only the same host (case-insensitive, any port) is
 * followed, never from HTTPS to HTTP, at most [MAX_REDIRECTS] times per request. Everything else fails.
 */
object RedirectPolicy {
  const val MAX_REDIRECTS = 20

  /** [hops] is the number of redirects already followed for this request. */
  fun next(currentUrl: String, status: Int, location: String?, hops: Int): RedirectDecision {
    if (status != 307 && status != 308) return RedirectDecision.Fail
    if (hops >= MAX_REDIRECTS) return RedirectDecision.Fail
    val text = location?.trim() ?: return RedirectDecision.Fail
    if (text.isEmpty() || !isWellFormed(text)) return RedirectDecision.Fail
    val current = Uri.parse(currentUrl) ?: return RedirectDecision.Fail
    val ref = Uri.parse(text) ?: return RedirectDecision.Fail
    // Absolute and network-path references with dot segments fail, as in the Swift core, which does not normalize them.
    if ((ref.scheme != null || ref.authority != null) && hasDotSegment(ref.path)) return RedirectDecision.Fail
    val target = current.resolve(ref)
    if (!authorityIsUnambiguous(current.authority) || !authorityIsUnambiguous(target.authority)) return RedirectDecision.Fail
    val currentScheme = current.scheme?.lowercase(Locale.ROOT)
    val targetScheme = target.scheme?.lowercase(Locale.ROOT)
    val currentHost = current.host()?.lowercase(Locale.ROOT)
    val targetHost = target.host()?.lowercase(Locale.ROOT)
    return when {
      currentScheme != "http" && currentScheme != "https" -> RedirectDecision.Fail
      targetScheme != "http" && targetScheme != "https" -> RedirectDecision.Fail
      currentHost.isNullOrEmpty() || currentHost != targetHost -> RedirectDecision.Fail
      currentScheme == "https" && targetScheme == "http" -> RedirectDecision.Fail
      else -> RedirectDecision.Follow(target.toString())
    }
  }

  /**
   * A URI reference split and resolved as RFC 3986 sections 3, 5.2 and 5.3 say, so a query-only reference keeps the
   * path and a host may hold any registered-name character (an underscore too), as in the Swift core.
   */
  private class Uri(
    val scheme: String?,
    val authority: String?,
    val path: String,
    val query: String?,
    val fragment: String?,
  ) {
    /** The host: the authority without userinfo and port; an IP literal keeps its brackets. */
    fun host(): String? {
      val auth = authority ?: return null
      val hostPort = auth.substringAfterLast('@')
      return if (hostPort.startsWith("[")) hostPort.substringBefore(']') + "]" else hostPort.substringBefore(':')
    }

    fun resolve(ref: Uri): Uri {
      if (ref.scheme != null) return Uri(ref.scheme, ref.authority, removeDotSegments(ref.path), ref.query, ref.fragment)
      if (ref.authority != null) return Uri(scheme, ref.authority, removeDotSegments(ref.path), ref.query, ref.fragment)
      if (ref.path.isEmpty()) return Uri(scheme, authority, path, ref.query ?: query, ref.fragment)
      val merged =
        when {
          ref.path.startsWith("/") -> ref.path
          authority != null && path.isEmpty() -> "/" + ref.path
          else -> path.substring(0, path.lastIndexOf('/') + 1) + ref.path
        }
      return Uri(scheme, authority, removeDotSegments(merged), ref.query, ref.fragment)
    }

    override fun toString(): String = buildString {
      if (scheme != null) append(scheme).append(':')
      if (authority != null) append("//").append(authority)
      append(path)
      if (query != null) append('?').append(query)
      if (fragment != null) append('#').append(fragment)
    }

    companion object {
      private val SPLIT = Regex("^(?:([^:/?#]+):)?(?://([^/?#]*))?([^?#]*)(?:\\?([^#]*))?(?:#(.*))?$", RegexOption.DOT_MATCHES_ALL)

      /** Null when [text] is not a URI reference: a scheme must start with a letter. */
      fun parse(text: String): Uri? {
        val m = SPLIT.matchEntire(text) ?: return null
        val scheme = m.groups[1]?.value
        if (scheme != null && !scheme[0].isLetter()) return null
        return Uri(scheme, m.groups[2]?.value, m.groups[3]!!.value, m.groups[4]?.value, m.groups[5]?.value)
      }

      private fun removeDotSegments(path: String): String {
        val out = ArrayList<String>()
        val parts = path.split('/')
        for ((i, part) in parts.withIndex()) {
          val last = i == parts.lastIndex
          when (part) {
            "." -> if (last) out.add("")
            ".." -> {
              if (out.size > 1) out.removeAt(out.lastIndex)
              if (last) out.add("")
            }
            else -> out.add(part)
          }
        }
        return out.joinToString("/")
      }
    }
  }

  private fun hasDotSegment(path: String): Boolean = path.split('/').any { it == "." || it == ".." }

  /**
   * An authority other readers could take differently fails: any userinfo ('@'), a '%' in the host, a port that is
   * not all digits (or a second colon), or anything after an IP literal that is not a numeric port.
   */
  private fun authorityIsUnambiguous(authority: String?): Boolean {
    if (authority == null) return true
    if ('@' in authority) return false
    val host: String
    val port: String?
    if (authority.startsWith("[")) {
      val close = authority.indexOf(']')
      if (close < 0) return false
      host = authority.substring(0, close + 1)
      val rest = authority.substring(close + 1)
      if (rest.isEmpty()) port = null else if (rest[0] == ':') port = rest.substring(1) else return false
    } else {
      host = authority.substringBefore(':')
      port = if (':' in authority) authority.substringAfter(':') else null
    }
    if ('%' in host) return false
    return port == null || (port.isNotEmpty() && port.all { it in '0'..'9' })
  }

  /** Plain ASCII, no controls, no characters a URL may not contain, every percent followed by two hex digits. */
  private fun isWellFormed(text: String): Boolean {
    var i = 0
    while (i < text.length) {
      val c = text[i]
      if (c.code <= 0x20 || c.code >= 0x7f || c in "\"<>\\^`{|}") return false
      if (c == '%' && (i + 2 >= text.length || !isHex(text[i + 1]) || !isHex(text[i + 2]))) return false
      i++
    }
    return true
  }

  private fun isHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
}

object SyncTriggerGate {
  /**
   * Whether a check for [trigger] may start a drain. Manual always may. An automatic trigger needs autoSync, a
   * non-blank URL and the network rule; and the threshold, except for motionchange. A threshold of 0 or less
   * means none. [uploadableCount] is the number of unlocked rows with a payload.
   */
  fun allowed(trigger: SyncTrigger, config: HttpSyncConfig, network: NetworkState, uploadableCount: Int): Boolean {
    if (trigger == SyncTrigger.MANUAL) return true
    if (!config.autoSync || config.url.isBlank()) return false
    if (!networkAllows(config, network)) return false
    return trigger.bypassThreshold || config.autoSyncThreshold <= 0 || uploadableCount >= config.autoSyncThreshold
  }

  /** No connection blocks automatic sync; with disableAutoSyncOnCellular it also needs Wi-Fi. */
  fun networkAllows(config: HttpSyncConfig, network: NetworkState): Boolean =
    network.connected && (!config.disableAutoSyncOnCellular || network.onWifi)
}
