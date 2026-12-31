import XCTest

final class StrictJsonEqualTests: XCTestCase {
  func testTrueIsNotEqualToOneAndFalseIsNotEqualToZero() {
    XCTAssertFalse(StrictJsonEqual.equal(true, 1))
    XCTAssertFalse(StrictJsonEqual.equal(1, true))
    XCTAssertFalse(StrictJsonEqual.equal(false, 0))
    XCTAssertFalse(StrictJsonEqual.equal(NSNumber(value: 1), NSNumber(value: true)))
    XCTAssertFalse(StrictJsonEqual.equal(["a": false], ["a": 0]))
    XCTAssertFalse(StrictJsonEqual.equal([true], [1]))
  }

  func testBooleansEqualBooleansAndNumbersCompareByValue() {
    XCTAssertTrue(StrictJsonEqual.equal(true, true))
    XCTAssertFalse(StrictJsonEqual.equal(true, false))
    XCTAssertTrue(StrictJsonEqual.equal(1, 1.0))
    XCTAssertFalse(StrictJsonEqual.equal(1, 2))
  }

  func testObjectsAndArraysCompareStructurally() {
    XCTAssertTrue(StrictJsonEqual.equal(["a": [1, "x", NSNull()], "b": true], ["b": true, "a": [1.0, "x", NSNull()]]))
    XCTAssertFalse(StrictJsonEqual.equal(["a": 1], ["a": 1, "b": 2]))
    XCTAssertFalse(StrictJsonEqual.equal([1, 2], [2, 1]))
    XCTAssertFalse(StrictJsonEqual.equal("1", 1))
    XCTAssertFalse(StrictJsonEqual.equal(NSNull(), 0))
  }
}
