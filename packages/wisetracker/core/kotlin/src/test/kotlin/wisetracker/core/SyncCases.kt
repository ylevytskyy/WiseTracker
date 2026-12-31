package wisetracker.core

/** Runs the shared cases for redirectPolicy and syncTriggerGate (shared-tests/sync/). */
object SyncCases {
  val functions = setOf("redirectPolicy", "syncTriggerGate")

  @Suppress("UNCHECKED_CAST")
  fun run(function: String, args: List<Any?>): Any? {
    val a = args[0] as Map<String, Any?>
    return when (function) {
      "redirectPolicy" ->
        when (
          val d =
            RedirectPolicy.next(
              currentUrl = a["currentUrl"] as String,
              status = (a["status"] as Double).toInt(),
              location = a["location"] as String?,
              hops = (a["hops"] as Double).toInt(),
            )
        ) {
          is RedirectDecision.Follow -> mapOf("follow" to d.url)
          RedirectDecision.Fail -> mapOf("fail" to true)
        }
      "syncTriggerGate" -> {
        val c = a["config"] as Map<String, Any?>
        val n = a["network"] as Map<String, Any?>
        SyncTriggerGate.allowed(
          trigger = SyncTrigger.valueOf(a["trigger"] as String),
          config =
            HttpSyncConfig(
              url = c["url"] as String,
              autoSync = c["autoSync"] as Boolean,
              autoSyncThreshold = (c["autoSyncThreshold"] as Double).toInt(),
              disableAutoSyncOnCellular = c["disableAutoSyncOnCellular"] as Boolean,
            ),
          network = NetworkState(connected = n["connected"] as Boolean, onWifi = n["onWifi"] as Boolean),
          uploadableCount = (a["uploadableCount"] as Double).toInt(),
        )
      }
      else -> error("unknown function: $function")
    }
  }
}
