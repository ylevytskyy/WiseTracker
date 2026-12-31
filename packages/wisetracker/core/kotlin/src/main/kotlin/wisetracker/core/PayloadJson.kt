package wisetracker.core

/**
 * Strict JSON reading and writing for upload payloads. Same rules as the Swift PayloadJson.swift.
 * Errors carry only a position, never any of the text being read.
 */
internal class PayloadJsonException(val reason: String) : Exception(reason)

internal object StrictJson {
  const val MAX_DEPTH = 100

  /** Objects become LinkedHashMap, arrays List, integers Long, other numbers Double. */
  fun parse(text: String): Any? {
    val p = Parser(text)
    p.skipWs()
    val value = p.value(0)
    p.skipWs()
    if (p.i != text.length) p.fail()
    return value
  }

  private class Parser(val s: String) {
    var i = 0

    fun fail(): Nothing = throw PayloadJsonException("invalid JSON at position $i")

    fun skipWs() {
      while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
    }

    fun value(depth: Int): Any? {
      if (depth > MAX_DEPTH) throw PayloadJsonException("JSON nested deeper than $MAX_DEPTH at position $i")
      if (i >= s.length) fail()
      return when (val c = s[i]) {
        '{' -> obj(depth)
        '[' -> arr(depth)
        '"' -> str()
        't' -> literal("true", true)
        'f' -> literal("false", false)
        'n' -> literal("null", null)
        else -> if (c == '-' || c in '0'..'9') num() else fail()
      }
    }

    fun literal(word: String, v: Any?): Any? {
      if (!s.startsWith(word, i)) fail()
      i += word.length
      return v
    }

    fun num(): Any {
      val start = i
      if (s[i] == '-') i++
      if (i >= s.length) fail()
      if (s[i] == '0') i++
      else if (s[i] in '1'..'9') while (i < s.length && s[i] in '0'..'9') i++
      else fail()
      var integral = true
      if (i < s.length && s[i] == '.') {
        integral = false
        i++
        if (i >= s.length || s[i] !in '0'..'9') fail()
        while (i < s.length && s[i] in '0'..'9') i++
      }
      if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
        integral = false
        i++
        if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
        if (i >= s.length || s[i] !in '0'..'9') fail()
        while (i < s.length && s[i] in '0'..'9') i++
      }
      val text = s.substring(start, i)
      if (integral) text.toLongOrNull()?.let { return it }
      val d = text.toDouble()
      if (d.isInfinite()) {
        i = start
        fail()
      }
      return d
    }

    fun hex4(): Int {
      if (i + 4 > s.length) fail()
      var v = 0
      for (k in 0 until 4) {
        val d = Character.digit(s[i + k], 16)
        if (d < 0 || s[i + k].code > 0x7f) {
          i += k
          fail()
        }
        v = v * 16 + d
      }
      i += 4
      return v
    }

    fun str(): String {
      i++
      val sb = StringBuilder()
      while (true) {
        if (i >= s.length) fail()
        val c = s[i]
        when {
          c == '"' -> {
            i++
            return sb.toString()
          }
          c.code < 0x20 -> fail()
          c == '\\' -> {
            i++
            if (i >= s.length) fail()
            when (s[i]) {
              '"' -> sb.append('"')
              '\\' -> sb.append('\\')
              '/' -> sb.append('/')
              'b' -> sb.append('\b')
              'f' -> sb.append('\u000C')
              'n' -> sb.append('\n')
              'r' -> sb.append('\r')
              't' -> sb.append('\t')
              'u' -> {
                i++
                sb.append(hex4().toChar())
                continue
              }
              else -> fail()
            }
            i++
          }
          else -> {
            sb.append(c)
            i++
          }
        }
      }
    }

    fun arr(depth: Int): List<Any?> {
      i++
      val out = ArrayList<Any?>()
      skipWs()
      if (i < s.length && s[i] == ']') {
        i++
        return out
      }
      while (true) {
        skipWs()
        out.add(value(depth + 1))
        skipWs()
        if (i >= s.length) fail()
        when (s[i++]) {
          ',' -> continue
          ']' -> return out
          else -> {
            i--
            fail()
          }
        }
      }
    }

    fun obj(depth: Int): Map<String, Any?> {
      i++
      val out = LinkedHashMap<String, Any?>()
      skipWs()
      if (i < s.length && s[i] == '}') {
        i++
        return out
      }
      while (true) {
        skipWs()
        if (i >= s.length || s[i] != '"') fail()
        val key = str()
        skipWs()
        if (i >= s.length || s[i] != ':') fail()
        i++
        skipWs()
        out[key] = value(depth + 1)
        skipWs()
        if (i >= s.length) fail()
        when (s[i++]) {
          ',' -> continue
          '}' -> return out
          else -> {
            i--
            fail()
          }
        }
      }
    }
  }
}

internal object JsonText {
  /** Compact JSON with object keys sorted by UTF-16 code units. NaN and infinite numbers become null. */
  fun write(value: Any?): String {
    val sb = StringBuilder()
    write(value, sb, 0)
    return sb.toString()
  }

  /** ECMAScript Number::toString: shortest round-trip digits, plain notation for 1e-7 <= |x| < 1e21. */
  fun number(d: Double): String {
    if (d.isNaN() || d.isInfinite()) return "null"
    if (d == 0.0) return "0"
    // Shortest digit count that still parses back to the same double (Double.toString pads to two digits).
    val exact = java.math.BigDecimal(Math.abs(d))
    var bd = exact
    // At exact powers of two the interval is asymmetric, so the nearest p-digit decimal can miss
    // while its floor or ceiling neighbour hits; try all three and keep the closest that round-trips.
    search@ for (precision in 1..17) {
      var best: java.math.BigDecimal? = null
      for (mode in listOf(java.math.RoundingMode.HALF_EVEN, java.math.RoundingMode.FLOOR, java.math.RoundingMode.CEILING)) {
        val candidate = exact.round(java.math.MathContext(precision, mode))
        if (candidate.toDouble() != Math.abs(d)) continue
        if (best == null || (candidate - exact).abs() < (best - exact).abs()) best = candidate
      }
      if (best != null) {
        bd = best
        break@search
      }
    }
    bd = bd.stripTrailingZeros()
    val digits = bd.unscaledValue().toString()
    val n = digits.length - bd.scale() // value = 0.DIGITS x 10^n
    return (if (d < 0) "-" else "") + esNumberText(digits, n)
  }

  private fun esNumberText(digits: String, n: Int): String {
    val k = digits.length
    return when {
      n in k..21 -> digits + "0".repeat(n - k)
      n in 1..21 -> digits.substring(0, n) + "." + digits.substring(n)
      n in -5..0 -> "0." + "0".repeat(-n) + digits
      else -> {
        val e = n - 1
        val mantissa = if (k == 1) digits else digits[0] + "." + digits.substring(1)
        mantissa + "e" + (if (e < 0) "-" else "+") + Math.abs(e)
      }
    }
  }

  /** The string's JSON-escaped contents, without the outer quotes. */
  fun escapeContents(s: String): String {
    val sb = StringBuilder(s.length + 8)
    appendEscaped(s, sb)
    return sb.toString()
  }

  private fun write(value: Any?, sb: StringBuilder, depth: Int) {
    if (depth > StrictJson.MAX_DEPTH) throw PayloadJsonException("value nested deeper than ${StrictJson.MAX_DEPTH}")
    when (value) {
      null -> sb.append("null")
      is Boolean -> sb.append(if (value) "true" else "false")
      is Int, is Long, is Short, is Byte -> sb.append(value.toString())
      is Float -> sb.append(number(value.toString().toDouble()))
      is Double -> sb.append(number(value))
      is Number -> sb.append(number(value.toDouble()))
      is String -> {
        sb.append('"')
        appendEscaped(value, sb)
        sb.append('"')
      }
      is Map<*, *> -> {
        sb.append('{')
        var first = true
        for (entry in value.entries.sortedBy { it.key.toString() }) {
          if (!first) sb.append(',')
          first = false
          sb.append('"')
          appendEscaped(entry.key.toString(), sb)
          sb.append("\":")
          write(entry.value, sb, depth + 1)
        }
        sb.append('}')
      }
      is List<*> -> {
        sb.append('[')
        value.forEachIndexed { index, item ->
          if (index > 0) sb.append(',')
          write(item, sb, depth + 1)
        }
        sb.append(']')
      }
      else -> {
        sb.append('"')
        appendEscaped(value.toString(), sb)
        sb.append('"')
      }
    }
  }

  private fun appendEscaped(s: String, sb: StringBuilder) {
    var k = 0
    while (k < s.length) {
      val ch = s[k]
      when {
        ch == '"' -> sb.append("\\\"")
        ch == '\\' -> sb.append("\\\\")
        ch == '\b' -> sb.append("\\b")
        ch == '\u000C' -> sb.append("\\f")
        ch == '\n' -> sb.append("\\n")
        ch == '\r' -> sb.append("\\r")
        ch == '\t' -> sb.append("\\t")
        ch.code < 0x20 -> {
          sb.append("\\u00")
          sb.append("0123456789abcdef"[ch.code shr 4])
          sb.append("0123456789abcdef"[ch.code and 15])
        }
        Character.isHighSurrogate(ch) ->
          if (k + 1 < s.length && Character.isLowSurrogate(s[k + 1])) {
            sb.append(ch).append(s[k + 1])
            k++
          } else sb.append('\uFFFD')
        Character.isLowSurrogate(ch) -> sb.append('\uFFFD')
        else -> sb.append(ch)
      }
      k++
    }
  }
}
