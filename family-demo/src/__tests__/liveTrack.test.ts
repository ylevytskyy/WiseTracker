import { ApiError } from '../api';
import {
  circlePolygon,
  followChild,
  latestRequest,
  liveStatusLabel,
  unpairIgnoringGone,
  emptyLive,
  journeysToLoad,
  liveView,
  reduceLive,
  startOfLocalDay,
  type LiveEvent,
  type LivePoint,
  type LiveState,
} from '../liveTrack';

// "Today" is 2026-12-10 in the machine's own time zone, so the tests hold in any zone.
const midnight = new Date(2026, 11, 10, 0, 0, 0, 0).getTime();
const at = (h: number, m = 0, s = 0) => new Date(2026, 11, 10, h, m, s, 0).getTime();
const point = (uuid: string, ts: number, lat: number, lng: number, accuracy: number | null = 12) =>
  ({ uuid, ts, lat, lng, accuracy }) satisfies LivePoint;
const noon = at(12);
const run = (events: LiveEvent[], from: LiveState = emptyLive) => events.reduce(reduceLive, from);

describe('live view of a child', () => {
  it('has no marker, no track and no banner before any point', () => {
    expect(liveView(emptyLive, at(12))).toEqual({
      marker: null,
      todayTrack: [],
      ageLabel: 'No position yet',
      banner: null,
    });
  });

  it('puts the marker on the newest loaded point and keeps only today in the track', () => {
    const yesterday = point('a', midnight - 1, 1, 1);
    const first = point('b', midnight, 2, 2);
    const second = point('c', at(9), 3, 4, 8);
    const state = run([
      {
        type: 'loaded',
        points: [second, yesterday, first],
        paused: false,
        requestedAt: at(8),
        now: noon,
      },
    ]);
    const view = liveView(state, at(9, 0, 30));
    expect(view.marker).toEqual({ lat: 3, lng: 4, accuracy: 8, ts: at(9) });
    expect(view.todayTrack.map((p) => p.uuid)).toEqual(['b', 'c']);
  });

  it('moves the marker and extends the track on a location event', () => {
    const state = run([
      {
        type: 'loaded',
        points: [point('a', at(9), 1, 1)],
        paused: false,
        requestedAt: at(8),
        now: noon,
      },
      { type: 'location', now: noon, point: point('b', at(9, 1), 5, 6, 20) },
    ]);
    const view = liveView(state, at(9, 1, 5));
    expect(view.marker).toEqual({ lat: 5, lng: 6, accuracy: 20, ts: at(9, 1) });
    expect(view.todayTrack.map((p) => p.uuid)).toEqual(['a', 'b']);
  });

  it('counts a point once when it arrives by event and again in the loaded list', () => {
    const p = point('a', at(9), 1, 1);
    const state = run([
      { type: 'location', now: noon, point: p },
      {
        type: 'loaded',
        points: [p, point('b', at(8), 2, 2)],
        paused: false,
        requestedAt: at(8),
        now: noon,
      },
      { type: 'location', now: noon, point: p },
    ]);
    expect(liveView(state, at(9, 1)).todayTrack.map((x) => x.uuid)).toEqual(['b', 'a']);
  });

  it('keeps the marker on the newest point when an older one arrives late', () => {
    const state = run([
      { type: 'location', now: noon, point: point('new', at(9, 5), 7, 7) },
      { type: 'location', now: noon, point: point('old', at(9, 1), 8, 8) },
    ]);
    const view = liveView(state, at(9, 6));
    expect(view.marker?.ts).toBe(at(9, 5));
    expect(view.todayTrack.map((p) => p.uuid)).toEqual(['old', 'new']);
  });

  it('shows Paused by child after a pause event and clears it on resume', () => {
    const paused = run([{ type: 'pause', paused: true, at: at(9) }]);
    expect(liveView(paused, at(9, 1)).banner).toBe('Paused by child');
    const resumed = reduceLive(paused, { type: 'pause', paused: false, at: at(9, 2) });
    expect(liveView(resumed, at(9, 3)).banner).toBeNull();
  });

  it('takes the paused flag of the children list unless a pause event already said otherwise', () => {
    expect(
      liveView(
        run([{ type: 'loaded', points: [], paused: true, requestedAt: at(8), now: noon }]),
        at(9)
      ).banner
    ).toBe('Paused by child');
    const resumedFirst = run([
      { type: 'pause', paused: false, at: at(9) },
      { type: 'loaded', points: [], paused: true, requestedAt: at(8), now: noon },
    ]);
    expect(liveView(resumedFirst, at(9, 1)).banner).toBeNull();
  });

  it('shows Not paired after unpaired, over a pause, and nothing brings the child back', () => {
    const state = run([
      { type: 'pause', paused: true, at: at(9) },
      { type: 'unpaired' },
      { type: 'pause', paused: false, at: at(9, 1) },
      { type: 'location', now: noon, point: point('late', at(9, 2), 1, 1) },
    ]);
    const view = liveView(state, at(9, 3));
    expect(view.banner).toBe('Not paired');
    expect(view.marker).toBeNull();
  });

  it('keeps the last marker when the child is unpaired', () => {
    const state = run([
      { type: 'location', now: noon, point: point('a', at(9), 1, 2) },
      { type: 'unpaired' },
    ]);
    expect(liveView(state, at(9, 1)).marker?.lat).toBe(1);
  });

  it('passes a preset event through without touching the marker or banner', () => {
    const change = {
      preset: 'precise',
      state: 'pending',
      queuedAt: 5,
      deliveredAt: null,
      appliedAt: null,
    } as const;
    const before = run([{ type: 'location', now: noon, point: point('a', at(9), 1, 2) }]);
    const after = reduceLive(before, { type: 'preset', presetChange: change, preset: 'balanced' });
    expect(after.presetChange).toEqual(change);
    expect(after.preset).toBe('balanced');
    expect(liveView(after, at(9, 1))).toEqual(liveView(before, at(9, 1)));
  });

  it('keeps the held preset when a queued change arrives without one (applied event landed during the POST)', () => {
    const applied = {
      preset: 'precise',
      state: 'applied',
      queuedAt: 100,
      deliveredAt: 110,
      appliedAt: 120,
    } as const;
    const queued = {
      preset: 'powerSaving',
      state: 'pending',
      queuedAt: 130,
      deliveredAt: null,
      appliedAt: null,
    } as const;
    // the applied event landed while the POST was in flight; the screen's old snapshot said balanced
    let s = reduceLive(emptyLive, { type: 'preset', presetChange: applied, preset: 'precise' });
    s = reduceLive(s, { type: 'preset', presetChange: queued });
    expect(s.preset).toBe('precise');
    expect(s.presetChange).toEqual(queued);
  });

  it('remembers when this phone saw a change become Delivered, not the server clock', () => {
    const delivered = {
      preset: 'precise',
      state: 'delivered',
      queuedAt: 100,
      deliveredAt: 110,
      appliedAt: null,
    } as const;
    let s = reduceLive(emptyLive, {
      type: 'preset',
      presetChange: delivered,
      preset: 'balanced',
      now: 5000,
    });
    expect(s.deliveredSeenAt).toBe(5000);
    s = reduceLive(s, { type: 'preset', presetChange: delivered, preset: 'balanced', now: 9000 });
    expect(s.deliveredSeenAt).toBe(5000);
    s = reduceLive(s, {
      type: 'preset',
      presetChange: { ...delivered, state: 'applied', appliedAt: 120 },
      preset: 'precise',
      now: 9500,
    });
    expect(s.deliveredSeenAt).toBeNull();
  });

  const base = (over: object) =>
    ({
      preset: 'precise',
      state: 'pending',
      queuedAt: 100,
      deliveredAt: null,
      appliedAt: null,
      ...over,
    }) as const;

  it('takes the preset from the first load and lets a fresher live event replace it', () => {
    const loaded = reduceLive(emptyLive, {
      type: 'loaded',
      points: [],
      paused: false,
      requestedAt: 1,
      now: noon,
      preset: 'balanced',
      presetChange: base({ state: 'pending' }),
    });
    expect(loaded.presetChange?.state).toBe('pending');
    const live = reduceLive(loaded, {
      type: 'preset',
      preset: 'precise',
      presetChange: base({ state: 'applied', deliveredAt: 110, appliedAt: 120 }),
    });
    expect(live.presetChange?.state).toBe('applied');
    expect(live.preset).toBe('precise');
  });

  it('ignores a load or event that is older than what the state already holds', () => {
    const applied = reduceLive(emptyLive, {
      type: 'preset',
      preset: 'precise',
      presetChange: base({ state: 'applied', deliveredAt: 110, appliedAt: 120 }),
    });
    const afterOldRead = reduceLive(applied, {
      type: 'loaded',
      points: [],
      paused: false,
      requestedAt: 1,
      now: noon,
      preset: 'balanced',
      presetChange: base({ state: 'pending' }),
    });
    expect(afterOldRead.presetChange?.state).toBe('applied');
    const afterOldEvent = reduceLive(applied, {
      type: 'preset',
      preset: 'balanced',
      presetChange: base({ state: 'delivered', deliveredAt: 110 }),
    });
    expect(afterOldEvent.presetChange?.state).toBe('applied');
  });

  it.each([
    [3, 'just now'],
    [30, '30 s ago'],
    [3 * 60 + 10, '3 min ago'],
    [2 * 3600 + 5, '2 h ago'],
  ])('labels a position %i s old as "%s"', (seconds, label) => {
    const state = run([{ type: 'location', now: noon, point: point('a', at(9), 1, 1) }]);
    expect(liveView(state, at(9) + seconds * 1000).ageLabel).toBe(label);
  });

  it('drops the previous day from the track once local midnight passes', () => {
    const state = run([
      { type: 'location', now: noon, point: point('late', at(23, 59), 1, 1) },
      { type: 'location', now: noon, point: point('early', at(23, 59, 30), 1, 2) },
    ]);
    expect(liveView(state, at(23, 59, 40)).todayTrack).toHaveLength(2);
    const nextDay = new Date(2026, 11, 11, 0, 0, 10, 0).getTime();
    const view = liveView(state, nextDay);
    expect(view.todayTrack).toEqual([]);
    expect(view.marker?.ts).toBe(at(23, 59, 30));
  });
});

describe('pause state across reloads and races', () => {
  const loadedAt = (requestedAt: number, paused: boolean): LiveEvent => ({
    type: 'loaded',
    points: [],
    paused,
    requestedAt,
    now: noon,
  });

  it('takes the server flag on a reload, so a stale Paused by child banner goes away', () => {
    const state = run([
      loadedAt(at(9), false),
      { type: 'pause', paused: true, at: at(9, 1) },
      loadedAt(at(9, 2), false),
    ]);
    expect(liveView(state, at(9, 3)).banner).toBeNull();
  });

  it('takes a paused flag on a reload after the child resumed', () => {
    const state = run([{ type: 'pause', paused: false, at: at(9, 1) }, loadedAt(at(9, 2), true)]);
    expect(liveView(state, at(9, 3)).banner).toBe('Paused by child');
  });

  it('keeps a pause event that arrived while the load was in flight', () => {
    const state = run([{ type: 'pause', paused: true, at: at(9, 0, 5) }, loadedAt(at(9), false)]);
    expect(liveView(state, at(9, 1)).banner).toBe('Paused by child');
  });

  it('lets a pause event that comes after the load result win', () => {
    const state = run([loadedAt(at(9), false), { type: 'pause', paused: true, at: at(9, 1) }]);
    expect(liveView(state, at(9, 2)).banner).toBe('Paused by child');
  });
});

describe('state does not grow across days', () => {
  const nextDay = new Date(2026, 11, 11, 0, 5, 0, 0).getTime();
  it('drops points from before local midnight when a location event arrives', () => {
    const state = run([
      { type: 'location', now: noon, point: point('y1', at(23, 0), 1, 1) },
      { type: 'location', now: noon, point: point('y2', at(23, 30), 1, 2) },
      { type: 'location', now: nextDay, point: point('t1', nextDay - 1000, 1, 3) },
    ]);
    expect(state.points.map((p) => p.uuid)).toEqual(['t1']);
  });
  it('drops them on a reload too, but keeps the newest point for the marker', () => {
    const state = run([
      { type: 'location', now: noon, point: point('y1', at(23, 0), 1, 1) },
      { type: 'loaded', points: [], paused: false, requestedAt: nextDay, now: nextDay },
    ]);
    expect(state.points.map((p) => p.uuid)).toEqual(['y1']);
    expect(liveView(state, nextDay).marker?.lng).toBe(1);
  });
  it('keeps merged points sorted by time', () => {
    const state = run([
      { type: 'location', now: noon, point: point('c', at(9, 3), 1, 1) },
      { type: 'location', now: noon, point: point('a', at(9, 1), 1, 1) },
      {
        type: 'loaded',
        points: [point('d', at(9, 4), 1, 1), point('b', at(9, 2), 1, 1)],
        paused: false,
        requestedAt: at(8),
        now: noon,
      },
    ]);
    expect(state.points.map((p) => p.uuid)).toEqual(['a', 'b', 'c', 'd']);
  });
});

describe('live status of the channel', () => {
  const fakeChannel = (ok: boolean | Error) => ({
    watch: async () => {
      if (ok instanceof Error) throw ok;
      return ok;
    },
    close: () => {},
  });
  it('says Live updates on only when connected and the watch was accepted', async () => {
    const accepted = await followChild(fakeChannel(true), 'c1');
    expect(liveStatusLabel(true, accepted)).toBe('Live updates on');
    expect(liveStatusLabel(true, 'pending')).toBe('Live updates on');
    expect(liveStatusLabel(false, accepted)).toBe('Live updates reconnecting...');
  });
  it('says Live updates unavailable when the server refuses the watch', async () => {
    const refused = await followChild(fakeChannel(false), 'c1');
    expect(liveStatusLabel(true, refused)).toBe('Live updates unavailable');
  });
  it('treats a watch that throws as refused', async () => {
    expect(await followChild(fakeChannel(new Error('x')), 'c1')).toBe('refused');
  });
});

describe('latestRequest', () => {
  it('only the newest request is current', () => {
    const guard = latestRequest();
    const first = guard.start();
    const second = guard.start();
    expect(guard.isCurrent(first)).toBe(false);
    expect(guard.isCurrent(second)).toBe(true);
  });
  it('invalidate makes every earlier request stale', () => {
    const guard = latestRequest();
    const first = guard.start();
    guard.invalidate();
    expect(guard.isCurrent(first)).toBe(false);
  });
});

describe('unpairIgnoringGone', () => {
  it('treats a 404 as already unpaired', async () => {
    await expect(
      unpairIgnoringGone(async () => {
        throw new ApiError(404, 'gone');
      })
    ).resolves.toBeUndefined();
  });
  it('still reports other failures', async () => {
    await expect(
      unpairIgnoringGone(async () => {
        throw new ApiError(500, 'boom');
      })
    ).rejects.toMatchObject({ status: 500 });
    await expect(
      unpairIgnoringGone(async () => {
        throw new Error('offline');
      })
    ).rejects.toThrow('offline');
  });
});

describe('startOfLocalDay', () => {
  it('is local midnight of the given moment', () => {
    expect(startOfLocalDay(at(17, 45, 12))).toBe(midnight);
    expect(startOfLocalDay(midnight)).toBe(midnight);
  });
});

describe('journeysToLoad', () => {
  const j = (id: number, endedAt: number) => ({ id, endedAt });
  it('picks the journeys that end today or later', () => {
    const list = [j(3, at(10)), j(2, midnight), j(1, midnight - 1)];
    expect(journeysToLoad(list, at(12)).map((x) => x.id)).toEqual([3, 2]);
  });
  it('falls back to the newest journey so the marker still shows the last known position', () => {
    const list = [j(2, midnight - 5000), j(1, midnight - 90000)];
    expect(journeysToLoad(list, at(12)).map((x) => x.id)).toEqual([2]);
  });
  it('loads nothing when the child has no journey', () => {
    expect(journeysToLoad([], at(12))).toEqual([]);
  });
});

describe('circlePolygon', () => {
  const lat = 50;
  const lng = 30;
  const ringOf = () => circlePolygon(lat, lng, 200);
  it('is a closed ring', () => {
    const ring = ringOf();
    expect(ring.length).toBeGreaterThanOrEqual(33);
    expect(ring[0]).toEqual(ring[ring.length - 1]);
  });
  it('keeps every vertex about the radius in metres from the centre', () => {
    for (const [x, y] of ringOf()) {
      const north = (y - lat) * 111320;
      const east = (x - lng) * 111320 * Math.cos((lat * Math.PI) / 180);
      expect(Math.hypot(north, east)).toBeGreaterThan(198);
      expect(Math.hypot(north, east)).toBeLessThan(202);
    }
  });
  it('uses [lng, lat] order, so the east-most vertex has the larger first value', () => {
    const ring = ringOf();
    const xs = ring.map((v) => v[0]);
    expect(Math.max(...xs)).toBeGreaterThan(lng);
    expect(Math.max(...ring.map((v) => v[1]))).toBeGreaterThan(lat);
  });
});
