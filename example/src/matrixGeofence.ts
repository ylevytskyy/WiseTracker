// Pure helpers of the matrix driver's geofence commands (scripts/geofence-matrix.sh). Nothing here returns or
// prints an identifier or a coordinate: counts and booleans only.
/** The count of stored geofences and whether every entry state and hit counter is zero. */
export function summarizeGeofenceList(
  list: { entryState?: number; hits?: number; [key: string]: unknown }[]
): {
  count: number;
  allZero: boolean;
} {
  return {
    count: list.length,
    allZero: list.every((g) => g.entryState === 0 && g.hits === 0),
  };
}

type ChangeEvent = { on?: { identifier?: string }[]; off?: string[] };
export type EventSummary = { on: number; off: number; overlap: number; active: number };

/** Buffers `geofenceschange` events; drain() reports each as counts, with the running active-set size. */
export class GeofenceEventLog {
  private active = new Set<string>();
  private pending: EventSummary[] = [];

  push(event: ChangeEvent): void {
    const on = Array.isArray(event?.on) ? event.on.map((g) => String(g?.identifier)) : [];
    const off = Array.isArray(event?.off) ? event.off.map(String) : [];
    const onSet = new Set(on);
    const overlap = new Set(off.filter((id) => onSet.has(id))).size;
    for (const id of off) this.active.delete(id);
    for (const id of on) this.active.add(id);
    this.pending.push({ on: on.length, off: off.length, overlap, active: this.active.size });
  }

  drain(): { events: EventSummary[] } {
    return { events: this.pending.splice(0, this.pending.length) };
  }
}

/** How many geofences are inside (JS reads a pending exit as inside) and the sum of their hits. Counts only. */
export function summarizeGeofenceStates(list: { entryState?: number; hits?: number }[]): {
  inside: number;
  hits: number;
} {
  return {
    inside: list.filter((g) => g.entryState === 1).length,
    hits: list.reduce((sum, g) => sum + (typeof g.hits === 'number' ? g.hits : 0), 0),
  };
}

const ACTIONS = new Set(['ENTER', 'EXIT', 'DWELL']);
const action = (v: unknown): string => (typeof v === 'string' && ACTIONS.has(v) ? v : 'OTHER');
const reason = (v: unknown): string =>
  typeof v === 'string' && /^geofence-[a-z-]+$/.test(v) ? v : 'other';

export type TransitionSummary =
  { kind: 'geofence'; action: string } | { kind: 'filter'; action: string; reason: string };

/**
 * Buffers the `geofence` events and the geofence rejections of `locationfilter` in arrival order; drain() reports each as its
 * kind, action and (for a rejection) reason only. No identifier, location or extras ever leaves it.
 */
export class TransitionEventLog {
  private pending: TransitionSummary[] = [];

  pushGeofence(event: Record<string, unknown>): void {
    this.pending.push({ kind: 'geofence', action: action(event?.action) });
  }

  /** Only rejections of a geofence transition (they carry an action) are kept. */
  pushFilter(event: Record<string, unknown>): void {
    if (event?.action === undefined) return;
    this.pending.push({
      kind: 'filter',
      action: action(event.action),
      reason: reason(event.reason),
    });
  }

  drain(): { events: TransitionSummary[] } {
    return { events: this.pending.splice(0, this.pending.length) };
  }
}
