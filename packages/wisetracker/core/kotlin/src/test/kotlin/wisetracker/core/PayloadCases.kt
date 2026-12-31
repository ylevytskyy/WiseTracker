package wisetracker.core

/** Runs the shared cases for renderPayload, buildUploadBody, chunkSize and mergeHeaders. */
object PayloadCases {
  val functions = setOf("renderPayload", "buildUploadBody", "chunkSize", "mergeHeaders")

  @Suppress("UNCHECKED_CAST")
  fun run(function: String, args: List<Any?>): Any? =
    when (function) {
      "renderPayload" -> {
        val a = args[0] as Map<String, Any?>
        val rendered =
          PayloadRenderer.render(
            source = InsertSource.valueOf(a["source"] as String),
            record = revive(a["record"]) as Map<String, Any?>,
            extras = revive(a["extras"]) as Map<String, Any?>,
            locationTemplate = a["template"] as String,
            geofenceTemplate = a["geofenceTemplate"] as String,
            timestampFormat = a["timestampFormat"] as String,
          )
        val payload = rendered.payloadJson
        if (payload != null) mapOf("payload" to Json.parse(payload)) else mapOf("error" to true)
      }
      "buildUploadBody" -> {
        val a = args[0] as Map<String, Any?>
        val result =
          UploadBody.build(
            payloads = a["payloads"] as List<String>,
            batch = a["batch"] as Boolean,
            rootProperty = a["rootProperty"] as String,
            params = a["params"] as Map<String, Any?>,
          )
        val body = result.body
        if (body != null) mapOf("body" to Json.parse(body)) else mapOf("errorCode" to result.errorCode)
      }
      "chunkSize" -> UploadBody.chunkSize(args[0] as Boolean, (args[1] as Double).toInt())?.toDouble()
      "mergeHeaders" -> {
        val a = args[0] as Map<String, Any?>
        mapOf("headers" to UploadHeaders.merge(a["headers"] as Map<String, Any?>))
      }
      else -> error("unknown function: $function")
    }

  /** A `{"$number": "NaN"}` object stands for a non-finite number, which JSON cannot hold. */
  private fun revive(value: Any?): Any? =
    when (value) {
      is Map<*, *> -> {
        val marker = value["\$number"]
        if (value.size == 1 && marker is String) {
          when (marker) {
            "NaN" -> Double.NaN
            "Infinity" -> Double.POSITIVE_INFINITY
            "-Infinity" -> Double.NEGATIVE_INFINITY
            else -> error("bad \$number marker")
          }
        } else value.entries.associate { (k, v) -> k as String to revive(v) }
      }
      is List<*> -> value.map { revive(it) }
      else -> value
    }
}
