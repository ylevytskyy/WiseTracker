/** Pure replay clock for a journey: points in, position at journey time out. No gap compression (the web map has none either). */

export type ReplayPoint = { ts: number; lat: number; lng: number; accuracy: number | null };

export const SPEEDS = [1, 10, 60] as const;
export type Speed = (typeof SPEEDS)[number];

/** One timer frame advances at most this much real time, so a stalled timer cannot jump the replay. */
export const MAX_FRAME_MS = 250;

/** t, startTs and endTs are journey timestamps in ms. */
export type Replay = {
  startTs: number;
  endTs: number;
  t: number;
  speed: Speed;
  playing: boolean;
};

export type Position = { lat: number; lng: number; index: number };

/** Points ordered by time (a copy). */
export const sortPoints = <P extends { ts: number }>(points: P[]): P[] =>
  [...points].sort((a, b) => a.ts - b.ts);

/** A paused replay at the first point of time-sorted points. */
export function newReplay(points: { ts: number }[]): Replay {
  const startTs = points.length > 0 ? points[0].ts : 0;
  const endTs = points.length > 0 ? points[points.length - 1].ts : 0;
  return { startTs, endTs, t: startTs, speed: 1, playing: false };
}

export const isEnded = (r: Replay): boolean => r.t >= r.endTs;

/** 0 at the start, 1 at the end; 0 for a journey without time span. */
export function progress(r: Replay): number {
  const span = r.endTs - r.startTs;
  return span > 0 ? (r.t - r.startTs) / span : 0;
}

/** Starts playing; from the end it starts again at the first point. A journey without time span stays paused. */
export function play(r: Replay): Replay {
  if (r.endTs <= r.startTs) return r;
  return { ...r, t: isEnded(r) ? r.startTs : r.t, playing: true };
}

export const pause = (r: Replay): Replay => ({ ...r, playing: false });

export const setSpeed = (r: Replay, speed: Speed): Replay => ({ ...r, speed });

/** Jumps to a fraction (0..1, clamped) of the journey; reaching the end stops playing. */
export function seek(r: Replay, fraction: number): Replay {
  const f = Math.min(1, Math.max(0, Number.isFinite(fraction) ? fraction : 0));
  const t = r.startTs + f * (r.endTs - r.startTs);
  return { ...r, t, playing: r.playing && t < r.endTs };
}

/** Advances by real time wallMs (clamped to 0..MAX_FRAME_MS) at the current speed; stops at the last point. */
export function tick(r: Replay, wallMs: number): Replay {
  if (!r.playing) return r;
  const dt = Math.min(MAX_FRAME_MS, Math.max(0, Number.isFinite(wallMs) ? wallMs : 0));
  const next = r.t + dt * r.speed;
  if (next >= r.endTs) return { ...r, t: r.endTs, playing: false };
  return { ...r, t: next };
}

/** The position at journey time t, interpolated between the two points around it; clamped to the ends. */
export function positionAt(points: ReplayPoint[], t: number): Position | null {
  const n = points.length;
  if (n === 0) return null;
  // The end is checked first, so a journey without time span shows its last point at the end.
  if (t >= points[n - 1].ts) {
    return { lat: points[n - 1].lat, lng: points[n - 1].lng, index: n - 1 };
  }
  if (t <= points[0].ts) return { lat: points[0].lat, lng: points[0].lng, index: 0 };
  // Last index whose ts <= t.
  let lo = 0;
  let hi = n - 1;
  while (hi - lo > 1) {
    const mid = (lo + hi) >> 1;
    if (points[mid].ts <= t) lo = mid;
    else hi = mid;
  }
  const a = points[lo];
  const b = points[hi];
  const span = b.ts - a.ts;
  const f = span > 0 ? (t - a.ts) / span : 0;
  return { lat: a.lat + (b.lat - a.lat) * f, lng: a.lng + (b.lng - a.lng) * f, index: lo };
}

const pad2 = (n: number) => String(n).padStart(2, '0');

/** m:ss, minutes unbounded. */
export function formatClock(ms: number): string {
  const s = Math.floor(Math.max(0, ms) / 1000);
  return `${Math.floor(s / 60)}:${pad2(s % 60)}`;
}

export function formatDuration(ms: number): string {
  const s = Math.floor(Math.max(0, ms) / 1000);
  if (s < 60) return `${s} s`;
  const minutes = Math.floor(s / 60);
  if (minutes < 60) return `${minutes} min`;
  return `${Math.floor(minutes / 60)} h ${minutes % 60} min`;
}

export function formatDistance(m: number): string {
  if (m < 1000) return `${Math.round(m)} m`;
  return `${(m / 1000).toFixed(1)} km`;
}

const TILE_PX = 512;
const MAX_FIT_ZOOM = 18;

const mercatorY = (lat: number) =>
  0.5 - Math.log(Math.tan(Math.PI / 4 + (lat * Math.PI) / 360)) / (2 * Math.PI);
const latOfMercatorY = (y: number) =>
  (2 * Math.atan(Math.exp((0.5 - y) * 2 * Math.PI)) - Math.PI / 2) * (180 / Math.PI);

/**
 * Centre and zoom that show every point inside a width x height px view with paddingPx on each side.
 * MapLibre's world is 512 px wide at zoom 0 and doubles per zoom level (maplibre-native
 * include/mln/util/constants.hpp: tileSize_D = 512; projection.hpp: worldSize = scale * tileSize_D),
 * so the zoom is fractional and fits exactly. Tracks crossing the antimeridian are out of scope for the demo.
 */
export function fitView(
  points: { lat: number; lng: number }[],
  view: { width: number; height: number },
  paddingPx: number
): { center: [number, number]; zoom: number } {
  let minLat = Infinity;
  let maxLat = -Infinity;
  let minLng = Infinity;
  let maxLng = -Infinity;
  for (const p of points) {
    minLat = Math.min(minLat, p.lat);
    maxLat = Math.max(maxLat, p.lat);
    minLng = Math.min(minLng, p.lng);
    maxLng = Math.max(maxLng, p.lng);
  }
  const minY = mercatorY(maxLat);
  const maxY = mercatorY(minLat);
  const fractionX = (maxLng - minLng) / 360;
  const fractionY = maxY - minY;
  const roomX = Math.max(view.width - 2 * paddingPx, 1);
  const roomY = Math.max(view.height - 2 * paddingPx, 1);
  const zoomFor = (room: number, fraction: number) =>
    fraction > 0 ? Math.log2(room / (TILE_PX * fraction)) : Infinity;
  const zoom = Math.max(
    0,
    Math.min(MAX_FIT_ZOOM, zoomFor(roomX, fractionX), zoomFor(roomY, fractionY))
  );
  return { center: [(minLng + maxLng) / 2, latOfMercatorY((minY + maxY) / 2)], zoom };
}
