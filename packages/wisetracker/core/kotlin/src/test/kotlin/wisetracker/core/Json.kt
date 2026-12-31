package wisetracker.core

/** Minimal JSON reader for the shared cases (tests only). Numbers become Double. */
object Json {
  fun parse(text: String): Any? {
    val p = Parser(text)
    val v = p.value()
    p.ws()
    require(p.i == text.length) { "trailing JSON at ${p.i}" }
    return v
  }

  private class Parser(val s: String) {
    var i = 0

    fun ws() {
      while (i < s.length && s[i].isWhitespace()) i++
    }

    fun value(): Any? {
      ws()
      return when (val c = s[i]) {
        '{' -> obj()
        '[' -> arr()
        '"' -> str()
        't' -> lit("true", true)
        'f' -> lit("false", false)
        'n' -> lit("null", null)
        else -> if (c == '-' || c.isDigit()) num() else error("bad JSON at $i")
      }
    }

    fun lit(w: String, v: Any?): Any? {
      require(s.startsWith(w, i)) { "bad JSON at $i" }
      i += w.length
      return v
    }

    fun num(): Double {
      val st = i
      while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
      return s.substring(st, i).toDouble()
    }

    fun str(): String {
      val sb = StringBuilder()
      i++
      while (s[i] != '"') {
        if (s[i] == '\\') {
          i++
          when (val e = s[i]) {
            'n' -> sb.append('\n')
            't' -> sb.append('\t')
            'r' -> sb.append('\r')
            'b' -> sb.append('\b')
            'f' -> sb.append('\u000C')
            'u' -> {
              sb.append(s.substring(i + 1, i + 5).toInt(16).toChar())
              i += 4
            }
            else -> sb.append(e)
          }
        } else {
          sb.append(s[i])
        }
        i++
      }
      i++
      return sb.toString()
    }

    fun arr(): List<Any?> {
      val out = mutableListOf<Any?>()
      i++
      ws()
      if (s[i] == ']') { i++; return out }
      while (true) {
        out.add(value())
        ws()
        if (s[i++] == ']') return out
      }
    }

    fun obj(): Map<String, Any?> {
      val out = linkedMapOf<String, Any?>()
      i++
      ws()
      if (s[i] == '}') { i++; return out }
      while (true) {
        ws()
        val k = str()
        ws()
        require(s[i++] == ':') { "bad JSON at $i" }
        out[k] = value()
        ws()
        if (s[i++] == '}') return out
      }
    }
  }
}
