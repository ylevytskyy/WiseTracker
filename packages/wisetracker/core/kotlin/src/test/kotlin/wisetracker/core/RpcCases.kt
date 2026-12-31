package wisetracker.core

/** Runs the shared cases in shared-tests/rpc/. A command becomes {name, arg}; arg is null when the command has none. */
object RpcCases {
  val functions = setOf("parseRpc")

  @Suppress("UNCHECKED_CAST")
  fun run(function: String, args: List<Any?>): Any? {
    require(function == "parseRpc") { "unknown function: $function" }
    val a = args[0] as Map<String, Any?>
    val result = RpcParser.parse(a["body"] as String)
    val commands = result.commands.map { mapOf("name" to it.name, "arg" to argOf(it)) }
    val invalid = result.invalid.map { mapOf("index" to it.index.toDouble(), "name" to it.name) }
    // Numbers as doubles, like the expected value.
    return Json.parse(JsonText.write(mapOf("commands" to commands, "invalid" to invalid)))
  }

  private fun argOf(command: RpcCommand): Any? =
    when (command) {
      is RpcCommand.ChangePace -> command.isMoving
      is RpcCommand.SetConfig -> command.config
      is RpcCommand.SetOdometer -> command.value
      is RpcCommand.AddGeofence -> command.geofence
      is RpcCommand.AddGeofences -> command.geofences
      is RpcCommand.RemoveGeofence -> command.identifier
      is RpcCommand.RemoveGeofences -> command.identifiers
      is RpcCommand.UploadLog -> command.url
      else -> null
    }
}
