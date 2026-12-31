package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecordingSink : DiagSink {
  val lines = CopyOnWriteArrayList<String>()

  override fun log(line: String) {
    lines.add(line)
  }
}

class PayloadRendererTest {
  private fun record(uuid: String = "u-1", latitude: Double = 50.25): Map<String, Any?> =
    mapOf(
      "uuid" to uuid,
      "timestamp" to "2026-01-02T03:04:05.678Z",
      "is_moving" to true,
      "odometer" to 1234.5,
      "mock" to false,
      "coords" to mapOf("latitude" to latitude, "longitude" to 30.5, "accuracy" to 5.0),
      "extras" to emptyMap<String, Any?>(),
    )

  private fun render(
    template: String,
    record: Map<String, Any?> = record(),
    extras: Map<String, Any?> = emptyMap(),
    source: InsertSource = InsertSource.TRACKING,
    format: String = "iso",
    diag: DiagSink? = null,
  ) = PayloadRenderer.render(source, record, extras, template, "", format, diag)

  @Test
  fun escapesControlCharactersAndQuotesToTheExactJsonText() {
    val out = render("""{"id":"<%= uuid %>"}""", record(uuid = "a\"b\\c\u0001\u001f\n\t\u007f"))
    // DEL (0x7f) needs no escape in JSON, so it stays a raw character.
    assertEquals("""{"id":"a\"b\\c\u0001\u001f\n\t""" + "\u007f\"}", out.payloadJson)
    assertNull(out.renderError)
  }

  @Test
  fun aLoneSurrogateInAValueBecomesTheReplacementCharacter() {
    val out = render("""{"id":"<%= uuid %>"}""", record(uuid = "a\uD800b"))
    assertEquals("{\"id\":\"a\uFFFDb\"}", out.payloadJson)
  }

  @Test
  fun outputKeysAreSortedAndNumbersAreJsonNumbers() {
    val out = render("""{"z":<%= latitude %>,"a":<%= accuracy %>,"m":1e2}""")
    assertEquals("""{"a":5,"m":100,"z":50.25}""", out.payloadJson)
  }

  @Test
  fun nonFiniteExtrasBecomeNullInTheOutput() {
    val out = render("""{"a":1}""", extras = mapOf("n" to Double.NaN, "i" to Double.POSITIVE_INFINITY))
    assertEquals("""{"a":1,"i":null,"n":null}""", out.payloadJson)
  }

  @Test
  fun unknownTagErrorNamesTheTagButNoRecordValues() {
    val out = render("""{"a":"<%= uuid %>","b":<%= nope %>}""", record(uuid = "SECRET-UUID"))
    assertNull(out.payloadJson)
    val reason = assertNotNull(out.renderError)
    assertTrue(reason.contains("nope"), reason)
    assertFalse(reason.contains("SECRET-UUID"), reason)
  }

  @Test
  fun parseErrorNamesAPositionButNoRecordValues() {
    val out = render("""{"a":"<%= uuid %>" "b":1}""", record(uuid = "SECRET-UUID"))
    assertNull(out.payloadJson)
    val reason = assertNotNull(out.renderError)
    assertTrue(reason.any { it.isDigit() }, reason)
    assertFalse(reason.contains("SECRET-UUID"), reason)
  }

  @Test
  fun arrayTemplateWritesOneWarningWithoutValues() {
    val sink = RecordingSink()
    val out = render("""[<%= latitude %>]""", extras = mapOf("token" to "SECRET-EXTRA"), diag = sink)
    assertEquals("[50.25]", out.payloadJson)
    assertEquals(1, sink.lines.size)
    assertFalse(sink.lines[0].contains("SECRET-EXTRA"))
    assertFalse(sink.lines[0].contains("50.25"))
  }

  @Test
  fun arrayTemplateWithoutExtrasWritesNoWarning() {
    val sink = RecordingSink()
    render("""[<%= latitude %>]""", diag = sink)
    assertTrue(sink.lines.isEmpty())
  }

  @Test
  fun renderErrorLogLineHasNoRecordValues() {
    val sink = RecordingSink()
    render("""{"a":"<%= uuid %>" "b":1}""", record(uuid = "SECRET-UUID", latitude = 51.123456), diag = sink)
    assertTrue(sink.lines.isNotEmpty())
    for (line in sink.lines) {
      assertFalse(line.contains("SECRET-UUID"), line)
      assertFalse(line.contains("51.123456"), line)
    }
  }

  @Test
  fun configOverloadReadsTemplatesAndTimestampFormatFromConfig() {
    val cfg =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming =
          mapOf(
            "persistence" to
              mapOf(
                "locationTemplate" to """{"w":"loc"}""",
                "geofenceTemplate" to """{"w":"geo"}""",
              )
          ),
        reset = true,
        platform = ConfigPlatform.ANDROID,
      ).current
    assertEquals("""{"w":"loc"}""", PayloadRenderer.render(InsertSource.MOTIONCHANGE, record(), emptyMap(), cfg).payloadJson)
    assertEquals("""{"w":"geo"}""", PayloadRenderer.render(InsertSource.GEOFENCE, record(), emptyMap(), cfg).payloadJson)
  }

  @Test
  fun configOverloadWithDefaultsGivesPublicRecordWithEpochTimestamp() {
    val cfg =
      ConfigNormalizer.commit(
        current = ConfigNormalizer.defaults(ConfigPlatform.ANDROID),
        incoming = mapOf("persistence" to mapOf("timestampFormat" to "epoch")),
        reset = true,
        platform = ConfigPlatform.ANDROID,
      ).current
    val out = PayloadRenderer.render(InsertSource.TRACKING, record(), emptyMap(), cfg)
    @Suppress("UNCHECKED_CAST")
    val parsed = Json.parse(out.payloadJson!!) as Map<String, Any?>
    assertEquals(1_767_323_045_678.0, parsed["timestamp"])
  }

  @Test
  fun headerMergeLogsDroppedKeyNamesNeverValues() {
    val sink = RecordingSink()
    val merged =
      UploadHeaders.merge(
        mapOf("X-Count" to 5, "X-Secret" to mapOf("k" to "SECRET-HEADER"), "X-Ok" to "TOKEN-VALUE"),
        sink,
      )
    assertEquals(mapOf("Content-Type" to "application/json", "X-Ok" to "TOKEN-VALUE"), merged)
    val log = sink.lines.joinToString("\n")
    assertTrue(log.contains("X-Count") && log.contains("X-Secret"), log)
    assertFalse(log.contains("SECRET-HEADER") || log.contains("TOKEN-VALUE") || log.contains("5"), log)
  }

  @Test
  fun bodyBuilderRejectsInvalidPayloadWithoutEchoingIt() {
    val out = UploadBody.build(listOf("""{"secret":"SECRET-PAYLOAD" """), false, "location", emptyMap())
    assertNull(out.body)
    assertEquals("INVALID_PAYLOAD", out.errorCode)
  }
}
