import Foundation

public enum GeoMath {
  public static let earthRadiusM = 6_371_008.8

  public static func haversineMeters(_ lat1: Double, _ lon1: Double, _ lat2: Double, _ lon2: Double) -> Double {
    let p1 = lat1 * .pi / 180
    let p2 = lat2 * .pi / 180
    let dp = p2 - p1
    let dl = (lon2 - lon1) * .pi / 180
    let a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
    return 2 * earthRadiusM * asin(min(1, max(0, a)).squareRoot())
  }
}

/// A box in degrees. `minLon <= maxLon`; a box across the antimeridian is returned as two ranges.
public struct LatLonRange: Sendable, Equatable {
  public let minLat: Double
  public let maxLat: Double
  public let minLon: Double
  public let maxLon: Double

  public init(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double) {
    self.minLat = minLat
    self.maxLat = maxLat
    self.minLon = minLon
    self.maxLon = maxLon
  }
}

/// Bounding coordinates of a circle (J. Matuschek). Every point within the distance lies in one returned range.
public enum GeoBox {
  public static func around(lat: Double, lon: Double, distanceM: Double) -> [LatLonRange] {
    let half = Double.pi / 2
    let r = distanceM / GeoMath.earthRadiusM
    let latRad = lat * .pi / 180
    let lonRad = lon * .pi / 180
    let minLat = latRad - r
    let maxLat = latRad + r
    if r < half && minLat > -half && maxLat < half {
      let s = sin(r) / cos(latRad)
      if s <= 1 {
        let dLon = asin(s)
        let minLon = lonRad - dLon
        let maxLon = lonRad + dLon
        if minLon < -Double.pi {
          return [range(minLat, maxLat, minLon + 2 * .pi, .pi), range(minLat, maxLat, -.pi, maxLon)]
        }
        if maxLon > Double.pi {
          return [range(minLat, maxLat, minLon, .pi), range(minLat, maxLat, -.pi, maxLon - 2 * .pi)]
        }
        return [range(minLat, maxLat, minLon, maxLon)]
      }
    }
    if r >= half { return [range(-half, half, -.pi, .pi)] }
    return [range(max(minLat, -half), min(maxLat, half), -.pi, .pi)]
  }

  private static func range(_ minLat: Double, _ maxLat: Double, _ minLon: Double, _ maxLon: Double) -> LatLonRange {
    let k = 180 / Double.pi
    return LatLonRange(minLat: minLat * k, maxLat: maxLat * k, minLon: minLon * k, maxLon: maxLon * k)
  }
}
