const lib = require('../public/lib.js');

describe('parseTokenFromHash', () => {
  it('reads the token from #token=', () => {
    expect(lib.parseTokenFromHash('#token=abc123')).toBe('abc123');
  });
  it('reads the token among other params and decodes it', () => {
    expect(lib.parseTokenFromHash('#x=1&token=a%2Bb&y=2')).toBe('a+b');
  });
  it('returns null when there is no token', () => {
    expect(lib.parseTokenFromHash('')).toBeNull();
    expect(lib.parseTokenFromHash('#foo=bar')).toBeNull();
    expect(lib.parseTokenFromHash('#token=')).toBeNull();
  });
});

describe('formatting', () => {
  it('converts m/s to km/h with one decimal', () => {
    expect(lib.formatSpeed(10)).toBe('36.0 km/h');
  });
  it('shows a dash for unknown or negative speed', () => {
    expect(lib.formatSpeed(null)).toBe('\u2014');
    expect(lib.formatSpeed(-1)).toBe('\u2014');
  });
  it('formats accuracy in whole metres', () => {
    expect(lib.formatAccuracy(4.6)).toBe('5 m');
    expect(lib.formatAccuracy(null)).toBe('\u2014');
  });
  it('formats heading with compass point', () => {
    expect(lib.formatHeading(90)).toBe('E 90\u00b0');
    expect(lib.formatHeading(350)).toBe('N 350\u00b0');
    expect(lib.formatHeading(-1)).toBe('\u2014');
    expect(lib.formatHeading(null)).toBe('\u2014');
  });
  it('formats durations', () => {
    expect(lib.formatDuration(45000)).toBe('45 s');
    expect(lib.formatDuration(125000)).toBe('2 min 5 s');
    expect(lib.formatDuration(3725000)).toBe('1 h 2 min');
  });
  it('formats distance in km', () => {
    expect(lib.formatDistance(1234)).toBe('1.23 km');
    expect(lib.formatDistance(0)).toBe('0.00 km');
  });
  it('formats the age of the last update', () => {
    expect(lib.formatAge(3000)).toBe('3 s ago');
    expect(lib.formatAge(90000)).toBe('1 min ago');
    expect(lib.formatAge(7300000)).toBe('2 h ago');
    expect(lib.formatAge(null)).toBe('\u2014');
  });
});

describe('journeyStats', () => {
  it('sums haversine distance and duration', () => {
    // 0.01 degree of latitude is about 1111.9 m
    const pts = [
      { ts: 1000, lat: 50, lng: 30 },
      { ts: 61000, lat: 50.01, lng: 30 },
    ];
    const s = lib.journeyStats(pts);
    expect(s.count).toBe(2);
    expect(s.durationMs).toBe(60000);
    expect(s.distanceM).toBeGreaterThan(1105);
    expect(s.distanceM).toBeLessThan(1120);
  });
  it('is zero for an empty list', () => {
    expect(lib.journeyStats([])).toEqual({ count: 0, durationMs: 0, distanceM: 0 });
  });
});

describe('positionAt', () => {
  const pts = [
    { ts: 0, lat: 50, lng: 30 },
    { ts: 10000, lat: 51, lng: 32 },
    { ts: 20000, lat: 51, lng: 34 },
  ];
  it('interpolates linearly between two points', () => {
    const p = lib.positionAt(pts, 5000);
    expect(p.lat).toBeCloseTo(50.5, 6);
    expect(p.lng).toBeCloseTo(31, 6);
    expect(p.index).toBe(0);
  });
  it('clamps before the first and after the last point', () => {
    expect(lib.positionAt(pts, -5)).toMatchObject({ lat: 50, lng: 30, index: 0 });
    expect(lib.positionAt(pts, 99999)).toMatchObject({ lat: 51, lng: 34, index: 2 });
  });
  it('picks the right segment', () => {
    const p = lib.positionAt(pts, 15000);
    expect(p.lng).toBeCloseTo(33, 6);
    expect(p.index).toBe(1);
  });
  it('returns null for no points', () => {
    expect(lib.positionAt([], 0)).toBeNull();
  });
  it('handles two points with equal timestamps without NaN', () => {
    const p = lib.positionAt(
      [
        { ts: 5, lat: 1, lng: 2 },
        { ts: 5, lat: 3, lng: 4 },
      ],
      5
    );
    expect(Number.isFinite(p.lat)).toBe(true);
  });
});

describe('advanceReplay', () => {
  it('moves replay time by wall time times speed', () => {
    expect(lib.advanceReplay(1000, 200, 10, 100000)).toEqual({ t: 3000, done: false });
  });
  it('stops at the end', () => {
    expect(lib.advanceReplay(99000, 500, 60, 100000)).toEqual({ t: 100000, done: true });
  });
});

describe('appendLivePoint', () => {
  const pt = (ts: number) => ({ ts, lat: 50, lng: 30 });
  it('keeps all 5 points of a new journey that starts while an older trail is shown', () => {
    let trail = { journeyId: 'old', points: [pt(1), pt(2)] };
    for (let i = 0; i < 5; i++) trail = lib.appendLivePoint(trail, 'new', pt(100 + i), 5000).trail;
    expect(trail.journeyId).toBe('new');
    expect(trail.points.map((p: { ts: number }) => p.ts)).toEqual([100, 101, 102, 103, 104]);
  });
  it('reports a reset only when the journey id changes', () => {
    const first = lib.appendLivePoint({ journeyId: 'a', points: [pt(1)] }, 'b', pt(2), 10);
    expect(first.reset).toBe(true);
    const second = lib.appendLivePoint(first.trail, 'b', pt(3), 10);
    expect(second.reset).toBe(false);
    expect(second.trail.points).toHaveLength(2);
  });
  it('adopts the journey id without clearing when the trail has none yet', () => {
    const r = lib.appendLivePoint({ journeyId: null, points: [pt(1)] }, 'a', pt(2), 10);
    expect(r.reset).toBe(false);
    expect(r.trail).toEqual({ journeyId: 'a', points: [pt(1), pt(2)] });
  });
  it('drops the oldest points beyond the cap and flags trimmed', () => {
    let trail = { journeyId: 'a', points: [pt(1), pt(2), pt(3)] };
    const r = lib.appendLivePoint(trail, 'a', pt(4), 3);
    trail = r.trail;
    expect(trail.points.map((p: { ts: number }) => p.ts)).toEqual([2, 3, 4]);
    expect(r.trimmed).toBe(true);
  });
});

describe('mergeTrail', () => {
  const pt = (ts: number) => ({ ts, lat: 50, lng: 30 });
  it('keeps live points newer than the fetched ones for the same journey', () => {
    const cur = { journeyId: 'a', points: [pt(2), pt(3), pt(4)] };
    const m = lib.mergeTrail(cur, 'a', [pt(1), pt(2), pt(3)], 5000);
    expect(m.points.map((p: { ts: number }) => p.ts)).toEqual([1, 2, 3, 4]);
    expect(m.journeyId).toBe('a');
  });
  it('ignores the current trail when it belongs to another journey', () => {
    const m = lib.mergeTrail({ journeyId: 'b', points: [pt(9)] }, 'a', [pt(1)], 5000);
    expect(m).toEqual({ journeyId: 'a', points: [pt(1)] });
  });
  it('caps to the newest points', () => {
    const m = lib.mergeTrail({ journeyId: 'a', points: [] }, 'a', [pt(1), pt(2), pt(3)], 2);
    expect(m.points.map((p: { ts: number }) => p.ts)).toEqual([2, 3]);
  });
});

describe('advanceReplay clamping', () => {
  it('does not move backwards on a negative frame delta', () => {
    expect(lib.advanceReplay(1000, -16, 1, 5000, 0)).toEqual({ t: 1000, done: false });
  });
  it('limits a long frame gap (hidden tab) to 250 ms of wall time', () => {
    expect(lib.advanceReplay(1000, 60000, 10, 100000, 0)).toEqual({ t: 3500, done: false });
  });
  it('clamps t into [start, end]', () => {
    expect(lib.advanceReplay(-50, 0, 1, 5000, 0).t).toBe(0);
    expect(lib.advanceReplay(4990, 100, 1, 5000, 0)).toEqual({ t: 5000, done: true });
  });
});

describe('createGuard', () => {
  it('marks an older request stale once a newer one begins', () => {
    const g = lib.createGuard();
    const a = g.begin('dev1');
    const b = g.begin('dev1');
    expect(g.isCurrent(a, 'dev1')).toBe(false);
    expect(g.isCurrent(b, 'dev1')).toBe(true);
  });
  it('is stale when the device changed meanwhile', () => {
    const g = lib.createGuard();
    const a = g.begin('dev1');
    expect(g.isCurrent(a, 'dev2')).toBe(false);
  });
  it('invalidate() makes every outstanding request stale', () => {
    const g = lib.createGuard();
    const a = g.begin('dev1');
    g.invalidate();
    expect(g.isCurrent(a, 'dev1')).toBe(false);
  });
});

describe('withPointCount', () => {
  it('returns a new list with the count updated for one device only', () => {
    const list = [
      { id: 'a', pointCount: 1 },
      { id: 'b', pointCount: 7 },
    ];
    const out = lib.withPointCount(list, 'a', 4);
    expect(out).toEqual([
      { id: 'a', pointCount: 4 },
      { id: 'b', pointCount: 7 },
    ]);
    expect(list[0].pointCount).toBe(1);
  });
});

describe('accuracy filter, invalid fixes', () => {
  it('hides a negative (invalid fix) accuracy when a limit is set, keeps it when Off', () => {
    const pts = [{ accuracy: -1 }, { accuracy: 10 }];
    expect(lib.filterByAccuracy(pts, 50)).toEqual([{ accuracy: 10 }]);
    expect(lib.filterByAccuracy(pts, null)).toEqual(pts);
  });
});

describe('accuracy filter', () => {
  const pts = [
    { ts: 1, accuracy: 5 },
    { ts: 2, accuracy: 50 },
    { ts: 3, accuracy: 51 },
    { ts: 4, accuracy: null },
    { ts: 5 },
    { ts: 6, accuracy: 150 },
  ];
  it('keeps points at or better than the limit and points without accuracy', () => {
    expect(lib.filterByAccuracy(pts, 50).map((p: { ts: number }) => p.ts)).toEqual([1, 2, 4, 5]);
  });
  it('keeps everything when the filter is off', () => {
    expect(lib.filterByAccuracy(pts, null)).toHaveLength(6);
  });
  it('does not change the input array', () => {
    const copy = pts.slice();
    lib.filterByAccuracy(pts, 20);
    expect(pts).toEqual(copy);
  });
});

describe('accuracy threshold setting', () => {
  it('offers Off, 20, 50 and 100 m with 50 as default', () => {
    expect(lib.ACCURACY_CHOICES).toEqual([null, 20, 50, 100]);
    expect(lib.DEFAULT_MAX_ACCURACY).toBe(50);
  });
  it('parses stored values', () => {
    expect(lib.parseMaxAccuracy('20')).toBe(20);
    expect(lib.parseMaxAccuracy('100')).toBe(100);
    expect(lib.parseMaxAccuracy('off')).toBeNull();
  });
  it('falls back to 50 for a missing or unknown stored value', () => {
    expect(lib.parseMaxAccuracy(null)).toBe(50);
    expect(lib.parseMaxAccuracy('')).toBe(50);
    expect(lib.parseMaxAccuracy('75')).toBe(50);
    expect(lib.parseMaxAccuracy('abc')).toBe(50);
  });
  it('serializes values for storage', () => {
    expect(lib.serializeMaxAccuracy(null)).toBe('off');
    expect(lib.serializeMaxAccuracy(20)).toBe('20');
  });
});

describe('accuracyRadius', () => {
  it('uses the accuracy in metres as the circle radius', () => {
    expect(lib.accuracyRadius(12.5)).toBe(12.5);
  });
  it('gives no circle for missing, zero, negative or non-finite accuracy', () => {
    expect(lib.accuracyRadius(null)).toBeNull();
    expect(lib.accuracyRadius(undefined)).toBeNull();
    expect(lib.accuracyRadius(0)).toBeNull();
    expect(lib.accuracyRadius(-3)).toBeNull();
    expect(lib.accuracyRadius(NaN)).toBeNull();
  });
});
