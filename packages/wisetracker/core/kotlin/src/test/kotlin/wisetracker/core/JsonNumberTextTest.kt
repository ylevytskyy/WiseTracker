package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Number text must match the ECMAScript Number::toString output, like the Swift JsonText. */
class JsonNumberTextTest {
  private fun t(d: Double) = JsonText.number(d)

  @Test
  fun smallValuesBelowOneUsePlainNotationDownToOneMillionth() {
    assertEquals("0.000001", t(0.000001))
    assertEquals("0.1", t(0.1))
    assertEquals("-0.5", t(-0.5))
  }

  @Test
  fun valuesBelowOneMillionthUseExponentForm() {
    assertEquals("1.5e-7", t(1.5e-7))
    assertEquals("1e-7", t(1e-7))
    assertEquals("-1.5e-7", t(-1.5e-7))
    assertEquals("5e-324", t(Double.MIN_VALUE))
  }

  @Test
  fun largeValuesStayPlainBelowOneE21AndUseExponentFromThere() {
    assertEquals("12345678.9", t(12345678.9))
    assertEquals("10000000", t(1e7))
    assertEquals("100000000000000000000", t(1e20))
    assertEquals("1e+21", t(1e21))
    assertEquals("1.5e+300", t(1.5e300))
  }

  @Test
  fun integralValuesHaveNoFractionAndNegativeZeroIsZero() {
    assertEquals("123", t(123.0))
    assertEquals("0", t(-0.0))
    assertEquals("0", t(0.0))
    assertEquals("1234567890123456", t(1234567890123456.0))
  }

  @Test
  fun exactPowersOfTwoUseTheShortestRoundTripDigits() {
    assertEquals("5.960464477539063e-8", t(Math.scalb(1.0, -24)))
    assertEquals("5.684341886080802e-14", t(Math.scalb(1.0, -44)))
    assertEquals("6.617444900424222e-24", t(Math.scalb(1.0, -77)))
    assertEquals("6.189700196426902e+26", t(Math.scalb(1.0, 89)))
    assertEquals("7.120236347223045e-307", t(Math.scalb(1.0, -1017)))
  }

  @Test
  fun everyPowerOfTwoRoundTripsAndHasNoShorterDigitStringInItsInterval() {
    for (e in -1074..1023) {
      val x = Math.scalb(1.0, e)
      val text = t(x)
      assertEquals(x, text.toDouble(), "2^$e text $text must parse back")
      val k = java.math.BigDecimal(text).stripTrailingZeros().precision()
      if (k > 1) {
        val exact = java.math.BigDecimal(x)
        val mc = java.math.MathContext(k - 1)
        for (mode in listOf(java.math.RoundingMode.FLOOR, java.math.RoundingMode.CEILING, java.math.RoundingMode.HALF_EVEN)) {
          val shorter = exact.round(java.math.MathContext(mc.precision, mode))
          assertTrue(shorter.toDouble() != x, "2^$e: ${k - 1}-digit $shorter round-trips, so $text is not shortest")
        }
      }
    }
  }

  @Test
  fun nonFiniteValuesAreNull() {
    assertEquals("null", t(Double.NaN))
    assertEquals("null", t(Double.POSITIVE_INFINITY))
  }
}
