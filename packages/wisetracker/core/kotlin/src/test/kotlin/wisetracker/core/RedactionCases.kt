package wisetracker.core

/**
 * Runs the json files of shared-tests/logger-redaction (the iOS runner reads the same files). A failure names the case and never
 * prints an input or an output, so a made-up token in a case cannot reach a test log.
 */
object RedactionCases {
  @Suppress("UNCHECKED_CAST")
  fun run(json: Map<String, Any?>): List<String> {
    val cases = json["redactionCases"] as? List<Map<String, Any?>> ?: return listOf("missing redactionCases")
    val failures = mutableListOf<String>()
    if (cases.size < 20) failures.add("fewer than 20 redaction cases")
    for (entry in cases) {
      val name = entry["name"] as? String ?: "?"
      val input = entry["input"] as? String
      val expected = entry["expected"] as? String
      if (input == null || expected == null) {
        failures.add("malformed case: $name")
        continue
      }
      val actual = LogRedactor.redact(input)
      if (actual != expected) failures.add("redaction case failed: $name")
      if (LogRedactor.redact(actual) != actual) failures.add("redaction is not idempotent: $name")
    }
    return failures
  }
}
