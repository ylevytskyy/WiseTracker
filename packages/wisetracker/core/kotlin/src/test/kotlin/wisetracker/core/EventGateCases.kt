package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals

object EventGateCases {
  fun run(json: Map<String, Any?>): List<String> {
    @Suppress("UNCHECKED_CAST")
    val steps = json["eventGateSteps"] as? List<Map<String, Any?>> ?: return listOf("missing eventGateSteps")
    val maxPerType = (json["maxPerType"] as? Number)?.toInt() ?: 100
    val manager = EventManager<String>(maxBufferedPerType = maxPerType)
    val delivered = mutableListOf<Pair<String, String>>()
    val failures = mutableListOf<String>()

    steps.forEachIndexed { idx, step ->
      when (val op = step["op"] as? String) {
        "attach" -> {
          val bridgeId = step["bridgeId"] as? String ?: ""
          val ready = step["ready"] as? Boolean ?: false
          manager.attach(bridgeId, ready) { event -> delivered.add(event.name to event.payload) }
        }
        "markReady" -> manager.markReady(step["bridgeId"] as? String ?: "")
        "detach" -> manager.detach(step["bridgeId"] as? String ?: "")
        "emit" -> {
          val name = step["name"] as? String ?: ""
          val payload = step["payload"] as? String ?: ""
          manager.emit(TrackingEvent(name, payload))
        }
        "emitMotionTransition" -> {
          val loc = step["locationPayload"] as? String ?: ""
          val mc = step["motionChangePayload"] as? String ?: ""
          manager.emitMotionTransition(location = loc, motionChange = mc)
        }
        "expectBufferedCount" -> {
          val expected = (step["count"] as? Number)?.toInt() ?: -1
          if (manager.bufferedCount != expected) {
            failures.add("step $idx: expected bufferedCount $expected, got ${manager.bufferedCount}")
          }
        }
        "expectDelivered" -> {
          @Suppress("UNCHECKED_CAST")
          val expectedRaw = step["events"] as? List<Map<String, Any?>> ?: emptyList()
          val expected = expectedRaw.map { (it["name"] as? String ?: "") to (it["payload"] as? String ?: "") }
          if (delivered != expected) {
            failures.add("step $idx: expected delivered $expected, got $delivered")
          }
        }
        else -> failures.add("step $idx: unknown op $op")
      }
    }
    return failures
  }
}

class EventManagerTest {
  @Test
  fun defaultCapIsOneHundredPerType() {
    val manager = EventManager<Int>()
    manager.attach("b1", ready = false) {}
    for (i in 1..120) {
      manager.emit(TrackingEvent("location", i))
    }
    for (i in 1..5) {
      manager.emit(TrackingEvent("http", i))
    }

    assertEquals(100, manager.bufferedCount("location"))
    assertEquals(5, manager.bufferedCount("http"))
    assertEquals(105, manager.bufferedCount)

    val delivered = mutableListOf<TrackingEvent<Int>>()
    manager.attach("b2", ready = true) { delivered.add(it) }

    val locations = delivered.filter { it.name == "location" }.map { it.payload }
    assertEquals(100, locations.size)
    assertEquals(21, locations.first())
    assertEquals(120, locations.last())
    assertEquals(listOf(1, 2, 3, 4, 5), delivered.filter { it.name == "http" }.map { it.payload })
  }
}
