package wisetracker.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/** Maps a case's input.function to a core function. Add new core functions here. */
fun runCore(function: String, args: List<Any?>): Any? =
  when (function) {
    "libraryVersion" -> WiseTrackerCore.libraryVersion()
    in PayloadCases.functions -> PayloadCases.run(function, args)
    in SyncCases.functions -> SyncCases.run(function, args)
    in AuthorizationCases.functions -> AuthorizationCases.run(function, args)
    in RpcCases.functions -> RpcCases.run(function, args)
    in GeofenceCases.functions -> GeofenceCases.run(function, args)
    else -> error("unknown function: $function")
  }

class SharedCasesTest {
  @Test
  fun everySharedCasePasses() {
    val dir = File(System.getProperty("sharedTestsDir"))
    val files = dir.walkTopDown().filter { it.isFile && it.extension == "json" }.sortedBy { it.path }.toList()
    assertTrue(files.isNotEmpty(), "no shared cases found in $dir")
    val failures = mutableListOf<String>()
    for (file in files) {
      try {
        @Suppress("UNCHECKED_CAST")
        val json = Json.parse(file.readText()) as Map<String, Any?>
        val name = json["name"] as String
        if (json.containsKey("redactionCases")) {
          RedactionCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        if (json.containsKey("configCases")) {
          ConfigCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        if (json.containsKey("accuracyCases")) {
          AccuracyCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        if (json.containsKey("elasticityCases")) {
          ElasticityCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        if (json.containsKey("locationFilterCases")) {
          LocationFilterCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        if (json.containsKey("odometerCases")) {
          OdometerCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        if (json.containsKey("motionTransitionCases")) {
          MotionCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        if (json.containsKey("eventGateSteps")) {
          EventGateCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        if (json.containsKey("locationSteps")) {
          LocationCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        if (json.containsKey("steps")) {
          JourneyCases.run(json).forEach { failures.add("$name [${file.name}]: $it") }
          continue
        }
        val input = json["input"] as Map<String, Any?>
        val function = input["function"] as String
        @Suppress("UNCHECKED_CAST")
        val args = (input["args"] as? List<Any?>) ?: emptyList()
        require(json.containsKey("expected")) { "missing expected" }
        val actual = runCore(function, args)
        if (function in GeofenceCases.functions) {
          if (!GeofenceCases.matches(function, json["expected"], actual)) failures.add("$name [${file.name}]: expected ${json["expected"]}, got $actual")
        } else if (actual != json["expected"]) {
          if (function in AuthorizationCases.functions) {
            failures.add("$name [${file.name}]: ${AuthorizationCases.describeMismatch(json["expected"], actual)}")
          } else {
            failures.add("$name [${file.name}]: expected ${json["expected"]}, got $actual")
          }
        }
      } catch (e: Exception) {
        failures.add("${file.name}: $e")
      }
    }
    if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
  }
}
