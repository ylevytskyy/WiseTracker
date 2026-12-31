import {
  MAX_FRAME_MS,
  formatClock,
  formatDistance,
  fitView,
  formatDuration,
  isEnded,
  newReplay,
  pause,
  play,
  positionAt,
  progress,
  seek,
  setSpeed,
  sortPoints,
  tick,
  type ReplayPoint,
} from '../replay';

const pt = (ts: number, lat: number, lng: number): ReplayPoint => ({
  ts,
  lat,
  lng,
  accuracy: null,
});

// Ten seconds of journey time, two segments.
const line = [pt(1000, 0, 0), pt(6000, 10, 20), pt(11000, 10, 40)];

/** Advances in frames of at most MAX_FRAME_MS, like the screen's timer. */
function run(r: ReturnType<typeof newReplay>, wallMs: number) {
  let left = wallMs;
  while (left > 0) {
    const step = Math.min(left, MAX_FRAME_MS);
    r = tick(r, step);
    left -= step;
  }
  return r;
}

describe('positionAt', () => {
  it('interpolates between points by timestamp', () => {
    expect(positionAt(line, 3500)).toEqual({ lat: 5, lng: 10, index: 0 });
    expect(positionAt(line, 8500)).toEqual({ lat: 10, lng: 30, index: 1 });
  });
  it('clamps before the first and after the last point', () => {
    expect(positionAt(line, 0)).toMatchObject({ lat: 0, lng: 0 });
    expect(positionAt(line, 99999)).toMatchObject({ lat: 10, lng: 40, index: 2 });
  });
  it('returns null without points', () => {
    expect(positionAt([], 5)).toBeNull();
  });
});

describe('replay clock', () => {
  it('starts paused at the first point', () => {
    const r = newReplay(line);
    expect(r).toMatchObject({ t: 1000, playing: false, speed: 1 });
    expect(progress(r)).toBe(0);
  });

  it.each([
    [1, 1000],
    [10, 10000],
    [60, 60000],
  ] as const)('moves journey time at x%i', (speed, expectedMs) => {
    // Journey of 1000 s so that x60 does not hit the end within 1 s.
    const long = [pt(0, 0, 0), pt(1_000_000, 1, 1)];
    let r = setSpeed(newReplay(long), speed);
    r = play(r);
    r = run(r, 1000);
    expect(r.t - r.startTs).toBeCloseTo(expectedMs, 5);
    expect(r.playing).toBe(true);
  });

  it('does not move while paused', () => {
    let r = play(newReplay(line));
    r = run(r, 500);
    const at = r.t;
    r = pause(r);
    r = run(r, 5000);
    expect(r.t).toBe(at);
    expect(r.playing).toBe(false);
  });

  it('clamps one very long frame to MAX_FRAME_MS', () => {
    const r = tick(play(newReplay(line)), 60_000);
    expect(r.t - r.startTs).toBe(MAX_FRAME_MS);
  });

  it('ignores negative frame times', () => {
    const r = tick(play(newReplay(line)), -50);
    expect(r.t).toBe(1000);
  });

  it('seeks by fraction, clamped, keeping play state', () => {
    let r = play(newReplay(line));
    r = seek(r, 0.5);
    expect(r.t).toBe(6000);
    expect(r.playing).toBe(true);
    expect(seek(r, -1).t).toBe(1000);
    expect(seek(pause(r), 7).t).toBe(11000);
    expect(progress(seek(r, 0.25))).toBeCloseTo(0.25, 10);
  });

  it('plays on from a seek position', () => {
    let r = play(seek(newReplay(line), 0.5));
    r = run(setSpeed(r, 10), 250);
    expect(r.t).toBe(6000 + 2500);
  });

  it('ends at the last point and stops', () => {
    let r = setSpeed(play(newReplay(line)), 60);
    r = run(r, 2000);
    expect(r.t).toBe(11000);
    expect(r.playing).toBe(false);
    expect(isEnded(r)).toBe(true);
    expect(positionAt(line, r.t)).toMatchObject({ lat: 10, lng: 40 });
  });

  it('seeking to the end while playing ends the replay', () => {
    const r = seek(play(newReplay(line)), 1);
    expect(r.playing).toBe(false);
    expect(isEnded(r)).toBe(true);
  });

  it('plays again from the start after the end', () => {
    let r = setSpeed(play(newReplay(line)), 60);
    r = run(r, 2000);
    r = play(r);
    expect(r.t).toBe(1000);
    expect(r.playing).toBe(true);
  });

  it('keeps the position when the speed changes', () => {
    let r = run(play(newReplay(line)), 1000);
    const at = r.t;
    r = setSpeed(r, 60);
    expect(r.t).toBe(at);
    expect(r.speed).toBe(60);
  });
});

describe('single-point and empty journeys', () => {
  it('a single point has no span: play is a no-op and the position is that point', () => {
    const one = [pt(5000, 3, 4)];
    let r = play(newReplay(one));
    expect(r.playing).toBe(false);
    r = tick(r, 100);
    expect(r.t).toBe(5000);
    expect(positionAt(one, r.t)).toEqual({ lat: 3, lng: 4, index: 0 });
    expect(progress(r)).toBe(0);
    expect(isEnded(r)).toBe(true);
    expect(seek(r, 0.7).t).toBe(5000);
  });

  it('an empty journey does not crash', () => {
    const r = tick(play(newReplay([])), 100);
    expect(r.playing).toBe(false);
    expect(progress(r)).toBe(0);
  });
});

describe('labels', () => {
  it('formats the clock', () => {
    expect(formatClock(0)).toBe('0:00');
    expect(formatClock(65_900)).toBe('1:05');
    expect(formatClock(3_725_000)).toBe('62:05');
  });
  it('formats a duration', () => {
    expect(formatDuration(0)).toBe('0 s');
    expect(formatDuration(45_000)).toBe('45 s');
    expect(formatDuration(5 * 60_000 + 10_000)).toBe('5 min');
    expect(formatDuration(3_600_000 + 12 * 60_000)).toBe('1 h 12 min');
  });
  it('formats a distance', () => {
    expect(formatDistance(0)).toBe('0 m');
    expect(formatDistance(842.4)).toBe('842 m');
    expect(formatDistance(1250)).toBe('1.3 km');
    expect(formatDistance(12_340)).toBe('12.3 km');
  });
});

describe('positionAt at exact timestamps', () => {
  it('reports the index of the point whose timestamp equals t', () => {
    expect(positionAt(line, 6000)).toEqual({ lat: 10, lng: 20, index: 1 });
  });
  it('reports the segment start just before a point', () => {
    expect(positionAt(line, 5999)?.index).toBe(0);
  });
  it('finds the right segment among many points', () => {
    const many = Array.from({ length: 9 }, (_, i) => pt(i * 1000, i, i));
    for (let i = 0; i < 9; i++) expect(positionAt(many, i * 1000)?.index).toBe(i);
    expect(positionAt(many, 4500)).toEqual({ lat: 4.5, lng: 4.5, index: 4 });
  });
});

describe('unsorted and duplicate timestamps', () => {
  it('sortPoints orders by time without touching the input', () => {
    const input = [pt(3, 3, 3), pt(1, 1, 1), pt(2, 2, 2)];
    expect(sortPoints(input).map((p) => p.ts)).toEqual([1, 2, 3]);
    expect(input.map((p) => p.ts)).toEqual([3, 1, 2]);
  });
  it('sortPoints keeps the arrival order of equal timestamps', () => {
    const sorted = sortPoints([pt(5, 1, 1), pt(5, 2, 2), pt(1, 0, 0)]);
    expect(sorted.map((p) => p.lat)).toEqual([0, 1, 2]);
  });
  it('a replay of sorted points with a duplicate timestamp never produces NaN', () => {
    const dup = sortPoints([pt(2000, 2, 2), pt(1000, 0, 0), pt(2000, 4, 4), pt(3000, 6, 6)]);
    const r = newReplay(dup);
    expect([r.startTs, r.endTs]).toEqual([1000, 3000]);
    for (const t of [1000, 1500, 2000, 2500, 3000]) {
      const p = positionAt(dup, t);
      expect(Number.isFinite(p?.lat)).toBe(true);
      expect(Number.isFinite(p?.lng)).toBe(true);
    }
    expect(positionAt(dup, 2500)).toEqual({ lat: 5, lng: 5, index: 2 });
  });
});

describe('journey without time span', () => {
  it('shows the last point at the end', () => {
    const same = [pt(5000, 1, 1), pt(5000, 9, 9)];
    const r = newReplay(same);
    expect(isEnded(r)).toBe(true);
    expect(positionAt(same, r.t)).toEqual({ lat: 9, lng: 9, index: 1 });
  });
});

describe('fitView', () => {
  // Independent Web Mercator model, 512 px world at zoom 0 (MapLibre: maplibre-native
  // include/mln/util/constants.hpp tileSize_D = 512, projection.hpp worldSize = scale * tileSize_D).
  const mercY = (lat: number) =>
    0.5 - Math.log(Math.tan(Math.PI / 4 + (lat * Math.PI) / 360)) / (2 * Math.PI);
  const offsetPx = (
    p: { lat: number; lng: number },
    view: { center: [number, number]; zoom: number }
  ) => {
    const world = 512 * 2 ** view.zoom;
    return {
      x: ((p.lng - view.center[0]) / 360) * world,
      y: (mercY(p.lat) - mercY(view.center[1])) * world,
    };
  };
  const size = { width: 340, height: 300 };
  const PAD = 24;

  // A made-up track from a start with the given spread in degrees (east, north).
  const track = (lat: number, lng: number, dLng: number, dLat: number) => [
    pt(0, lat, lng),
    pt(1, lat + dLat * 0.3, lng + dLng),
    pt(2, lat + dLat, lng + dLng * 0.4),
    pt(3, lat + dLat * 0.1, lng),
  ];

  it('uses the 512 px world: a 0.01 degree wide track on a 340 px view gets zoom 14.3', () => {
    const view = fitView([pt(0, 0, 10), pt(1, 0, 10.01)], size, PAD);
    // available width 292 px; zoom = log2(292 * 360 / (512 * 0.01)) = 14.328...
    expect(view.zoom).toBeGreaterThan(14.2);
    expect(view.zoom).toBeLessThanOrEqual(14.33);
    expect(view.center[0]).toBeCloseTo(10.005, 6);
  });

  it.each([
    ['about 300 m', 0.004, 0.0027],
    ['about 5 km', 0.07, 0.045],
    ['just below a whole zoom step', 0.0102, 0.0001],
    ['just above a whole zoom step', 0.0098, 0.0001],
    ['tall and narrow', 0.0005, 0.04],
    ['wide and flat', 0.06, 0.0004],
  ])('fits a track %s inside the view with padding', (_name, dLng, dLat) => {
    for (const lat of [0, 50, 65]) {
      const pts = track(lat, 20, dLng, dLat);
      const view = fitView(pts, size, PAD);
      let maxX = 0;
      let maxY = 0;
      for (const p of pts) {
        const o = offsetPx(p, view);
        maxX = Math.max(maxX, Math.abs(o.x));
        maxY = Math.max(maxY, Math.abs(o.y));
      }
      expect(maxX).toBeLessThanOrEqual(size.width / 2 - PAD + 0.5);
      expect(maxY).toBeLessThanOrEqual(size.height / 2 - PAD + 0.5);
      // And the track uses most of the room in its limiting direction.
      const useX = maxX / (size.width / 2 - PAD);
      const useY = maxY / (size.height / 2 - PAD);
      expect(Math.max(useX, useY)).toBeGreaterThan(0.9);
    }
  });

  it('adapts to the measured size', () => {
    const pts = track(10, 10, 0.02, 0.02);
    const small = fitView(pts, { width: 200, height: 200 }, PAD);
    const big = fitView(pts, { width: 400, height: 400 }, PAD);
    expect(big.zoom).toBeGreaterThan(small.zoom);
  });

  it('centres on the middle of the track and caps the zoom for a single point', () => {
    const view = fitView([pt(0, 12, 34)], size, PAD);
    expect(view.center[0]).toBeCloseTo(34, 8);
    expect(view.center[1]).toBeCloseTo(12, 8);
    expect(view.zoom).toBe(18);
  });

  it('never zooms out beyond the world', () => {
    expect(fitView([pt(0, -60, -170), pt(1, 60, 170)], size, PAD).zoom).toBe(0);
  });
});
