package wisetracker.core

/** Runs the shared cases in shared-tests/authorization/. Failure text never carries a value: the cases hold token-like strings. */
object AuthorizationCases {
  val functions = setOf("extractTokens", "buildRefreshRequest", "applyAuthHeader", "redactSecrets", "redactResponse")

  @Suppress("UNCHECKED_CAST")
  fun run(function: String, args: List<Any?>): Any? {
    val a = args[0] as Map<String, Any?>
    return when (function) {
      "extractTokens" -> {
        val t = TokenExtractor.extractFromText(a["body"] as String, (a["nowSeconds"] as Double).toLong())
        mapOf("accessToken" to t.accessToken, "refreshToken" to t.refreshToken, "expiresAt" to t.expiresAtSeconds?.toDouble())
      }
      "buildRefreshRequest" -> {
        val r =
          RefreshRequestBuilder.build(
            refreshUrl = a["refreshUrl"] as String,
            refreshHeaders = a["refreshHeaders"] as Map<String, String>?,
            refreshPayload = a["refreshPayload"] as Map<String, String>,
            accessToken = a["accessToken"] as String,
            refreshToken = a["refreshToken"] as String,
          )
        mapOf("url" to r.url, "headers" to r.headers, "body" to r.body, "json" to r.json)
      }
      "applyAuthHeader" ->
        mapOf("headers" to AuthHeader.apply(a["headers"] as Map<String, String>, a["strategy"] as String, a["accessToken"] as String))
      "redactSecrets" -> SecretRedactor.redact(a["text"] as String, a["secrets"] as List<String>)
      "redactResponse" -> {
        val redacted = SecretRedactor.redactResponse(StrictJson.parse(a["body"] as String), a["secrets"] as List<String>)
        Json.parse(JsonText.write(redacted)) // numbers as doubles, like the expected value
      }
      else -> error("unknown function: $function")
    }
  }

  /** Names the differing top-level keys only. */
  fun describeMismatch(expected: Any?, actual: Any?): String {
    if (expected is Map<*, *> && actual is Map<*, *>) {
      val keys = (expected.keys + actual.keys).filter { expected[it] != actual[it] }.sortedBy { it.toString() }
      return "differs at $keys (values not shown)"
    }
    return "differs (values not shown)"
  }
}
