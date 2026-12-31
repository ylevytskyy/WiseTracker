import Foundation

/// Finds proof of a missed visit in a short journal of fixes (slice 10.2).
public enum PathEvidence {
  public static let windowMs: Int64 = 1_800_000
  public static let maxPoints = 500
  public static let maxGapMs: Int64 = 120_000

  /// Usable points within the window and not in the future, oldest first, at most the newest `maxPoints`.
  public static func prune(_ points: [TFix], nowMs: Int64) -> [TFix] {
    let kept = points.enumerated()
      .filter { $0.element.isUsable && $0.element.timeMs >= nowMs - windowMs && $0.element.timeMs <= nowMs }
      .sorted { $0.element.timeMs != $1.element.timeMs ? $0.element.timeMs < $1.element.timeMs : $0.offset < $1.offset }
      .map(\.element)
    return Array(kept.suffix(maxPoints))
  }

  /// The fix that proves a visit to `g` by `untilMs`: a clearly inside point, or the closest point of a credible segment.
  public static func findVisit(_ g: TGeofence, points: [TFix], untilMs: Int64, maxImpliedSpeedMps: Double) -> TFix? {
    let p = prune(points, nowMs: untilMs)
    for i in stride(from: p.count - 1, through: 0, by: -1) {
      if g.clearlyInside(p[i]) { return p[i] }
      if i == 0 { continue }
      if let v = segmentVisit(g, p[i - 1], p[i], maxImpliedSpeedMps) { return v }
    }
    return nil
  }

  private static func segmentVisit(_ g: TGeofence, _ a: TFix, _ b: TFix, _ maxImpliedSpeedMps: Double) -> TFix? {
    let gap = b.timeMs - a.timeMs
    if gap <= 0 || gap > maxGapMs { return nil }
    if maxImpliedSpeedMps > 0
      && GeoMath.haversineMeters(a.lat, a.lon, b.lat, b.lon) / (Double(gap) / 1000.0) > maxImpliedSpeedMps
    {
      return nil
    }
    let radius = GeoMath.earthRadiusM
    let cosLat = cos(g.lat * .pi / 180)
    func x(_ f: TFix) -> Double { wrap((f.lon - g.lon) * .pi / 180) * cosLat * radius }
    func y(_ f: TFix) -> Double { (f.lat - g.lat) * .pi / 180 * radius }
    let ax = x(a)
    let ay = y(a)
    // The step from a to b is wrapped on its own, so the segment is the short way between them (never around the globe).
    let dx = wrap((b.lon - a.lon) * .pi / 180) * cosLat * radius
    let dy = y(b) - ay
    let len2 = dx * dx + dy * dy
    let t = len2 == 0 ? 0 : min(1, max(0, -(ax * dx + ay * dy) / len2))
    let cx = ax + t * dx
    let cy = ay + t * dy
    let accuracy = max(a.accuracy, b.accuracy)
    if (cx * cx + cy * cy).squareRoot() >= g.radius - accuracy { return nil }
    let lat = g.lat + cy / radius * 180 / .pi
    let lon = abs(cosLat) < 1e-12 ? g.lon : g.lon + cx / (radius * cosLat) * 180 / .pi
    return TFix(lat: lat, lon: wrapDegrees(lon), accuracy: accuracy, timeMs: b.timeMs)
  }

  /// Radians into [-pi, pi].
  private static func wrap(_ r: Double) -> Double {
    var v = r
    while v > .pi { v -= 2 * .pi }
    while v < -.pi { v += 2 * .pi }
    return v
  }

  private static func wrapDegrees(_ d: Double) -> Double { d > 180 ? d - 360 : d < -180 ? d + 360 : d }
}
