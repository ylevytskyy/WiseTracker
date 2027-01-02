import type { AccessState, TrackingConfig } from 'wisetracker';

import type { PresetName } from './api';
import type { Session } from './setup';

type Child = Extract<Session, { role: 'child' }>;

const UPLOAD_PATH = '/api/locations';

/** The Balanced preset: all five keys (equal to server/src/presets.ts, locked by a test). */
const BALANCED_GEOLOCATION = {
  desiredAccuracy: 10,
  distanceFilter: 10,
  disableElasticity: false,
  locationUpdateInterval: 1000,
  fastestLocationUpdateInterval: -1,
};

/**
 * Sharing continues until the child pauses or the parent unpairs, so the engine must survive the OS killing the app and
 * a reboot: with the library defaults (stopOnTerminate true, startOnBoot false) a background start after a kill, and a
 * restart after a reboot, stop tracking and remove every wake registration. Equal to what iOS needs for its wake
 * sources (docs/spec.md, section 7.1). The sticky notification (Android) keeps the service running while the phone is
 * still: without it Android gives the app no step or motion events, and the start of a walk goes unnoticed.
 */
const SURVIVING_APP = {
  stopOnTerminate: false,
  startOnBoot: true,
  notification: { sticky: true },
};

const LOG_LEVELS = ['Off', 'Error', 'Warning', 'Info', 'Debug', 'Verbose'] as const;

/** Days the engine keeps log lines when the diagnostic flag is on (the engine default). */
const LOG_MAX_DAYS = 3;

/**
 * The diagnostic logger keys from the build-time EXPO_PUBLIC_WT_LOG_LEVEL flag (a level name in any letter case), or
 * null when it is unset, empty or not a level name. The flag is read here, at call time, as a static
 * process.env.EXPO_PUBLIC_ reference so Expo inlines it into the bundle.
 */
export function diagnosticLogger(): { logLevel: string; logMaxDays: number } | null {
  const raw = process.env.EXPO_PUBLIC_WT_LOG_LEVEL?.trim().toLowerCase();
  const level = LOG_LEVELS.find((l) => l.toLowerCase() === raw);
  return level ? { logLevel: level, logMaxDays: LOG_MAX_DAYS } : null;
}

const PRESETS: readonly PresetName[] = ['precise', 'balanced', 'powerSaving'];

/**
 * The tracking config of a paired child: batches to <url>/api/locations with the child token and the Balanced
 * preset. The token appears only in the Authorization header, never in params or extras.
 */
export function buildChildConfig(session: Child): TrackingConfig {
  const logger = diagnosticLogger();
  return {
    ...(logger ? { logger } : {}),
    app: { ...SURVIVING_APP },
    geolocation: { ...BALANCED_GEOLOCATION },
    http: {
      url: session.url.replace(/\/+$/, '') + UPLOAD_PATH,
      method: 'POST',
      autoSync: true,
      batchSync: true,
      maxBatchSize: 50,
      headers: { Authorization: `Bearer ${session.childToken}`, 'X-Preset': 'balanced' },
    },
  };
}

/** True when the stored `app` group already has the keys that keep sharing alive. */
export function survivesOs(state: Record<string, unknown>): boolean {
  const app = state.app;
  if (typeof app !== 'object' || app === null) return false;
  const a = app as Record<string, unknown>;
  const notification = a.notification as Record<string, unknown> | null | undefined;
  return (
    a.stopOnTerminate === SURVIVING_APP.stopOnTerminate &&
    a.startOnBoot === SURVIVING_APP.startOnBoot &&
    notification?.sticky === SURVIVING_APP.notification.sticky
  );
}

/** True when the stored `logger` group already has the wanted level (in any letter case) and max days. */
export function loggerMatches(
  state: Record<string, unknown>,
  wanted: { logLevel: string; logMaxDays: number }
): boolean {
  const logger = state.logger;
  if (typeof logger !== 'object' || logger === null) return false;
  const l = logger as Record<string, unknown>;
  return (
    typeof l.logLevel === 'string' &&
    l.logLevel.trim().toLowerCase() === wanted.logLevel.toLowerCase() &&
    l.logMaxDays === wanted.logMaxDays
  );
}

/** The preset a stored state runs, from its X-Preset upload header; Balanced when it names none. */
export function presetFromState(state: Record<string, unknown>): PresetName {
  const http = state.http;
  if (typeof http !== 'object' || http === null) return 'balanced';
  const headers = (http as Record<string, unknown>).headers;
  if (typeof headers !== 'object' || headers === null) return 'balanced';
  const name = (headers as Record<string, unknown>)['X-Preset'];
  return PRESETS.find((p) => p === name) ?? 'balanced';
}

export type ChildView = {
  phase: 'sharing' | 'paused' | 'unpaired';
  /** Milliseconds since the epoch of the last successful upload this run, or null. */
  lastUploadAt: number | null;
};

/** The screen state after an `http` event. A 401 means the parent unpaired this phone, and nothing undoes it. */
export function afterHttp(
  view: ChildView,
  event: { success: boolean; status: number },
  now: number
): ChildView {
  if (view.phase === 'unpaired') return view;
  if (event.status === 401) return { ...view, phase: 'unpaired' };
  if (view.phase === 'paused') return view;
  return event.success ? { ...view, lastUploadAt: now } : view;
}

/** "just now", "30 s ago", "2 min ago", "1 h ago", or "none yet". */
export function uploadAge(lastUploadAt: number | null, now: number): string {
  if (lastUploadAt === null) return 'none yet';
  const seconds = Math.max(0, Math.floor((now - lastUploadAt) / 1000));
  if (seconds < 5) return 'just now';
  if (seconds < 120) return `${seconds} s ago`;
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return `${minutes} min ago`;
  return `${Math.floor(minutes / 60)} h ago`;
}

export type AccessDescription = {
  /** Always access: tracking can run in the background. */
  ready: boolean;
  /** Why it cannot yet, in words for the child; null when ready. */
  problem: string | null;
  /** Something that works worse but does not stop sharing; null when nothing. */
  notice: string | null;
};

/** What a permission answer means for the child, and what to say about a refusal. */
export function describeAccess(access: AccessState, os: string): AccessDescription {
  const notice =
    os === 'android' && access.notificationsAllowed === false
      ? 'Notifications are off, so the "sharing location" notice is hidden. Sharing still works; you can turn notifications on in Settings.'
      : null;
  if (access.level === 'always') return { ready: true, problem: null, notice };
  const always = os === 'ios' ? 'Always' : 'Allow all the time';
  let problem: string;
  if (access.level === 'none') {
    problem = `Location access is off. Sharing needs it: open Settings, choose Location and pick ${always}.`;
  } else if (access.level === 'approximate') {
    problem = `Only approximate location is allowed. Open Settings and turn on Precise location, with access set to ${always}.`;
  } else {
    problem = `Location is allowed only while the app is open. Sharing in the background needs ${always}: open Settings, choose Location and pick ${always}.`;
  }
  return { ready: false, problem, notice };
}

export type ChildFlags = {
  /** The child paused sharing on this phone. */
  paused: boolean;
  /** The permissions screen was shown once. */
  permissionsAsked: boolean;
  /** The server said this phone is not paired any more (a 401); nothing undoes it except Reset app. */
  unpaired: boolean;
  /** Paused here, but the server may not know yet: the pause request is repeated on the next open. */
  pendingServerPause: boolean;
  /** The engine was moved to the moving state since pairing or the last resume; later opens do not repeat it. */
  paceKicked: boolean;
};

/** The stored child flags (a JSON object); anything unreadable gives every flag off. */
export function parseFlags(raw: string | null): ChildFlags {
  const off: ChildFlags = {
    paused: false,
    permissionsAsked: false,
    unpaired: false,
    pendingServerPause: false,
    paceKicked: false,
  };
  if (!raw) return off;
  try {
    const v = JSON.parse(raw) as unknown;
    if (typeof v !== 'object' || v === null || Array.isArray(v)) return off;
    const f = v as Record<string, unknown>;
    return {
      paused: f.paused === true,
      permissionsAsked: f.permissionsAsked === true,
      unpaired: f.unpaired === true,
      pendingServerPause: f.pendingServerPause === true,
      paceKicked: f.paceKicked === true,
    };
  } catch {
    return off;
  }
}
