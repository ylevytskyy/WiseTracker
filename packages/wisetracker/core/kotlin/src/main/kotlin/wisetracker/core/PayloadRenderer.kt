package wisetracker.core

import java.time.Instant

data class RenderedPayload(val payloadJson: String?, val renderError: String?)

/**
 * Renders the upload JSON of one record when it is inserted (phase-4 §4.6, slice 8.1).
 * Tags are replaced by values, never evaluated. Same rules as the Swift PayloadRenderer.
 * Errors and logs name tags, positions and keys only, never record values.
 */
object PayloadRenderer {
  private val COORD_TAGS =
    setOf("latitude", "longitude", "accuracy", "speed", "heading", "altitude", "altitude_accuracy")
  private val TOP_TAGS = setOf("timestamp", "uuid", "event", "odometer", "mock", "is_moving", "timestampMeta")
  private val NESTED_TAGS = setOf("activity.type", "activity.confidence", "battery.level", "battery.is_charging")
  private val GEOFENCE_TAGS = setOf("geofence.identifier", "geofence.action")
  private const val MAX_NAME_IN_ERROR = 64

  fun render(
    source: InsertSource,
    record: Map<String, Any?>,
    extras: Map<String, Any?>,
    config: NormalizedConfig,
    diag: DiagSink? = null,
    event: String? = null,
  ): RenderedPayload =
    render(
      source,
      record,
      extras,
      locationTemplate = config.valueAt("persistence.locationTemplate") as? String ?: "",
      geofenceTemplate = config.valueAt("persistence.geofenceTemplate") as? String ?: "",
      timestampFormat = config.valueAt("persistence.timestampFormat") as? String ?: "iso",
      diag = diag,
      event = event,
    )

  /** [event] feeds the event tag only; it never becomes a key of the public record payload. */
  fun render(
    source: InsertSource,
    record: Map<String, Any?>,
    extras: Map<String, Any?>,
    locationTemplate: String,
    geofenceTemplate: String,
    timestampFormat: String,
    diag: DiagSink? = null,
    event: String? = null,
  ): RenderedPayload {
    val template = if (source == InsertSource.GEOFENCE) geofenceTemplate else locationTemplate
    return try {
      val json =
        if (isBlank(template)) publicRecord(record, timestampFormat)
        else renderTemplate(source, template, record, extras, diag, event)
      RenderedPayload(json, null)
    } catch (e: PayloadJsonException) {
      fail(e.reason, diag)
    } catch (e: RenderException) {
      fail(e.reason, diag)
    }
  }

  private class RenderException(val reason: String) : Exception(reason)

  private fun fail(reason: String, diag: DiagSink?): RenderedPayload {
    diag?.log("event=payloadRender error=${reason.replace('\n', ' ')}")
    return RenderedPayload(null, reason)
  }

  /** Blank means only space, tab, line feed, carriage return, form feed or vertical tab. */
  private fun isBlank(s: String): Boolean = s.all { isTagSpace(it) }

  private fun isTagSpace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C' || c == '\u000B'

  private fun publicRecord(record: Map<String, Any?>, timestampFormat: String): String {
    if (timestampFormat.lowercase() != "epoch") return JsonText.write(record)
    val ts = record["timestamp"] as? String ?: throw RenderException("timestamp is not ISO-8601")
    val ms =
      try {
        Instant.parse(ts).toEpochMilli()
      } catch (_: Exception) {
        throw RenderException("timestamp is not ISO-8601")
      }
    return JsonText.write(LinkedHashMap(record).apply { put("timestamp", ms) })
  }

  private fun renderTemplate(
    source: InsertSource,
    template: String,
    record: Map<String, Any?>,
    extras: Map<String, Any?>,
    diag: DiagSink?,
    event: String?,
  ): String {
    val text = StringBuilder(template.length + 64)
    var i = 0
    while (i < template.length) {
      val end = if (template.startsWith("<%=", i)) tagEnd(template, i) else -1
      if (end < 0) {
        text.append(template[i])
        i++
        continue
      }
      val name = tagName(template, i)
      text.append(tagValue(source, name, record, event))
      i = end
    }
    when (val parsed = StrictJson.parse(text.toString())) {
      is Map<*, *> -> {
        val merged = LinkedHashMap<String, Any?>()
        for ((k, v) in parsed) merged[k as String] = v
        merged.putAll(extras)
        return JsonText.write(merged)
      }
      is List<*> -> {
        if (extras.isNotEmpty()) diag?.log("event=payloadRender warning=arrayTemplateExtrasOmitted")
        return JsonText.write(parsed)
      }
      else -> throw RenderException("template result is not an object or array")
    }
  }

  /** Index after the closing percent-angle of a tag that starts at [start], or -1 if there is no tag. */
  private fun tagEnd(t: String, start: Int): Int {
    var i = start + 3
    while (i < t.length && isTagSpace(t[i])) i++
    val nameStart = i
    if (i >= t.length || !(t[i].isAsciiLetter() || t[i] == '_')) return -1
    while (i < t.length && (t[i].isAsciiLetter() || t[i] in '0'..'9' || t[i] == '_' || t[i] == '.')) i++
    if (i == nameStart) return -1
    while (i < t.length && isTagSpace(t[i])) i++
    return if (t.startsWith("%>", i)) i + 2 else -1
  }

  private fun tagName(t: String, start: Int): String {
    var i = start + 3
    while (isTagSpace(t[i])) i++
    val nameStart = i
    while (t[i].isAsciiLetter() || t[i] in '0'..'9' || t[i] == '_' || t[i] == '.') i++
    return t.substring(nameStart, i)
  }

  private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

  @Suppress("UNCHECKED_CAST")
  private fun tagValue(source: InsertSource, name: String, record: Map<String, Any?>, event: String?): String {
    val known =
      name in COORD_TAGS || name in TOP_TAGS || name in NESTED_TAGS ||
        (source == InsertSource.GEOFENCE && name in GEOFENCE_TAGS)
    if (!known) throw RenderException("unknown tag ${name.take(MAX_NAME_IN_ERROR)}")
    val value: Any? =
      when {
        name in COORD_TAGS -> (record["coords"] as? Map<String, Any?>)?.get(name)
        name == "event" -> event ?: record[name]
        name in TOP_TAGS -> record[name]
        else -> {
          val dot = name.indexOf('.')
          (record[name.substring(0, dot)] as? Map<String, Any?>)?.get(name.substring(dot + 1))
        }
      }
    return when (value) {
      null -> "null"
      is String -> JsonText.escapeContents(value)
      else -> JsonText.write(value)
    }
  }
}

object UploadBody {
  data class Result(val body: String?, val errorCode: String?)

  private const val DEFAULT_ROOT = "location"

  fun build(payloads: List<String>, batch: Boolean, rootProperty: String, params: Map<String, Any?>): Result {
    if (payloads.isEmpty()) return Result(null, "NO_RECORDS")
    if (!batch && payloads.size != 1) return Result(null, "SINGLE_REQUIRES_ONE_RECORD")
    val records = ArrayList<Any?>(payloads.size)
    try {
      for (p in payloads) {
        val parsed = StrictJson.parse(p)
        if (parsed !is Map<*, *> && parsed !is List<*>) return Result(null, "INVALID_PAYLOAD")
        records.add(parsed)
      }
      val root = rootProperty.ifEmpty { DEFAULT_ROOT }
      val body: Any? =
        if (root == ".") {
          if (batch || records[0] is List<*>) {
            if (params.isNotEmpty()) return Result(null, "ROOT_ARRAY_WITH_PARAMS")
            if (batch) records else records[0]
          } else {
            val merged = LinkedHashMap<String, Any?>(params)
            for ((k, v) in records[0] as Map<*, *>) merged[k as String] = v
            merged
          }
        } else {
          val out = LinkedHashMap<String, Any?>(params)
          out[root] = if (batch) records else records[0]
          out
        }
      return Result(JsonText.write(body), null)
    } catch (_: PayloadJsonException) {
      return Result(null, "INVALID_PAYLOAD")
    }
  }

  /** Records per request. Null means no limit. */
  fun chunkSize(batchSync: Boolean, maxBatchSize: Int): Int? =
    when {
      !batchSync -> 1
      maxBatchSize <= 0 -> null
      else -> maxBatchSize
    }
}

object UploadHeaders {
  private const val CONTENT_TYPE = "Content-Type"

  /** Configured string headers plus Content-Type: application/json. Dropped keys are logged by name only. */
  fun merge(configured: Map<String, Any?>, diag: DiagSink? = null): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    val dropped = ArrayList<String>()
    for ((key, value) in configured) {
      if (value !is String) {
        dropped.add(safeName(key))
        continue
      }
      if (key.lowercase(java.util.Locale.ROOT) == "content-type") continue
      out[key] = value
    }
    out[CONTENT_TYPE] = "application/json"
    if (dropped.isNotEmpty()) diag?.log("event=uploadHeaders dropped=${dropped.sorted().joinToString(",")}")
    return out
  }

  private fun safeName(key: String): String =
    key.take(64).map { if (it.code in 0x21..0x7e && it != ',' && it != '=') it else '?' }.joinToString("")
}
