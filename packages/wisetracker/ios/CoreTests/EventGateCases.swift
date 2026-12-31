import Foundation
import XCTest

@testable import WiseTrackerCore

func runEventGateCase(_ json: [String: Any]) -> [String] {
  guard let steps = json["eventGateSteps"] as? [[String: Any]] else {
    return ["missing eventGateSteps"]
  }
  let maxPerType = (json["maxPerType"] as? NSNumber)?.intValue ?? 100
  let manager = EventManager<String>(maxBufferedPerType: maxPerType)
  var delivered: [(name: String, payload: String)] = []
  var failures: [String] = []

  for (idx, step) in steps.enumerated() {
    guard let op = step["op"] as? String else {
      failures.append("step \(idx): missing op")
      continue
    }
    switch op {
    case "attach":
      let bridgeId = step["bridgeId"] as? String ?? ""
      let ready = step["ready"] as? Bool ?? false
      manager.attach(bridgeId: bridgeId, ready: ready) { event in
        delivered.append((name: event.name, payload: event.payload))
      }
    case "markReady":
      let bridgeId = step["bridgeId"] as? String ?? ""
      manager.markReady(bridgeId: bridgeId)
    case "detach":
      let bridgeId = step["bridgeId"] as? String ?? ""
      manager.detach(bridgeId: bridgeId)
    case "emit":
      let name = step["name"] as? String ?? ""
      let payload = step["payload"] as? String ?? ""
      manager.emit(TrackingEvent(name: name, payload: payload))
    case "emitMotionTransition":
      let loc = step["locationPayload"] as? String ?? ""
      let mc = step["motionChangePayload"] as? String ?? ""
      manager.emitMotionTransition(location: loc, motionChange: mc)
    case "expectBufferedCount":
      let expected = (step["count"] as? NSNumber)?.intValue ?? -1
      if manager.bufferedCount != expected {
        failures.append("step \(idx): expected bufferedCount \(expected), got \(manager.bufferedCount)")
      }
    case "expectDelivered":
      let expectedRaw = step["events"] as? [[String: Any]] ?? []
      let expected = expectedRaw.map {
        (name: $0["name"] as? String ?? "", payload: $0["payload"] as? String ?? "")
      }
      if delivered.count != expected.count
        || zip(delivered, expected).contains(where: { $0.0.name != $0.1.name || $0.0.payload != $0.1.payload })
      {
        failures.append("step \(idx): expected delivered \(expected), got \(delivered)")
      }
    default:
      failures.append("step \(idx): unknown op \(op)")
    }
  }
  return failures
}

final class EventManagerTests: XCTestCase {
  func testDefaultCapIsOneHundredPerType() {
    let manager = EventManager<Int>()
    manager.attach(bridgeId: "b1", ready: false) { _ in }
    for i in 1...120 {
      manager.emit(TrackingEvent(name: "location", payload: i))
    }
    for i in 1...5 {
      manager.emit(TrackingEvent(name: "http", payload: i))
    }

    XCTAssertEqual(manager.bufferedCount(for: "location"), 100)
    XCTAssertEqual(manager.bufferedCount(for: "http"), 5)
    XCTAssertEqual(manager.bufferedCount, 105)

    var delivered: [TrackingEvent<Int>] = []
    manager.attach(bridgeId: "b2", ready: true) { delivered.append($0) }

    let locations = delivered.filter { $0.name == "location" }.map(\.payload)
    XCTAssertEqual(locations.count, 100)
    XCTAssertEqual(locations.first, 21)
    XCTAssertEqual(locations.last, 120)
    XCTAssertEqual(delivered.filter { $0.name == "http" }.map(\.payload), [1, 2, 3, 4, 5])
  }
}
