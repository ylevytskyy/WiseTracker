// Builds the matrix fixture geofences on the node side, so the example app never holds coordinate-building code.
const M_PER_DEG_LAT = 111195;

/** rows x cols geofences spacingM apart (north-south and east-west), centred on centre {lat, lon}. */
export function gridGeofences({ rows, cols, spacingM, radius, centre, prefix }) {
  const dLat = spacingM / M_PER_DEG_LAT;
  const dLon = spacingM / (M_PER_DEG_LAT * Math.cos((centre.lat * Math.PI) / 180));
  const out = [];
  for (let r = 0; r < rows; r++) {
    for (let c = 0; c < cols; c++) {
      out.push({
        identifier: `gfm-${prefix}-${r}-${c}`,
        latitude: centre.lat + (r - (rows - 1) / 2) * dLat,
        longitude: centre.lon + (c - (cols - 1) / 2) * dLon,
        radius,
        notifyOnEntry: true,
        notifyOnExit: true,
      });
    }
  }
  return out;
}
