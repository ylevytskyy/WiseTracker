// Pure helpers for the journey screen: wording, limits and which buttons to offer.
// Counts, times and status names only; coordinates never pass through here.
import type { GapInfo, JourneyStatusName, PauseReason } from 'wisetracker';

export const LIMIT_OPTIONS: readonly number[] = [60000, 180000, 300000, 900000];
/** The 3 minute limit, which the end-to-end flows rely on. */
export const DEFAULT_LIMIT_MS = 180000;

export type Tone = 'good' | 'busy' | 'warn' | 'muted';

function formatSpan(ms: number): string {
  const s = Math.max(0, Math.floor(ms / 1000));
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} min`;
  return `${Math.floor(m / 60)} h`;
}

/** "none yet" when no location arrived, else how long ago the latest one was recorded. */
export function formatAge(ageMs: number | null): string {
  return ageMs === null ? 'none yet' : `${formatSpan(ageMs)} ago`;
}

export function formatLimit(limitMs: number): string {
  return formatSpan(limitMs);
}

const REASONS: Record<PauseReason, string> = {
  accessReduced: 'Access reduced',
  locationServicesOff: 'Location Services off',
  processEnded: 'App process ended',
  saveFailed: 'Save failed',
  trackingFailed: 'Tracking failed',
};

export function describeGap(gap: GapInfo): string {
  const length = gap.toMs === null ? 'ongoing' : formatSpan(gap.toMs - gap.fromMs);
  return `${REASONS[gap.reason]}, ${length}`;
}

const RUNNING: readonly string[] = ['starting', 'active', 'paused', 'needsResume', 'ending'];

export function canStart(status: string): boolean {
  return !RUNNING.includes(status);
}

export function canEnd(offers: readonly string[]): boolean {
  return offers.includes('end');
}

export function canResume(offers: readonly string[]): boolean {
  return offers.includes('resume');
}

export function statusTone(status: JourneyStatusName | 'none'): Tone {
  switch (status) {
    case 'active':
      return 'good';
    case 'starting':
    case 'ending':
      return 'busy';
    case 'paused':
    case 'needsResume':
      return 'warn';
    default:
      return 'muted';
  }
}

/** The newest recorded time (the phone's wall clock) among saved locations, or null when none. */
export function latestRecordedAt(recordedAtMs: readonly number[]): number | null {
  return recordedAtMs.length === 0 ? null : Math.max(...recordedAtMs);
}

/** A delay only matters while the journey is active. */
export function showDelayed(delayed: boolean, status: string): boolean {
  return delayed && status === 'active';
}
