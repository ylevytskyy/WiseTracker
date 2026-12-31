import type { AccessState, TrackingConfig } from 'wisetracker';

// Pure helpers of the Demo screen: input checks and the tracking config that uploads to the demo server.
// Nothing here logs or returns more than it is given; the token only ends up in the config headers.
export const DEVICE_ID_PATTERN = /^[A-Za-z0-9._-]{1,64}$/;
const POST_PATH = '/api/locations';

/** The address from EXPO_PUBLIC_DEMO_URL; empty without one, so locations never go to a server nobody chose. */
export function initialDemoUrl(envUrl: string): string {
  return envUrl.trim();
}

export type DemoInput = { url: string; token: string; deviceId: string };
export type DemoValue = { baseUrl: string; token: string; deviceId: string };
export type DemoErrors = Partial<Record<keyof DemoInput, string>>;
export type DemoValidation = { ok: true; value: DemoValue } | { ok: false; errors: DemoErrors };

export function validateDemoInput(input: DemoInput): DemoValidation {
  const errors: DemoErrors = {};
  const baseUrl = input.url.trim().replace(/\/+$/, '');
  if (!/^https?:\/\/[^\s/?#]+(\/[^\s?#]*)?$/i.test(baseUrl)) {
    errors.url = 'Use an http:// or https:// address, e.g. https://demo.example.com';
  }
  const token = input.token.trim();
  if (token === '') errors.token = 'Enter the token';
  if (!DEVICE_ID_PATTERN.test(input.deviceId)) {
    errors.deviceId = 'Use 1 to 64 letters, digits, dot, dash or underscore';
  }
  if (Object.keys(errors).length > 0) return { ok: false, errors };
  return { ok: true, value: { baseUrl, token, deviceId: input.deviceId } };
}

export type PrecisionMode = 'precise' | 'balanced' | 'powerSaving';

export const PRECISION_OPTIONS: readonly {
  mode: PrecisionMode;
  label: string;
  tradeoff: string;
}[] = [
  { mode: 'precise', label: 'Precise', tradeoff: 'Best accuracy, highest battery use' },
  { mode: 'balanced', label: 'Balanced', tradeoff: 'Good accuracy, moderate battery use' },
  { mode: 'powerSaving', label: 'Power saving', tradeoff: 'Rough accuracy, lowest battery use' },
];

// Every mode sends all five keys: setConfig merges, so Balanced has to send the library defaults to
// undo what Precise set. (The tracking stream applies accuracy, distance filter and elasticity live;
// the two intervals only reach the geofence high-accuracy stream on Android.)
const GEOLOCATION: Record<PrecisionMode, Record<string, number | boolean>> = {
  precise: {
    desiredAccuracy: -2,
    distanceFilter: 5,
    disableElasticity: true,
    locationUpdateInterval: 1000,
    fastestLocationUpdateInterval: 1000,
  },
  balanced: {
    desiredAccuracy: 10,
    distanceFilter: 10,
    disableElasticity: false,
    locationUpdateInterval: 1000,
    fastestLocationUpdateInterval: -1,
  },
  powerSaving: {
    desiredAccuracy: 100,
    distanceFilter: 50,
    disableElasticity: false,
    locationUpdateInterval: 1000,
    fastestLocationUpdateInterval: -1,
  },
};

/** The geolocation settings of a precision mode. */
export function precisionConfig(mode: PrecisionMode): TrackingConfig {
  return { geolocation: { ...GEOLOCATION[mode] } };
}

/** The mode whose accuracy and distance filter match a stored state; Balanced when none does. */
export function modeFromState(state: Record<string, unknown>): PrecisionMode {
  const geo = state.geolocation;
  if (typeof geo !== 'object' || geo === null) return 'balanced';
  const { desiredAccuracy, distanceFilter } = geo as Record<string, unknown>;
  for (const mode of ['precise', 'powerSaving'] as const) {
    const g = GEOLOCATION[mode];
    if (desiredAccuracy === g.desiredAccuracy && distanceFilter === g.distanceFilter) return mode;
  }
  return 'balanced';
}

/** The warning to show when the system reports approximate location; null otherwise. */
export function preciseWarning(access: AccessState | null): string | null {
  return access && access.precise === false
    ? 'Approximate location is on: turn on Precise Location in Settings'
    : null;
}

// "Keep GPS on": no stop detection, so the stream never turns off while standing still (the stationary
// region needs ~200 m to wake the app; this shows moves of a few metres). Core Location auto-pause has
// to be off too: with stop detection disabled and pauses on, iOS pauses the stream by itself. Off
// sends the library defaults, because setConfig merges. disableStopDetection applies on iOS and Android;
// pausesLocationUpdatesAutomatically has a native effect on iOS only (Core Location auto-pause); on
// Android it only implies disableStopDetection.
/** The settings of the "Keep GPS on" switch. */
export function keepGpsConfig(on: boolean): TrackingConfig {
  return {
    geolocation: { pausesLocationUpdatesAutomatically: !on },
    activity: { disableStopDetection: on },
  };
}

/**
 * Applies the switch while tracking. On: the config, then stationary and moving again. The library
 * reads disableStopDetection only when a stop starts, so a stop countdown that began before the switch
 * would still end tracking; the stationary-moving pair starts a new transition and drops it
 * (changePace(true) alone is a no-op while still moving).
 */
export async function applyKeepGps(
  api: {
    setConfig: (c: TrackingConfig) => Promise<unknown>;
    changePace: (moving: boolean) => Promise<unknown>;
  },
  on: boolean
): Promise<void> {
  await api.setConfig(keepGpsConfig(on));
  if (!on) return;
  await api.changePace(false);
  await api.changePace(true);
}

/** Whether a stored state has "Keep GPS on" (stop detection disabled). */
export function keepGpsFromState(state: Record<string, unknown>): boolean {
  const activity = state.activity;
  if (typeof activity !== 'object' || activity === null) return false;
  return (activity as Record<string, unknown>).disableStopDetection === true;
}

/** Tracking config that uploads batches of 50 to `<base>/api/locations`, with a precision mode. */
export function buildDemoConfig(
  value: DemoValue,
  mode: PrecisionMode = 'balanced',
  keepGps = false
): TrackingConfig {
  const keep = keepGpsConfig(keepGps);
  return {
    geolocation: { ...precisionConfig(mode).geolocation, ...keep.geolocation },
    activity: keep.activity,
    http: {
      url: value.baseUrl + POST_PATH,
      method: 'POST',
      autoSync: true,
      batchSync: true,
      maxBatchSize: 50,
      headers: { Authorization: `Bearer ${value.token}`, 'X-Device-Id': value.deviceId },
    },
  };
}

/** The base URL behind a stored `http.url`, for prefilling the form; empty when none is set. */
export function baseFromPostUrl(url: unknown): string {
  if (typeof url !== 'string') return '';
  return url.endsWith(POST_PATH) ? url.slice(0, -POST_PATH.length) : url;
}

export function defaultDeviceId(os: string): string {
  return `${os}-demo`;
}

/** Latitude and longitude of a location record (`coords.latitude`, `coords.longitude`), or null. */
export function extractPoint(
  location: Record<string, unknown>
): { lat: number; lng: number } | null {
  const coords = location.coords as Record<string, unknown> | undefined;
  const lat = coords?.latitude;
  const lng = coords?.longitude;
  if (typeof lat !== 'number' || typeof lng !== 'number') return null;
  if (!Number.isFinite(lat) || !Number.isFinite(lng)) return null;
  return { lat, lng };
}
