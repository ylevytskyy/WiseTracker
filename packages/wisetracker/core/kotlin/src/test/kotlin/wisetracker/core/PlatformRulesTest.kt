package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformRulesTest {
  @Test
  fun permissionsMapToTheCoreAccessLevels() {
    assertEquals(AccessLevel.ALWAYS, AccessMapper.level(fine = true, coarse = true, background = true))
    assertEquals(AccessLevel.WHILE_USING, AccessMapper.level(fine = true, coarse = true, background = false))
    assertEquals(AccessLevel.WHILE_USING, AccessMapper.level(fine = true, coarse = false, background = false))
    // Approximate only: the user chose coarse. Background without fine is still approximate.
    assertEquals(AccessLevel.APPROXIMATE, AccessMapper.level(fine = false, coarse = true, background = false))
    assertEquals(AccessLevel.APPROXIMATE, AccessMapper.level(fine = false, coarse = true, background = true))
    assertEquals(AccessLevel.NONE, AccessMapper.level(fine = false, coarse = false, background = false))
    assertEquals(AccessLevel.NONE, AccessMapper.level(fine = false, coarse = false, background = true))
  }

  @Test
  fun whileUsingTrackingStartsOnlyWhileTheAppIsOpenAndAlwaysTrackingStartsAnywhere() {
    assertTrue(TrackingGate.allows(Mode.LIMITED, appIsActive = true))
    assertFalse(TrackingGate.allows(Mode.LIMITED, appIsActive = false))
    assertTrue(TrackingGate.allows(Mode.FULL, appIsActive = true))
    assertTrue(TrackingGate.allows(Mode.FULL, appIsActive = false))
  }

  @Test
  fun aFixTimeIsReadFromItsAgeOnTheWallClock() {
    assertEquals(98_500L, FixTiming.recordedProtectedMs(100_000, 1_700_000_100_000, 1_700_000_098_500))
    // A little in the future (clock jitter) counts as just received.
    assertEquals(100_000L, FixTiming.recordedProtectedMs(100_000, 1_700_000_100_000, 1_700_000_100_800))
    // Far in the future stays in the future, so the gate rejects it as invalid.
    assertEquals(160_000L, FixTiming.recordedProtectedMs(100_000, 1_700_000_100_000, 1_700_000_160_000))
  }
}
