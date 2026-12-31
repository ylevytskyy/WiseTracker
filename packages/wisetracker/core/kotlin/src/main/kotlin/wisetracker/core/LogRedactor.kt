package wisetracker.core

/**
 * Masks secrets and coordinates in a log line before it is stored. The rules are the shared fixture
 * `shared-tests/logger-redaction`; the iOS twin (`LogRedactor.swift`) gives the same output for every case there.
 *
 * Coordinates are dropped, not rounded: a latitude/longitude pair becomes `[coords]`, a value named lat, lng, latitude
 * or longitude becomes `[redacted]`. Distances, accuracies, counts and statuses are not coordinates and stay.
 */
object LogRedactor {
  const val MARKER = "[redacted]"

  private class Rule(pattern: String, val replacement: String) {
    val regex = Regex(pattern)
  }

  private val beforeOpaque =
    listOf(
      // user:password@ in a URL (any scheme), then the query string of an http(s) or ws(s) URL (SAS signatures and the like).
      Rule("""(?i)\b([a-z][a-z0-9+.-]*://)[^/\s@]+@""", "\$1"),
      Rule("""(?i)((?:https?|wss?)://[^\s?#]*)\?[^\s]*""", "\$1?[redacted]"),
      // Cookie headers hold several pairs: mask to the end of the line.
      Rule("""(?i)\b(cookie|set-cookie)(["']?\s*[:=]\s*)[^\r\n]*""", "\$1\$2[redacted]"),
      // Auth headers, with an optional scheme word.
      Rule(
        """(?i)\b(authorization|proxy-authorization|x-api-key|x-auth-token|x-access-token)(["']?\s*[:=]\s*["']?)(?:(?:bearer|basic|digest|token|sas|jwt)\s+)?[^\s,;&"'}]+""",
        "\$1\$2[redacted]",
      ),
      // A refresh request body or its headers: the rest of the line.
      Rule("""(?i)\b(refresh_?(?:payload|body|headers|request))(["']?\s*[:=]\s*)[^\r\n]*""", "\$1\$2[redacted]"),
      // A bearer token anywhere.
      Rule("""(?i)\b(bearer)\s+[A-Za-z0-9._~+/=-]{3,}""", "\$1 [redacted]"),
      // key=value or "key":"value" for token-like keys. The key and its quotes may be JSON-escaped (\"), the separator
      // percent-encoded (%3D, %3A), and an unquoted value ends at a percent-encoded ampersand (%26).
      Rule(
        """(?i)(\\?["']?[A-Za-z_.-]*(?:token|secret|password|passwd|pwd|api[_-]?key|credential)\\?["']?\s*(?:[:=]|%3[AD])\s*)(\\?"[^"]*"|'[^']*'|(?:(?!%26)[^\s,;&}"'])+)""",
        "\$1[redacted]",
      ),
      // pass and passphrase only as a whole key, so bypass or compass stay.
      Rule(
        """(?i)((?<![A-Za-z0-9_])\\?["']?pass(?:phrase)?\\?["']?\s*(?:[:=]|%3[AD])\s*)(\\?"[^"]*"|'[^']*'|(?:(?!%26)[^\s,;&}"'])+)""",
        "\$1[redacted]",
      ),
      // A bare signature parameter outside a URL.
      Rule("""(?i)((?<![A-Za-z0-9_])(?:sig|signature)\s*(?:=|%3D)\s*)(?:(?!%26)[^\s,;&}"'])+""", "\$1[redacted]"),
      Rule("""\beyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]*""", "[redacted]"),
    )

  private val afterOpaque =
    listOf(
      // lat=1.5, "lat":"1.5", lat%3D1.5 (a signed number, optionally quoted or JSON-escaped).
      Rule(
        """(?i)\b(lat|latitude|lng|lon|long|longitude)\b(\\?["']?\s*(?:[:=]|%3[AD])\s*)(?:\\?["'])?[+-]?\d+(?:\.\d+)?(?:\\?["'])?""",
        "\$1\$2[redacted]",
      ),
      // "lat 1.2345": only with decimals, so "lat 5" stays.
      Rule("""(?i)\b(lat|latitude|lng|lon|longitude)(\s+)[+-]?\d+\.\d{3,}""", "\$1\$2[redacted]"),
      // A pair separated by a comma or semicolon (3 or more decimals each), or by space only (4 or more, so
      // "12.345 5.678" stays).
      Rule("""(?<![\d.])[+-]?\d{1,3}\.\d{3,}\s*[,;]\s*[+-]?\d{1,3}\.\d{3,}(?!\d)""", "[coords]"),
      Rule("""(?<![\d.])[+-]?\d{1,2}\.\d{4,}\s+[+-]?\d{1,3}\.\d{4,}(?!\d)""", "[coords]"),
    )

  /** 32 or more token characters with a letter and a digit, and not a UUID. */
  private val opaque = Regex("""[A-Za-z0-9_+/=-]{32,}""")
  private val uuid = Regex("""^[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}$""")

  fun redact(text: String): String {
    var out = text
    for (rule in beforeOpaque) out = rule.regex.replace(out, rule.replacement)
    out = maskOpaque(out)
    for (rule in afterOpaque) out = rule.regex.replace(out, rule.replacement)
    return out
  }

  private fun maskOpaque(text: String): String =
    opaque.replace(text) { match ->
      val candidate = match.value
      val mask = candidate.any { it.isDigit() } && candidate.any { it.isLetter() } && !uuid.matches(candidate)
      if (mask) MARKER else candidate
    }
}
