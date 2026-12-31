package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PersistencePolicyTest {
  @Test
  fun sampleAndMaxRecordsZeroNeverPersist() {
    val defaultCfg = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)
    assertFalse(
      PersistencePolicy.shouldPersist(
        source = InsertSource.TRACKING,
        sample = true,
        enabled = true,
        config = defaultCfg,
      )
    )

    val zeroCap =
      ConfigNormalizer.commit(
        current = defaultCfg,
        incoming = mapOf("persistence" to mapOf("maxRecordsToPersist" to 0)),
        reset = false,
        platform = ConfigPlatform.ANDROID,
      ).current

    assertFalse(PersistencePolicy.shouldPersist(InsertSource.TRACKING, enabled = true, config = zeroCap))
    assertFalse(
      PersistencePolicy.shouldPersist(
        InsertSource.CURRENT_POSITION,
        requestedPersist = true,
        enabled = true,
        config = zeroCap,
      )
    )
    assertFalse(PersistencePolicy.shouldPersist(InsertSource.MANUAL_INSERT, enabled = true, config = zeroCap))
  }

  @Test
  fun persistModeGatesEachSourceCorrectly() {
    val base = ConfigNormalizer.defaults(ConfigPlatform.ANDROID)

    val locationOnly =
      ConfigNormalizer.commit(base, mapOf("persistMode" to "Location"), false, ConfigPlatform.ANDROID).current
    assertTrue(PersistencePolicy.shouldPersist(InsertSource.TRACKING, enabled = true, config = locationOnly))
    assertTrue(PersistencePolicy.shouldPersist(InsertSource.MOTIONCHANGE, enabled = true, config = locationOnly))
    assertFalse(PersistencePolicy.shouldPersist(InsertSource.GEOFENCE, enabled = true, config = locationOnly))

    val geofenceOnly =
      ConfigNormalizer.commit(base, mapOf("persistMode" to "Geofence"), false, ConfigPlatform.ANDROID).current
    assertFalse(PersistencePolicy.shouldPersist(InsertSource.TRACKING, enabled = true, config = geofenceOnly))
    assertTrue(PersistencePolicy.shouldPersist(InsertSource.GEOFENCE, enabled = true, config = geofenceOnly))
    assertTrue(
      PersistencePolicy.shouldPersist(
        InsertSource.CURRENT_POSITION,
        requestedPersist = true,
        enabled = false,
        config = geofenceOnly,
      )
    )
    assertTrue(PersistencePolicy.shouldPersist(InsertSource.MANUAL_INSERT, enabled = false, config = geofenceOnly))

    val noneMode =
      ConfigNormalizer.commit(base, mapOf("persistMode" to "None"), false, ConfigPlatform.ANDROID).current
    assertFalse(PersistencePolicy.shouldPersist(InsertSource.TRACKING, enabled = true, config = noneMode))
    assertFalse(PersistencePolicy.shouldPersist(InsertSource.GEOFENCE, enabled = true, config = noneMode))
    assertTrue(PersistencePolicy.shouldPersist(InsertSource.MANUAL_INSERT, enabled = false, config = noneMode))
  }
}
