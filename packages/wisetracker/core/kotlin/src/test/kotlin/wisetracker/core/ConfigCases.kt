package wisetracker.core

object ConfigCases {
  private val SECRET_KEYS =
    setOf("authorization.accessToken", "authorization.refreshToken", "authorization.refreshPayload", "authorization.refreshHeaders")

  @Suppress("UNCHECKED_CAST")
  fun run(json: Map<String, Any?>): List<String> {
    val cases = json["configCases"] as? List<Map<String, Any?>> ?: return listOf("missing configCases")
    val failures = mutableListOf<String>()

    cases.forEachIndexed { idx, item ->
      val id = item["id"] as? String ?: "case-$idx"
      val platformRaw = item["platform"] as? String ?: "android"
      val platform =
        ConfigPlatform.fromString(platformRaw)
          ?: run {
            failures.add("$id: unknown platform $platformRaw")
            return@forEachIndexed
          }
      val resetFlag = (item["reset"] as? Boolean) ?: true
      val initialRaw = item["initial"] as? Map<String, Any?>
      val incomingRaw = (item["incoming"] as? Map<String, Any?>) ?: emptyMap()
      val expect = (item["expect"] as? Map<String, Any?>) ?: emptyMap()

      val baseConfig =
        if (initialRaw != null) {
          ConfigNormalizer.commit(
            current = ConfigNormalizer.defaults(platform),
            incoming = initialRaw,
            reset = true,
            platform = platform,
          ).current
        } else {
          ConfigNormalizer.defaults(platform)
        }

      val result =
        ConfigNormalizer.commit(
          current = baseConfig,
          incoming = incomingRaw,
          reset = resetFlag,
          platform = platform,
        )

      val expectedValues = expect["values"] as? Map<String, Any?>
      if (expectedValues != null) {
        for ((keyPath, expectedRaw) in expectedValues.entries.sortedBy { it.key }) {
          val actual = result.current.valueAt(keyPath)
          if (!valuesEqual(actual, expectedRaw)) {
            // Token-bearing keys are never printed, not even test values.
            if (keyPath in SECRET_KEYS) failures.add("$id: key '$keyPath' differs (value not shown)")
            else failures.add("$id: key '$keyPath' expected $expectedRaw, got $actual")
          }
        }
      }

      val expectedWarningsCount = (expect["warningsCount"] as? Number)?.toInt()
      if (expectedWarningsCount != null && result.warnings.size != expectedWarningsCount) {
        failures.add(
          "$id: expected $expectedWarningsCount warnings, got ${result.warnings.size} (${result.warnings})"
        )
      }

      val substrings = expect["warningSubstrings"] as? List<String>
      if (substrings != null) {
        for (sub in substrings) {
          if (result.warnings.none { it.contains(sub) }) {
            failures.add("$id: expected a warning containing '$sub', got ${result.warnings}")
          }
        }
      }

      val expectedChanged = expect["changedKeys"] as? List<String>
      if (expectedChanged != null) {
        val actualChanged = result.changedKeys.sorted()
        val sortedExpected = expectedChanged.sorted()
        if (actualChanged != sortedExpected) {
          failures.add("$id: expected changedKeys $sortedExpected, got $actualChanged")
        }
      }
    }

    return failures
  }

  private fun valuesEqual(a: Any?, b: Any?): Boolean {
    if (a == null && b == null) return true
    if (a is Number && b is Number) {
      return a.toDouble() == b.toDouble()
    }
    return a == b
  }
}
