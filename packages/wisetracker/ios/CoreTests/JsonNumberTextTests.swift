import XCTest

@testable import WiseTrackerCore

/// Number text must match the ECMAScript Number::toString output, like the Kotlin JsonText.
final class JsonNumberTextTests: XCTestCase {
  private func t(_ d: Double) -> String { JsonText.number(d) }

  func testSmallValuesBelowOneUsePlainNotationDownToOneMillionth() {
    XCTAssertEqual(t(0.000001), "0.000001")
    XCTAssertEqual(t(0.1), "0.1")
    XCTAssertEqual(t(-0.5), "-0.5")
  }

  func testValuesBelowOneMillionthUseExponentForm() {
    XCTAssertEqual(t(1.5e-7), "1.5e-7")
    XCTAssertEqual(t(1e-7), "1e-7")
    XCTAssertEqual(t(-1.5e-7), "-1.5e-7")
    XCTAssertEqual(t(5e-324), "5e-324")
  }

  func testLargeValuesStayPlainBelowOneE21AndUseExponentFromThere() {
    XCTAssertEqual(t(12345678.9), "12345678.9")
    XCTAssertEqual(t(1e7), "10000000")
    XCTAssertEqual(t(1e20), "100000000000000000000")
    XCTAssertEqual(t(1e21), "1e+21")
    XCTAssertEqual(t(1.5e300), "1.5e+300")
  }

  func testIntegralValuesHaveNoFractionAndNegativeZeroIsZero() {
    XCTAssertEqual(t(123.0), "123")
    XCTAssertEqual(t(-0.0), "0")
    XCTAssertEqual(t(0.0), "0")
    XCTAssertEqual(t(1234567890123456.0), "1234567890123456")
  }

  func testNonFiniteValuesAreNull() {
    XCTAssertEqual(t(Double.nan), "null")
    XCTAssertEqual(t(Double.infinity), "null")
  }
}
