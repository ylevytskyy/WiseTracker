/** Stable codes: the native core's codes, plus JavaScript-side ones. */
export const NATIVE_ERROR_CODES = [
  'ALREADY_ACTIVE',
  'ID_CONFLICT',
  'INVALID_TIME_LIMIT',
  'NOT_FOUND',
  'NO_SPACE',
  'ACCESS_DENIED',
  'DEV_TIME_SOURCE_IN_RELEASE',
  'START_FAILED',
  'END_FAILED',
  'NOT_RESUMABLE',
  'STORE_UNREADABLE',
  'STORE_UNAVAILABLE',
  'NO_URL',
  'SYNC_FAILED',
] as const;

/** Numeric location error codes returned by `getCurrentPosition` / `watchPosition`. */
export const LOCATION_ERROR_CODES = ['0', '1', '2', '408', '499'] as const;

export type LocationErrorCodeString = (typeof LOCATION_ERROR_CODES)[number];

export type WiseTrackerErrorCode =
  (typeof NATIVE_ERROR_CODES)[number] | LocationErrorCodeString | 'INVALID_ARGUMENT' | 'UNKNOWN';

/** Fixed texts. Native messages are never copied, so nothing sensitive can leak through them. */
const MESSAGES: Record<WiseTrackerErrorCode, string> = {
  ALREADY_ACTIVE: 'Another journey is already active.',
  ID_CONFLICT: 'This journey ID is already used with different details.',
  INVALID_TIME_LIMIT: 'The time limit is not allowed.',
  NOT_FOUND: 'No such journey.',
  NO_SPACE: 'Not enough space to start the journey.',
  ACCESS_DENIED: 'Location access does not allow tracking.',
  DEV_TIME_SOURCE_IN_RELEASE: 'The development time source cannot be used in a release build.',
  START_FAILED: 'The journey could not be started.',
  END_FAILED: 'The journey could not be ended cleanly.',
  NOT_RESUMABLE: 'The journey cannot be resumed.',
  STORE_UNREADABLE: 'Saved journey data could not be read.',
  STORE_UNAVAILABLE: 'The library could not create its storage folder.',
  NO_URL: 'No upload URL is configured.',
  SYNC_FAILED: 'The upload did not complete.',
  '0': 'Location unknown.',
  '1': 'Location permission denied.',
  '2': 'Location network error.',
  '408': 'Location request timed out.',
  '499': 'Location services are disabled.',
  INVALID_ARGUMENT: 'An argument is invalid.',
  UNKNOWN: 'An unknown error occurred.',
};

export class WiseTrackerError extends Error {
  readonly code: WiseTrackerErrorCode;
  readonly numericCode?: number;
  /** HTTP status of a failed upload (SYNC_FAILED); 0 for network errors and timeouts. */
  readonly status?: number;

  constructor(code: WiseTrackerErrorCode, detail?: string, status?: number) {
    super(detail ? `${MESSAGES[code]} ${detail}` : MESSAGES[code]);
    this.name = 'WiseTrackerError';
    this.code = code;
    if ((LOCATION_ERROR_CODES as readonly string[]).includes(code)) {
      this.numericCode = Number(code);
    }
    if (code === 'SYNC_FAILED') this.status = status ?? 0;
    Object.setPrototypeOf(this, WiseTrackerError.prototype);
  }
}

/** Reads the HTTP status the native side attaches (top level, userInfo on iOS, extra on Android). */
function extractStatus(e: unknown): number {
  const o = e as {
    status?: unknown;
    userInfo?: { status?: unknown };
    extra?: { status?: unknown };
  };
  for (const raw of [o.status, o.userInfo?.status, o.extra?.status]) {
    const n = typeof raw === 'string' && raw.trim() !== '' ? Number(raw) : raw;
    if (typeof n === 'number' && Number.isFinite(n)) return n;
  }
  // Expo's rejection carries only a code and a message, so both natives put "status=N" in the message.
  const message = (e as { message?: unknown }).message;
  const match = typeof message === 'string' ? /status=(\d+)/.exec(message) : null;
  return match ? Number(match[1]) : 0;
}

/** Turns anything thrown by the native module into a WiseTrackerError. */
export function toWiseTrackerError(e: unknown): WiseTrackerError {
  if (e instanceof WiseTrackerError) return e;
  const code = typeof e === 'object' && e !== null ? (e as { code?: unknown }).code : undefined;
  const normalized = typeof code === 'number' ? String(code) : code;
  if (
    typeof normalized === 'string' &&
    ((NATIVE_ERROR_CODES as readonly string[]).includes(normalized) ||
      normalized === 'INVALID_ARGUMENT' ||
      (LOCATION_ERROR_CODES as readonly string[]).includes(normalized))
  ) {
    if (normalized === 'SYNC_FAILED') {
      return new WiseTrackerError('SYNC_FAILED', undefined, extractStatus(e));
    }
    return new WiseTrackerError(normalized as WiseTrackerErrorCode);
  }
  return new WiseTrackerError('UNKNOWN');
}

/**
 * Native geofence messages copied to JS, and only these: a field name plus a fixed reason (decision 2 of slice
 * 10.1) or a deleted count (decision 3). Neither form can carry an identifier, coordinate or extras value.
 */
const GEOFENCE_FIELDS =
  'vertices|identifier|latitude|longitude|radius|notifyOnEntry|notifyOnExit|notifyOnDwell|loiteringDelay|extras';
const GEOFENCE_DETAIL = new RegExp(
  `^(?:(?:geofences\\[\\d+\\]\\.)?(?:${GEOFENCE_FIELDS}): [a-z0-9 -]+|deleted \\d+ of \\d+ geofences)$`
);

/** Like toWiseTrackerError, with geofence texts and the safe native detail for INVALID_ARGUMENT and NOT_FOUND. */
export function toGeofenceError(e: unknown): WiseTrackerError {
  const error = toWiseTrackerError(e);
  if (error.code !== 'INVALID_ARGUMENT' && error.code !== 'NOT_FOUND') return error;
  const raw =
    typeof e === 'object' && e !== null ? (e as { message?: unknown }).message : undefined;
  const detail = typeof raw === 'string' && GEOFENCE_DETAIL.test(raw) ? ` ${raw}` : '';
  error.message =
    (error.code === 'NOT_FOUND' ? 'No such geofence.' : MESSAGES.INVALID_ARGUMENT) + detail;
  return error;
}
