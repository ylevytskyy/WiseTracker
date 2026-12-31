package wisetracker.core

/** One server-to-device command (slice 9.1). [name] is the wire name. Arguments are already validated. */
sealed class RpcCommand(val name: String) {
  object Start : RpcCommand("start")

  object Stop : RpcCommand("stop")

  object StartGeofences : RpcCommand("startGeofences")

  object StartSchedule : RpcCommand("startSchedule")

  object StopSchedule : RpcCommand("stopSchedule")

  object ResetOdometer : RpcCommand("resetOdometer")

  object DestroyLog : RpcCommand("destroyLog")

  object DestroyLocations : RpcCommand("destroyLocations")

  data class ChangePace(val isMoving: Boolean) : RpcCommand("changePace")

  data class SetConfig(val config: Map<String, Any?>) : RpcCommand("setConfig")

  /** [value] is finite and at least 0. */
  data class SetOdometer(val value: Double) : RpcCommand("setOdometer")

  data class AddGeofence(val geofence: Map<String, Any?>) : RpcCommand("addGeofence")

  data class AddGeofences(val geofences: List<Map<String, Any?>>) : RpcCommand("addGeofences")

  /** [identifier] is not empty. */
  data class RemoveGeofence(val identifier: String) : RpcCommand("removeGeofence")

  /** [identifiers] null removes all geofences; an empty list removes none. */
  data class RemoveGeofences(val identifiers: List<String>?) : RpcCommand("removeGeofences")

  /** [url] is an absolute https URL with a host. */
  data class UploadLog(val url: String) : RpcCommand("uploadLog")
}

/** A skipped entry: its position in the batch and its name when that is a known command. */
data class RpcInvalid(val index: Int, val name: String?)

data class RpcParseResult(val commands: List<RpcCommand>, val invalid: List<RpcInvalid>)

/** Reads the `background_geolocation` commands of a response body (decisions 2 and 3 of slice 9.1). Pure. */
object RpcParser {
  const val KEY = "background_geolocation"

  private val NO_ARGUMENT =
    mapOf(
      "start" to RpcCommand.Start,
      "stop" to RpcCommand.Stop,
      "startGeofences" to RpcCommand.StartGeofences,
      "startSchedule" to RpcCommand.StartSchedule,
      "stopSchedule" to RpcCommand.StopSchedule,
      "resetOdometer" to RpcCommand.ResetOdometer,
      "destroyLog" to RpcCommand.DestroyLog,
      "destroyLocations" to RpcCommand.DestroyLocations,
    )
  private val WITH_ARGUMENT =
    setOf("changePace", "setConfig", "setOdometer", "addGeofence", "addGeofences", "removeGeofence", "removeGeofences", "uploadLog")

  fun parse(body: String): RpcParseResult {
    val json =
      try {
        StrictJson.parse(body)
      } catch (_: PayloadJsonException) {
        return RpcParseResult(emptyList(), emptyList())
      }
    val list = (json as? Map<*, *>)?.get(KEY) as? List<*> ?: return RpcParseResult(emptyList(), emptyList())
    val entries: List<Any?> = if (list.firstOrNull() is String) listOf(list) else list
    val commands = mutableListOf<RpcCommand>()
    val invalid = mutableListOf<RpcInvalid>()
    entries.forEachIndexed { index, entry ->
      val command = (entry as? List<*>)?.let(::command)
      if (command != null) commands.add(command) else invalid.add(RpcInvalid(index, knownName(entry)))
    }
    return RpcParseResult(commands, invalid)
  }

  private fun knownName(entry: Any?): String? {
    val name = (entry as? List<*>)?.firstOrNull() as? String ?: return null
    return if (name in NO_ARGUMENT || name in WITH_ARGUMENT) name else null
  }

  @Suppress("UNCHECKED_CAST")
  private fun command(entry: List<*>): RpcCommand? {
    val name = entry.firstOrNull() as? String ?: return null
    val args = entry.drop(1)
    if (args.size > 1) return null
    NO_ARGUMENT[name]?.let { return if (args.isEmpty()) it else null }
    if (name == "removeGeofences" && args.isEmpty()) return RpcCommand.RemoveGeofences(null)
    val arg = args.singleOrNull() ?: return null
    return when (name) {
      "changePace" -> (arg as? Boolean)?.let { RpcCommand.ChangePace(it) }
      "setConfig" -> (arg as? Map<String, Any?>)?.let { RpcCommand.SetConfig(it) }
      "setOdometer" -> number(arg)?.takeIf { it.isFinite() && it >= 0.0 }?.let { RpcCommand.SetOdometer(it) }
      "addGeofence" -> (arg as? Map<String, Any?>)?.let { RpcCommand.AddGeofence(it) }
      "addGeofences" ->
        (arg as? List<*>)?.takeIf { l -> l.all { it is Map<*, *> } }?.let { RpcCommand.AddGeofences(it as List<Map<String, Any?>>) }
      "removeGeofence" -> (arg as? String)?.takeIf { it.isNotEmpty() }?.let { RpcCommand.RemoveGeofence(it) }
      "removeGeofences" ->
        (arg as? List<*>)?.takeIf { l -> l.all { it is String } }?.let { RpcCommand.RemoveGeofences(it as List<String>) }
      "uploadLog" -> (arg as? String)?.takeIf(::isAbsoluteHttps)?.let { RpcCommand.UploadLog(it) }
      else -> null
    }
  }

  private fun number(v: Any?): Double? =
    when (v) {
      is Long -> v.toDouble()
      is Double -> v
      else -> null
    }

  /** One rule, identical in the Swift core: printable ASCII, https, plain host[:port], well-formed percent escapes. */
  private fun isAbsoluteHttps(text: String): Boolean {
    if (text.any { it.code !in 0x21..0x7E || it in "<>\"{}|\\^`" }) return false
    if (!text.regionMatches(0, "https://", 0, 8, ignoreCase = true)) return false
    val rest = text.substring(8)
    val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, end)
    if ('@' in authority) return false
    val colon = authority.indexOf(':')
    val host = if (colon < 0) authority else authority.substring(0, colon)
    if (colon >= 0) {
      val port = authority.substring(colon + 1)
      if (port.length !in 1..5 || !port.all { it in '0'..'9' } || port.toInt() !in 1..65535) return false
    }
    if (host.isEmpty() || host.length > 253) return false
    for (label in host.split('.')) {
      if (label.length !in 1..63 || label.startsWith('-') || label.endsWith('-')) return false
      if (!label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }) return false
    }
    val tail = rest.substring(end)
    var i = 0
    while (i < tail.length) {
      if (tail[i] == '%') {
        if (i + 2 >= tail.length || !isHex(tail[i + 1]) || !isHex(tail[i + 2])) return false
        i += 2
      }
      i++
    }
    return true
  }

  private fun isHex(c: Char): Boolean = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
}

enum class RpcOutcome { DONE, UNSUPPORTED }

/**
 * Runs one command and returns when its operation completed. Returns UNSUPPORTED for a command whose feature is
 * not built yet; throwing means the operation failed. Called on the RPC worker, never on the sync executor.
 */
interface RpcDispatcher {
  fun execute(command: RpcCommand): RpcOutcome
}

/**
 * Reads commands from upload responses and runs them one at a time on [executor], which must run its tasks
 * serially, in order, and be a different executor from the sync worker (decision 5 of slice 9.1). [responseBody]
 * parses on the caller's thread, queues each command as its own task and returns at once. Log lines carry the
 * command name and index only, never an argument or the body. The status is ignored: every status carries commands.
 */
class RpcService(
  private val executor: SyncExecutor,
  private val dispatcher: RpcDispatcher,
  private val diag: DiagSink?,
) : RpcSink {
  override fun responseBody(status: Int, body: String) {
    val result = RpcParser.parse(body)
    for (entry in result.invalid) diag?.log("RPC invalid: #${entry.index}" + (entry.name?.let { " $it" } ?: ""))
    for (command in result.commands) executor.execute { run(command) }
  }

  private fun run(command: RpcCommand) {
    try {
      if (dispatcher.execute(command) == RpcOutcome.UNSUPPORTED) {
        diag?.log("RPC unsupported: ${command.name}")
        EngineLog.info("rpc") { "run ${command.name} unsupported" }
      } else {
        EngineLog.info("rpc") { "run ${command.name}" }
      }
    } catch (e: InterruptedException) {
      Thread.currentThread().interrupt()
    } catch (_: Exception) {
      diag?.log("RPC failed: ${command.name}")
      EngineLog.warning("rpc") { "run ${command.name} failed" }
    }
  }
}

/**
 * Runs RPC commands through the same runtime operations JS calls (slice 9.1b), so an RPC `setConfig`, `stop` or
 * `changePace` behaves and emits events exactly like the JS call. Blocks the RPC worker until each operation
 * completed; a failed operation throws (a geofence command throws [GeofenceError] for bad input or a missing identifier). [destroyLocations] deletes every stored location row.
 */
class RuntimeRpcDispatcher(
  private val runtime: TrackingRuntimeCore,
  private val geofences: GeofenceService,
  private val destroyLocations: () -> Unit,
) : RpcDispatcher {
  override fun execute(command: RpcCommand): RpcOutcome {
    when (command) {
      RpcCommand.Start -> runtime.start().get()
      RpcCommand.Stop -> runtime.stop().get()
      RpcCommand.StartGeofences -> runtime.startGeofences().get()
      is RpcCommand.ChangePace -> runtime.changePace(command.isMoving).get()
      is RpcCommand.SetConfig -> runtime.setConfig(command.config).get()
      is RpcCommand.SetOdometer -> runtime.setOdometer(command.value).get()
      RpcCommand.ResetOdometer -> runtime.resetOdometer().get()
      RpcCommand.DestroyLocations -> destroyLocations()
      is RpcCommand.AddGeofence -> geofences.add(command.geofence)
      is RpcCommand.AddGeofences -> geofences.addAll(command.geofences)
      is RpcCommand.RemoveGeofence -> geofences.remove(command.identifier)
      is RpcCommand.RemoveGeofences -> geofences.removeMany(command.identifiers)
      // Built by later milestones (M11 schedules, M12 logger).
      RpcCommand.StartSchedule,
      RpcCommand.StopSchedule,
      RpcCommand.DestroyLog,
      is RpcCommand.UploadLog -> return RpcOutcome.UNSUPPORTED
    }
    return RpcOutcome.DONE
  }
}
