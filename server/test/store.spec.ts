import { mkdtempSync, rmSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { Store } from '../src/store';
import { PointRecord } from '../src/validate';

const T0 = Date.parse('2026-12-07T10:00:00Z');
const MIN = 60_000;
let n = 0;
const pt = (ts: number, over: Partial<PointRecord> = {}): PointRecord => ({
  uuid: `u${++n}`,
  ts,
  lat: 50,
  lng: 30,
  accuracy: null,
  speed: null,
  heading: null,
  altitude: null,
  isMoving: null,
  event: null,
  odometer: null,
  ...over,
});

describe('Store file', () => {
  it('creates the sqlite file with mode 0600', () => {
    const dir = mkdtempSync(join(tmpdir(), 'wt-db-'));
    const file = join(dir, 'locations.sqlite');
    new Store(file).close();
    expect(statSync(file).mode & 0o777).toBe(0o600);
    rmSync(dir, { recursive: true, force: true });
  });
});

describe('Store journey grouping', () => {
  let store: Store;
  beforeEach(() => {
    store = new Store(':memory:');
  });
  afterEach(() => store.close());

  it('starts a journey for the first point of a device', () => {
    const res = store.ingest('d', [pt(T0)]);
    expect(res).toMatchObject({ stored: 1, duplicates: 0 });
    expect(res.newJourneys).toHaveLength(1);
    expect(store.journeys('d')).toHaveLength(1);
  });

  it('appends points within 10 minutes to the same journey', () => {
    store.ingest('d', [pt(T0), pt(T0 + 10 * MIN), pt(T0 + 15 * MIN)]);
    const j = store.journeys('d');
    expect(j).toHaveLength(1);
    expect(j[0]).toMatchObject({ pointCount: 3, startedAt: T0, endedAt: T0 + 15 * MIN });
  });

  it('starts a new journey when the gap is over 10 minutes', () => {
    store.ingest('d', [pt(T0), pt(T0 + 10 * MIN + 1)]);
    expect(store.journeys('d')).toHaveLength(2);
  });

  it('starts a new journey on motionchange moving after a stationary point', () => {
    store.ingest('d', [
      pt(T0, { isMoving: false }),
      pt(T0 + MIN, { isMoving: true, event: 'motionchange' }),
    ]);
    expect(store.journeys('d')).toHaveLength(2);
  });

  it('keeps one journey on motionchange moving when the previous point was moving', () => {
    store.ingest('d', [
      pt(T0, { isMoving: true }),
      pt(T0 + MIN, { isMoving: true, event: 'motionchange' }),
    ]);
    expect(store.journeys('d')).toHaveLength(1);
  });

  it('keeps one journey on motionchange stationary', () => {
    store.ingest('d', [
      pt(T0, { isMoving: true }),
      pt(T0 + MIN, { isMoving: false, event: 'motionchange' }),
    ]);
    expect(store.journeys('d')).toHaveLength(1);
  });

  it('groups per device', () => {
    store.ingest('a', [pt(T0)]);
    store.ingest('b', [pt(T0 + MIN)]);
    expect(store.journeys('a')).toHaveLength(1);
    expect(store.journeys('b')).toHaveLength(1);
  });

  it('counts a duplicate uuid per device and does not store it again', () => {
    const p = pt(T0);
    store.ingest('d', [p]);
    const res = store.ingest('d', [p, pt(T0 + MIN)]);
    expect(res).toMatchObject({ stored: 1, duplicates: 1 });
    expect(store.journeys('d')[0].pointCount).toBe(2);
    expect(store.ingest('other', [p])).toMatchObject({ stored: 1, duplicates: 0 });
  });

  it('computes journey distance as a haversine sum', () => {
    store.ingest('d', [
      pt(T0, { lat: 0, lng: 0 }),
      pt(T0 + MIN, { lat: 1, lng: 0 }),
      pt(T0 + 2 * MIN, { lat: 2, lng: 0 }),
    ]);
    expect(store.journeys('d')[0].distanceM).toBeGreaterThan(222000);
    expect(store.journeys('d')[0].distanceM).toBeLessThan(222800);
  });

  it('stores nothing from a batch when a later record fails mid-batch', () => {
    const bad = { ...pt(T0 + MIN), lat: null } as unknown as PointRecord;
    expect(() => store.ingest('d', [pt(T0), bad])).toThrow();
    expect(store.devices()).toEqual([]);
    expect(store.journeys('d')).toEqual([]);
    // the store is still usable after the rollback
    expect(store.ingest('d', [pt(T0)]).stored).toBe(1);
  });

  it('stores a uuid repeated inside one batch once and counts the repeat as a duplicate', () => {
    const p = pt(T0);
    const res = store.ingest('d', [p, { ...p }, pt(T0 + MIN)]);
    expect(res).toMatchObject({ stored: 2, duplicates: 1 });
    expect(store.journeys('d')[0].pointCount).toBe(2);
    expect(store.devices()[0].pointCount).toBe(2);
  });

  it('keeps distance and point count on the journey row instead of re-reading points', () => {
    store.ingest('d', [pt(T0, { lat: 0, lng: 0 }), pt(T0 + MIN, { lat: 1, lng: 0 })]);
    const before = store.journeys('d')[0];
    (store as unknown as { db: { exec(sql: string): void } }).db.exec('DELETE FROM points');
    expect(store.journeys('d')[0]).toEqual(before);
  });

  it('computes the same distance when points arrive out of ts order', () => {
    store.ingest('d', [
      pt(T0, { lat: 0, lng: 0 }),
      pt(T0 + 2 * MIN, { lat: 2, lng: 0 }),
      pt(T0 + MIN, { lat: 1, lng: 0 }),
    ]);
    const d = store.journeys('d')[0].distanceM;
    expect(d).toBeGreaterThan(222000);
    expect(d).toBeLessThan(222800);
  });

  it('returns points ordered by ts in the API shape', () => {
    store.ingest('d', [pt(T0 + MIN, { speed: 2, isMoving: true }), pt(T0, { event: 'x' })]);
    const jid = store.journeys('d')[0].id;
    const pts = store.points(jid);
    expect(pts.map((p) => p.ts)).toEqual([T0, T0 + MIN]);
    expect(pts[1]).toEqual({
      uuid: expect.any(String),
      ts: T0 + MIN,
      lat: 50,
      lng: 30,
      accuracy: null,
      speed: 2,
      heading: null,
      isMoving: true,
      event: null,
    });
  });

  it('lists devices newest first with point counts and reports first sight', () => {
    expect(store.ingest('a', [pt(T0)]).newDevice).toBe(true);
    expect(store.ingest('a', [pt(T0 + MIN)]).newDevice).toBe(false);
    store.ingest('b', [pt(T0)]);
    const ids = store.devices().map((d) => d.id);
    expect(ids).toEqual(['b', 'a']);
    expect(store.devices()[1].pointCount).toBe(2);
  });
});

describe('Store lookups for the family store', () => {
  let store: Store;
  beforeEach(() => {
    store = new Store(':memory:');
  });
  afterEach(() => store.close());

  it('reports when each known device was last seen and leaves unknown ones out', () => {
    const before = Date.now();
    store.ingest('a', [pt(T0)]);
    store.ingest('b', [pt(T0)]);
    const seen = store.lastSeen(['a', 'b', 'nobody']);
    expect([...seen.keys()].sort()).toEqual(['a', 'b']);
    for (const t of seen.values()) {
      expect(t).toBeGreaterThanOrEqual(before);
      expect(t).toBeLessThanOrEqual(Date.now());
    }
  });

  it('answers an empty map for no ids', () => {
    store.ingest('a', [pt(T0)]);
    expect(store.lastSeen([]).size).toBe(0);
  });

  it('names the device a journey belongs to, and nothing for an unknown journey', () => {
    store.ingest('a', [pt(T0)]);
    store.ingest('b', [pt(T0)]);
    const [ja] = store.journeys('a');
    const [jb] = store.journeys('b');
    expect(store.journeyDevice(ja.id)).toBe('a');
    expect(store.journeyDevice(jb.id)).toBe('b');
    expect(store.journeyDevice(987654)).toBeUndefined();
  });
});
