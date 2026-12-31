import { ApiError, type LiveChannel, type PresetChange, type PresetName } from './api';
import { uploadAge } from './childTracking';

export type LivePoint = {
  uuid: string;
  ts: number;
  lat: number;
  lng: number;
  accuracy: number | null;
};

export type LiveEvent =
  /** requestedAt: when the load started; now: when its result arrived (both local ms). */
  | {
      type: 'loaded';
      points: LivePoint[];
      paused: boolean;
      requestedAt: number;
      now: number;
      /** The REST read's last applied preset and latest change; used only when no fresher one is held. */
      preset?: PresetName;
      presetChange?: PresetChange | null;
    }
  /** now: local ms; the live channel leaves it out and the clock is read on arrival. */
  | { type: 'location'; point: LivePoint; now?: number }
  | { type: 'pause'; paused: boolean; at: number }
  | { type: 'unpaired' }
  /** preset: left out by a queued change, the held one stays; now: local ms, read on arrival when left out. */
  | { type: 'preset'; presetChange: PresetChange; preset?: PresetName; now?: number };

export type LiveState = {
  points: LivePoint[];
  paused: boolean;
  /** Server time of the last pause event, null before any. */
  pauseAt: number | null;
  unpaired: boolean;
  preset: PresetName | null;
  presetChange: PresetChange | null;
  /** Local ms when this phone saw the held change become Delivered (the server clock may differ), else null. */
  deliveredSeenAt: number | null;
};

export type LiveView = {
  marker: { lat: number; lng: number; accuracy: number | null; ts: number } | null;
  todayTrack: LivePoint[];
  ageLabel: string;
  banner: 'Paused by child' | 'Not paired' | null;
};

/** When a change last moved (server ms): newer stamps replace older ones. */
const stamp = (c: PresetChange | null) =>
  c === null ? -1 : Math.max(c.queuedAt, c.deliveredAt ?? 0, c.appliedAt ?? 0);

const RANK = { pending: 0, delivered: 1, applied: 2 } as const;

/** True when `next` is at least as fresh as `held` (same stamp: the further state wins). */
function notOlder(next: PresetChange | null, held: PresetChange | null): boolean {
  if (held === null) return true;
  if (next === null) return false;
  const a = stamp(next);
  const b = stamp(held);
  return a !== b ? a > b : RANK[next.state] >= RANK[held.state];
}

export const emptyLive: LiveState = {
  points: [],
  paused: false,
  pauseAt: null,
  unpaired: false,
  preset: null,
  presetChange: null,
  deliveredSeenAt: null,
};

/** When this phone first saw `next` Delivered: kept while it is the same delivered change, else now. */
function seenAt(state: LiveState, next: PresetChange | null, now: number): number | null {
  if (next === null || next.state !== 'delivered') return null;
  const held = state.presetChange;
  const same =
    held !== null &&
    held.state === 'delivered' &&
    held.queuedAt === next.queuedAt &&
    held.preset === next.preset;
  return same && state.deliveredSeenAt !== null ? state.deliveredSeenAt : now;
}

/**
 * Adds points to a list kept sorted by time with each uuid once, and drops those from before dayStart
 * (the newest point stays, it is the marker). Linear in the list size.
 */
function merge(points: LivePoint[], added: LivePoint[], dayStart: number): LivePoint[] {
  const seen = new Set(points.map((p) => p.uuid));
  const fresh = added
    .filter((p) => !seen.has(p.uuid) && seen.add(p.uuid))
    .sort((a, b) => a.ts - b.ts);
  const merged: LivePoint[] = [];
  let i = 0;
  let j = 0;
  while (i < points.length || j < fresh.length) {
    const takeOld = j >= fresh.length || (i < points.length && points[i].ts <= fresh[j].ts);
    merged.push(takeOld ? points[i++] : fresh[j++]);
  }
  const today = merged.filter((p) => p.ts >= dayStart);
  if (today.length === merged.length) return fresh.length === 0 ? points : merged;
  return today.length > 0 ? today : merged.slice(-1);
}

/**
 * Folds one loaded list or live event into the state. Once unpaired, nothing changes it.
 * Times from the server (a pause's `at`) and from this phone are compared as they are; the demo's
 * phone and server clocks are assumed to agree to within a few seconds.
 */
export function reduceLive(state: LiveState, event: LiveEvent): LiveState {
  if (state.unpaired) return state;
  switch (event.type) {
    case 'loaded': {
      // The list's flag was read after `requestedAt`; only a pause event newer than that is fresher.
      const newerPause = state.pauseAt !== null && state.pauseAt > event.requestedAt;
      const loadedPreset =
        event.preset !== undefined && notOlder(event.presetChange ?? null, state.presetChange)
          ? {
              preset: event.preset,
              presetChange: event.presetChange ?? null,
              deliveredSeenAt: seenAt(state, event.presetChange ?? null, event.now),
            }
          : {};
      return {
        ...state,
        ...loadedPreset,
        points: merge(state.points, event.points, startOfLocalDay(event.now)),
        paused: newerPause ? state.paused : event.paused,
      };
    }
    case 'location':
      return {
        ...state,
        points: merge(state.points, [event.point], startOfLocalDay(event.now ?? Date.now())),
      };
    case 'pause':
      return { ...state, paused: event.paused, pauseAt: event.at };
    case 'unpaired':
      return { ...state, unpaired: true };
    case 'preset':
      return notOlder(event.presetChange, state.presetChange)
        ? {
            ...state,
            preset: event.preset ?? state.preset,
            presetChange: event.presetChange,
            deliveredSeenAt: seenAt(state, event.presetChange, event.now ?? Date.now()),
          }
        : state;
  }
}

/** What the map shows at `now`: the newest point, today's track (since local midnight), age and banner. */
export function liveView(state: LiveState, now: number): LiveView {
  const last = state.points[state.points.length - 1];
  const dayStart = startOfLocalDay(now);
  return {
    marker: last ? { lat: last.lat, lng: last.lng, accuracy: last.accuracy, ts: last.ts } : null,
    todayTrack: state.points.filter((p) => p.ts >= dayStart),
    ageLabel: last ? uploadAge(last.ts, now) : 'No position yet',
    banner: state.unpaired ? 'Not paired' : state.paused ? 'Paused by child' : null,
  };
}

export function startOfLocalDay(now: number): number {
  const d = new Date(now);
  d.setHours(0, 0, 0, 0);
  return d.getTime();
}

/** Journeys to read points from: those ending today or later, else the newest one (for the marker). */
export function journeysToLoad<J extends { endedAt: number }>(journeys: J[], now: number): J[] {
  const dayStart = startOfLocalDay(now);
  const today = journeys.filter((j) => j.endedAt >= dayStart);
  return today.length > 0 ? today : journeys.slice(0, 1);
}

const METRES_PER_DEGREE = 111320;

/** A closed GeoJSON ring ([lng, lat]) approximating a circle of radiusM metres around a point. */
export function circlePolygon(lat: number, lng: number, radiusM: number): [number, number][] {
  const steps = 64;
  const lngScale = METRES_PER_DEGREE * Math.max(Math.cos((lat * Math.PI) / 180), 0.01);
  const ring: [number, number][] = [];
  for (let i = 0; i < steps; i++) {
    const a = (2 * Math.PI * i) / steps;
    ring.push([
      lng + (radiusM * Math.cos(a)) / lngScale,
      lat + (radiusM * Math.sin(a)) / METRES_PER_DEGREE,
    ]);
  }
  ring.push(ring[0]);
  return ring;
}

export type WatchState = 'pending' | 'ok' | 'refused';

/** Asks the live channel to follow a child; a refusal or failure is 'refused'. */
export async function followChild(
  channel: Pick<LiveChannel, 'watch'>,
  childId: string
): Promise<WatchState> {
  try {
    return (await channel.watch(childId)) ? 'ok' : 'refused';
  } catch {
    return 'refused';
  }
}

export function liveStatusLabel(connected: boolean, watch: WatchState): string {
  if (watch === 'refused') return 'Live updates unavailable';
  return connected ? 'Live updates on' : 'Live updates reconnecting...';
}

/** Numbers requests so a response is used only while no newer request was started (or invalidated). */
export function latestRequest() {
  let latest = 0;
  return {
    start: () => ++latest,
    isCurrent: (id: number) => id === latest,
    invalidate: () => {
      latest += 1;
    },
  };
}

/** Runs an unpair; a 404 means the child is already gone, which is the wanted result. */
export async function unpairIgnoringGone(unpair: () => Promise<void>): Promise<void> {
  try {
    await unpair();
  } catch (e) {
    if (!(e instanceof ApiError && e.status === 404)) throw e;
  }
}
