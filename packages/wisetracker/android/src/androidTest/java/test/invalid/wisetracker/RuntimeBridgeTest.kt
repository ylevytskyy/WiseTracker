package test.invalid.wisetracker

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import wisetracker.core.TrackingEvent
import wisetracker.core.TrackingRuntimeCore

@RunWith(AndroidJUnit4::class)
class RuntimeBridgeTest {
  @Test
  fun bridgeReloadPreservesTrackingAndFlushes100EventBufferOnEmulator() {
    val runtime = TrackingRuntimeCore()
    try {
      val b1Events = CopyOnWriteArrayList<TrackingEvent<Any?>>()
      val b2Events = CopyOnWriteArrayList<TrackingEvent<Any?>>()

      runtime.attachBridge("emu-b1") { b1Events.add(it) }
      runtime.ready("emu-b1", mapOf("distanceFilter" to 15)).get(2, TimeUnit.SECONDS)
      val started = runtime.start().get(2, TimeUnit.SECONDS)
      assertTrue(started.enabled)

      runtime.watchPosition("emu-b1", "emu-watch-1", emptyMap()).get(2, TimeUnit.SECONDS)
      assertEquals(setOf("emu-watch-1"), runtime.activeWatchIds())

      // Simulate JS reload: bridge 1 detaches
      runtime.detachBridge("emu-b1")
      val afterDetach = runtime.getState().get(2, TimeUnit.SECONDS)
      assertTrue(afterDetach.enabled)
      assertTrue(runtime.activeWatchIds().isEmpty())

      // Emit 110 locations + 3 heartbeats while detached/not-ready
      for (i in 1..110) {
        runtime.emitEvent("location", mapOf("seq" to i))
      }
      for (i in 1..3) {
        runtime.emitEvent("heartbeat", mapOf("seq" to i))
      }

      // Bridge 2 attaches and calls ready(reset: false)
      runtime.attachBridge("emu-b2") { b2Events.add(it) }
      val restored = runtime.ready("emu-b2", mapOf("reset" to false)).get(2, TimeUnit.SECONDS)
      assertTrue(restored.enabled)

      val locEvents = b2Events.filter { it.name == "location" }
      val hbEvents = b2Events.filter { it.name == "heartbeat" }
      assertEquals(100, locEvents.size)
      assertEquals(mapOf("seq" to 11), locEvents.first().payload)
      assertEquals(mapOf("seq" to 110), locEvents.last().payload)
      assertEquals(3, hbEvents.size)
    } finally {
      runtime.close()
    }
  }
}
