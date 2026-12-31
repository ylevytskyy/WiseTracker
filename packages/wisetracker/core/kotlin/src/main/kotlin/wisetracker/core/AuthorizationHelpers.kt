package wisetracker.core

import java.util.Locale

/** Plain-text rules the authorization helpers share. ASCII only, so both languages agree. */
internal object AuthText {
  fun isBlank(s: String): Boolean = s.all { it == ' ' || it == '\t' || it == '\r' || it == '\n' }

  fun trim(s: String): String = s.trim { it == ' ' || it == '\t' || it == '\r' || it == '\n' }

  /** A plain decimal number: digits with an optional fraction and exponent. No hex, no "f" or "d" suffix. */
  private val NUMBER = Regex("^[+-]?([0-9]+(\\.[0-9]+)?|\\.[0-9]+)([eE][+-]?[0-9]+)?$")

  fun numberFromText(s: String): Double? {
    val t = trim(s)
    return if (NUMBER.matches(t)) t.toDoubleOrNull() else null
  }

  /** Replaces each `{name}` of [values] in one pass, so a value that holds a placeholder is never expanded again. */
  fun fill(text: String, values: Map<String, String>): String {
    if ('{' !in text) return text
    val sb = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
      if (text[i] == '{') {
        val hit = values.entries.firstOrNull { text.startsWith("{${it.key}}", i) }
        if (hit != null) {
          sb.append(hit.value)
          i += hit.key.length + 2
          continue
        }
      }
      sb.append(text[i])
      i++
    }
    return sb.toString()
  }
}

data class ExtractedTokens(val accessToken: String?, val refreshToken: String?, val expiresAtSeconds: Long?)

/**
 * Finds the tokens and the expiry in a refresh response (slice 8.3, decision 6). Pure. For each wanted key, in
 * priority order, the response is searched depth-first (an object before its members, members in sorted key
 * order, array elements in order) down to [MAX_DEPTH]; the first usable value wins.
 */
object TokenExtractor {
  const val MAX_DEPTH = 8
  private val ACCESS_KEYS = listOf("accessToken", "access_token", "token", "id_token", "jwt")
  private val REFRESH_KEYS = listOf("refreshToken", "refresh_token")
  private val ABSOLUTE_EXPIRY_KEYS = listOf("expires", "expiresAt", "expires_at", "exp")
  private const val RELATIVE_EXPIRY_KEY = "expires_in"
  private const val UNIX_TIME_FLOOR = 1_000_000_000.0
  private const val MAX_SECONDS = 9.0e15

  /** [body] is the response text. Anything that is not JSON gives no tokens. */
  fun extractFromText(body: String, nowSeconds: Long): ExtractedTokens {
    val json =
      try {
        StrictJson.parse(body)
      } catch (_: PayloadJsonException) {
        return ExtractedTokens(null, null, null)
      }
    return extract(json, nowSeconds)
  }

  /** [json] is a parsed response (maps, lists, strings, numbers, booleans, null). */
  fun extract(json: Any?, nowSeconds: Long): ExtractedTokens {
    val access = firstOf(ACCESS_KEYS) { find(json, it, ::tokenText) }
    val refresh = firstOf(REFRESH_KEYS) { find(json, it, ::tokenText) }
    val relative = find(json, RELATIVE_EXPIRY_KEY, ::expiryNumber)?.let { nowSeconds + it.toLong() }
    val expiresAt =
      relative
        ?: firstOf(ABSOLUTE_EXPIRY_KEYS) { key ->
          find(json, key, ::expiryNumber)?.let { if (it < UNIX_TIME_FLOOR) nowSeconds + it.toLong() else it.toLong() }
        }
    return ExtractedTokens(access, refresh, expiresAt)
  }

  private fun <T : Any> firstOf(keys: List<String>, search: (String) -> T?): T? {
    for (key in keys) search(key)?.let { return it }
    return null
  }

  private fun tokenText(v: Any?): String? = (v as? String)?.takeIf { !AuthText.isBlank(it) }

  private fun expiryNumber(v: Any?): Double? {
    val d =
      when (v) {
        is Long -> v.toDouble()
        is Int -> v.toDouble()
        is Double -> v
        is String -> AuthText.numberFromText(v)
        else -> null
      } ?: return null
    return d.takeIf { it.isFinite() && Math.abs(it) < MAX_SECONDS }
  }

  private fun <T : Any> find(node: Any?, key: String, pick: (Any?) -> T?, depth: Int = 0): T? {
    if (depth > MAX_DEPTH) return null
    when (node) {
      is Map<*, *> -> {
        if (node.containsKey(key)) pick(node[key])?.let { return it }
        for (name in node.keys.filterIsInstance<String>().sorted()) find(node[name], key, pick, depth + 1)?.let { return it }
      }
      is List<*> -> for (element in node) find(element, key, pick, depth + 1)?.let { return it }
    }
    return null
  }
}

data class RefreshRequest(val url: String, val headers: Map<String, String>, val body: String, val json: Boolean)

/** Builds the refresh POST (decision 5). Pure. */
object RefreshRequestBuilder {
  private const val FORM = "application/x-www-form-urlencoded"

  fun build(
    refreshUrl: String,
    refreshHeaders: Map<String, String>?,
    refreshPayload: Map<String, String>,
    accessToken: String,
    refreshToken: String,
  ): RefreshRequest {
    val tokens = mapOf("accessToken" to accessToken, "refreshToken" to refreshToken)
    val headers = LinkedHashMap<String, String>()
    for ((name, value) in refreshHeaders ?: mapOf("Authorization" to "Bearer {accessToken}")) {
      headers[name] = AuthText.fill(value, tokens)
    }
    val contentType = headers.entries.firstOrNull { it.key.lowercase(Locale.ROOT) == "content-type" }?.value
    val json = contentType != null && AuthText.trim(contentType.substringBefore(';')).lowercase(Locale.ROOT) == "application/json"
    if (contentType == null) headers["Content-Type"] = FORM
    val payload = refreshPayload.mapValues { AuthText.fill(it.value, mapOf("refreshToken" to refreshToken)) }
    val body = if (json) JsonText.write(payload) else formEncode(payload)
    return RefreshRequest(refreshUrl, headers, body, json)
  }

  private fun formEncode(fields: Map<String, String>): String =
    fields.entries.sortedBy { it.key }.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }

  /** application/x-www-form-urlencoded: letters, digits and - . _ ~ stay, a space is +, every other UTF-8 byte is %XX. */
  private fun encode(s: String): String {
    val sb = StringBuilder()
    for (b in s.toByteArray(Charsets.UTF_8)) {
      val c = b.toInt() and 0xff
      when {
        c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code || c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code ->
          sb.append(c.toChar())
        c == ' '.code -> sb.append('+')
        else -> sb.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 15])
      }
    }
    return sb.toString()
  }
}

/** The upload `Authorization` header (decision 2). Pure. */
object AuthHeader {
  /** With a non-blank [accessToken], [headers] without any `Authorization` (any case) plus ours; otherwise [headers] unchanged. */
  fun apply(headers: Map<String, String>, strategy: String, accessToken: String): Map<String, String> {
    if (AuthText.isBlank(accessToken)) return headers
    val out = LinkedHashMap<String, String>()
    for ((name, value) in headers) if (name.lowercase(Locale.ROOT) != "authorization") out[name] = value
    out["Authorization"] = if (strategy.uppercase(Locale.ROOT) == "SAS") accessToken else "Bearer $accessToken"
    return out
  }
}

/** Masks known secrets in text before it is logged or emitted (decision 9). Pure. */
object SecretRedactor {
  const val MARKER = "[REDACTED]"

  /**
   * Replaces every occurrence of each non-empty secret, whole (never a prefix), in one pass; at a position the longest
   * match wins. Besides the exact text a secret is also found in its encoded forms, each character on its own either
   * plain or encoded: JSON (`\"`, `\\`, `\/`, `\b \f \n \r \t`, `\uXXXX` per UTF-16 unit) and form or percent
   * encoding (`%XX` per UTF-8 byte, a space as `+`). Hex digits match in either case; other characters match exactly.
   */
  fun redact(text: String, secrets: Collection<String>): String {
    val live = secrets.filter { it.isNotEmpty() }.distinct()
    if (live.isEmpty() || text.isEmpty()) return text
    val firsts = live.map { it[0] }.toSet()
    val compiled = live.map { Compiled(steps(it, json = true), steps(it, json = false)) }
    val sb = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
      var end = -1
      val c = text[i]
      // Only a plain first character, an escape start (\ or %) or a plus (an encoded space) can begin a match.
      if (c in firsts || c == '\\' || c == '%' || c == '+') {
        for (secret in compiled) {
          end = maxOf(end, matchEnd(text, i, secret.json), matchEnd(text, i, secret.percent))
        }
      }
      if (end > i) {
        sb.append(MARKER)
        i = end
      } else {
        sb.append(text[i])
        i++
      }
    }
    return sb.toString()
  }

  /** One character of a secret as the alternatives that match it (plain or escaped) and its case-insensitive hex escape. */
  private class Step(val fixed: List<String>, val hex: String)

  private class Compiled(val json: List<Step>, val percent: List<Step>)

  /** The steps of [secret] for the JSON or the percent family, built once per call instead of once per text position. */
  private fun steps(secret: String, json: Boolean): List<Step> {
    val out = ArrayList<Step>(secret.length)
    var k = 0
    while (k < secret.length) {
      val unit = if (json) secret[k].toString() else secret.substring(k, secret.offsetByCodePoints(k, 1))
      out.add(Step(alternatives(unit, json), hexAlternatives(unit, json).single()))
      k += unit.length
    }
    return out
  }

  /** The end of the longest match of a secret's [steps] that starts at [start], or -1. */
  private fun matchEnd(text: String, start: Int, steps: List<Step>): Int {
    var positions = IntArray(4)
    var count = 1
    positions[0] = start
    var next = IntArray(4)
    for (step in steps) {
      if (count == 0) break
      var nextCount = 0
      fun add(v: Int) {
        for (j in 0 until nextCount) if (next[j] == v) return
        if (nextCount == next.size) next = next.copyOf(nextCount * 2)
        next[nextCount++] = v
      }
      for (j in 0 until count) {
        val p = positions[j]
        for (alt in step.fixed) if (matchesAt(text, p, alt)) add(p + alt.length)
        // A hex escape matches in either case, so it is compared apart from the fixed alternatives.
        val len = matchHex(text, p, step.hex)
        if (len > 0) add(p + len)
      }
      val swap = positions
      positions = next
      next = swap
      count = nextCount
    }
    if (count == 0) return -1
    var best = positions[0]
    for (j in 1 until count) if (positions[j] > best) best = positions[j]
    return best
  }

  private fun matchesAt(text: String, at: Int, alt: String): Boolean = text.startsWith(alt, at)

  private fun alternatives(unit: String, json: Boolean): List<String> {
    val c = unit[0]
    if (!json) return if (c == ' ') listOf(unit, "+") else listOf(unit)
    val named =
      when (c) {
        '"', '\\', '/' -> "\\$c"
        '\b' -> "\\b"
        '\u000C' -> "\\f"
        '\n' -> "\\n"
        '\r' -> "\\r"
        '\t' -> "\\t"
        else -> null
      }
    return if (named == null) listOf(unit) else listOf(unit, named)
  }

  /** Escape shapes whose hex digits compare without regard to case: `\uXXXX` or `%XX` per UTF-8 byte. */
  private fun hexAlternatives(unit: String, json: Boolean): List<String> =
    if (json) {
      listOf("\\u" + "%04x".format(unit[0].code))
    } else {
      listOf(unit.toByteArray(Charsets.UTF_8).joinToString("") { "%" + "%02x".format(it.toInt() and 0xff) })
    }

  /** The length of [alt] when it matches at [at] ignoring the case of hex digits; escapes carry only hex letters. */
  private fun matchHex(text: String, at: Int, alt: String): Int =
    if (text.regionMatches(at, alt, 0, alt.length, ignoreCase = true)) alt.length else 0

  /**
   * A parsed refresh response for the `authorization` event: every string under a token-like key (a key whose letters
   * and digits, in lower case, contain token, jwt, secret, password or authorization) becomes the marker, at any
   * depth below it; any other string has the [secrets] masked.
   */
  fun redactResponse(json: Any?, secrets: Collection<String>, underSecretKey: Boolean = false): Any? =
    when (json) {
      is String -> if (underSecretKey) MARKER else redact(json, secrets)
      is Map<*, *> -> {
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in json) if (k is String) out[k] = redactResponse(v, secrets, underSecretKey || isSecretKey(k))
        out
      }
      is List<*> -> json.map { redactResponse(it, secrets, underSecretKey) }
      else -> json
    }

  private fun isSecretKey(key: String): Boolean {
    val plain = key.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
    return listOf("token", "jwt", "secret", "password", "authorization").any { it in plain }
  }
}
