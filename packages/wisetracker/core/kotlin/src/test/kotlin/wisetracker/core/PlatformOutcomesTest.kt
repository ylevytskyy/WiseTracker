package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformOutcomesTest {
  @Test
  fun anUnreadableBootCountIsTheUnknownIdZeroNeverAMadeUpOne() {
    assertEquals("0", BootIds.readOrUnknown { throw SecurityException("no access") })
    assertFalse(RestorePolicy.isUsable(BootIds.readOrUnknown { throw IllegalStateException() }))
  }

  @Test
  fun aReadableBootCountIsItsDecimalText() {
    assertEquals("42", BootIds.readOrUnknown { 42 })
  }

  @Test
  fun anOutcomeThatAnswersSuccessAtOnceIsAccepted() {
    assertTrue(AsyncOutcome.await(1_000) { done -> done(true) })
  }

  @Test
  fun anOutcomeThatAnswersFailureIsNotAccepted() {
    assertFalse(AsyncOutcome.await(1_000) { done -> done(false) })
  }

  @Test
  fun anOutcomeThatNeverAnswersIsNotAcceptedAfterTheTimeout() {
    val startedAt = System.nanoTime()
    assertFalse(AsyncOutcome.await(50) { })
    assertTrue((System.nanoTime() - startedAt) / 1_000_000 >= 40, "it waited for the timeout")
  }

  @Test
  fun anOutcomeThatAnswersFromAnotherThreadIsAcceptedWhenItIsInTime() {
    assertTrue(AsyncOutcome.await(2_000) { done -> Thread { Thread.sleep(30); done(true) }.start() })
  }

  @Test
  fun aStartThatThrowsIsNotAccepted() {
    assertFalse(AsyncOutcome.await(1_000) { throw SecurityException("no grant") })
  }
}
