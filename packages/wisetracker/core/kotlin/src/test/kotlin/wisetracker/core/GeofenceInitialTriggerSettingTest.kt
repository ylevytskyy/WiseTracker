package wisetracker.core

import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class GeofenceInitialTriggerSettingTest {
  @Test
  fun `initialTriggerEntry defaults to true and follows the config`() {
    val runtime = TrackingRuntimeCore(platform = ConfigPlatform.ANDROID)
    try {
      assertEquals(true, runtime.geofenceSettings().initialTriggerEntry)
      runtime.setConfig(mapOf("geolocation" to mapOf("geofenceInitialTriggerEntry" to false))).get(5, TimeUnit.SECONDS)
      assertEquals(false, runtime.geofenceSettings().initialTriggerEntry)
    } finally {
      runtime.close()
    }
  }
}
