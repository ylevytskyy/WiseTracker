import { Platform } from 'react-native';

import { toWiseTrackerError, WiseTrackerError } from './errors';
import WiseTrackerModule from './WiseTrackerModule';
import type {
  AccessLevel,
  AccessState,
  GetLocationsOptions,
  JourneyStatus,
  LocationEvent,
  SavedLocation,
  StartJourneyOptions,
  Subscription,
  WiseTrackerEventName,
  WiseTrackerEvents,
} from './types';

export * from './types';
export { BackgroundTracking } from './BackgroundTracking';
export { NATIVE_ERROR_CODES, WiseTrackerError } from './errors';
export type { WiseTrackerErrorCode } from './errors';

const EVENTS: readonly string[] = ['status', 'location', 'gap', 'delayed', 'error'];

function requireText(value: unknown, name: string): void {
  if (typeof value !== 'string' || value.trim() === '') {
    throw new WiseTrackerError('INVALID_ARGUMENT', `${name} must be a non-empty string.`);
  }
}

async function call<T>(fn: () => Promise<T>): Promise<T> {
  try {
    return await fn();
  } catch (e) {
    throw toWiseTrackerError(e);
  }
}

/** Placeholder call that proves JavaScript reaches native code. */
export function getLibraryVersion(): string {
  return WiseTrackerModule.getLibraryVersion();
}

export async function requestAccess(level: AccessLevel): Promise<AccessState> {
  if (level !== 'whileUsing' && level !== 'always') {
    throw new WiseTrackerError('INVALID_ARGUMENT', "level must be 'whileUsing' or 'always'.");
  }
  return call(() => WiseTrackerModule.requestAccess(level));
}

/**
 * Whether the system lets this app run without battery limits. Some Android phones freeze an app without it while the
 * screen is off, so the start of a trip can be missed. Always true on iOS, which has no such setting.
 */
export async function isIgnoringBatteryOptimizations(): Promise<boolean> {
  if (Platform.OS !== 'android') return true;
  return call(() => WiseTrackerModule.isIgnoringBatteryOptimizations());
}

/**
 * Opens the system's request to run without battery limits and resolves once it was opened, not once it was answered:
 * read `isIgnoringBatteryOptimizations()` again when the app becomes active. Resolves false when nothing could be
 * opened. The app must declare `android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` for the direct question;
 * without it the system's battery list opens. Google Play allows that permission only for some kinds of app.
 */
export async function requestIgnoreBatteryOptimizations(): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  return call(() => WiseTrackerModule.requestIgnoreBatteryOptimizations());
}

export async function startJourney(options: StartJourneyOptions): Promise<JourneyStatus> {
  requireText(options?.id, 'id');
  requireText(options.owner, 'owner');
  if (!Number.isSafeInteger(options.timeLimitMs) || options.timeLimitMs <= 0) {
    throw new WiseTrackerError('INVALID_TIME_LIMIT');
  }
  const { id, owner, timeLimitMs } = options;
  return call(() => WiseTrackerModule.startJourney({ id, owner, timeLimitMs }));
}

export async function endJourney(id: string): Promise<JourneyStatus> {
  requireText(id, 'id');
  return call(() => WiseTrackerModule.endJourney(id));
}

export async function resumeJourney(id: string): Promise<JourneyStatus> {
  requireText(id, 'id');
  return call(() => WiseTrackerModule.resumeJourney(id));
}

export async function getStatus(): Promise<JourneyStatus | null> {
  return call(() => WiseTrackerModule.getStatus());
}

export async function getLocations(options: GetLocationsOptions): Promise<SavedLocation[]> {
  requireText(options?.journeyId, 'journeyId');
  requireText(options.owner, 'owner');
  const { journeyId, owner } = options;
  return call(() => WiseTrackerModule.getLocations({ journeyId, owner }));
}

export function addListener<E extends WiseTrackerEventName>(
  event: E,
  callback: (payload: WiseTrackerEvents[E]) => void
): Subscription {
  if (!EVENTS.includes(event)) {
    throw new WiseTrackerError('INVALID_ARGUMENT', 'Unknown event name.');
  }
  if (typeof callback !== 'function') {
    throw new WiseTrackerError('INVALID_ARGUMENT', 'callback must be a function.');
  }
  const deliver = (payload: unknown) => {
    if (event === 'location') {
      const p = payload as LocationEvent;
      // Only count, recorded time and age pass through; coordinates never do.
      const safe: LocationEvent = {
        journeyId: p.journeyId,
        count: p.count,
        recordedAtMs: p.recordedAtMs,
        ageMs: p.ageMs,
      };
      (callback as (x: LocationEvent) => void)(safe);
    } else {
      callback(payload as WiseTrackerEvents[E]);
    }
  };
  const sub = WiseTrackerModule.addListener(event, deliver as never);
  return { remove: () => sub.remove() };
}
