import type { AccessLevel, AccessState } from 'wisetracker';

const FINE = 'android.permission.ACCESS_FINE_LOCATION';
const COARSE = 'android.permission.ACCESS_COARSE_LOCATION';
const BACKGROUND = 'android.permission.ACCESS_BACKGROUND_LOCATION';
const NOTIFICATIONS = 'android.permission.POST_NOTIFICATIONS';
/** The Android runtime permission for motion detection (still, walking, driving). Needs Android 10 or later. */
export const ACTIVITY_RECOGNITION = 'android.permission.ACTIVITY_RECOGNITION';

/**
 * The location access Android has granted, read without showing any prompt (the engine's requestAccess prompts for
 * whatever is missing, so it is only used from the Permissions screen). Same mapping as the engine: precise is the
 * fine permission; Always needs the background permission on top of fine.
 */
export async function readAndroidAccess(
  check: (permission: string) => Promise<boolean>,
  sdk: number
): Promise<AccessState> {
  const [fine, coarse, background] = await Promise.all([
    check(FINE),
    check(COARSE),
    check(BACKGROUND),
  ]);
  // Before Android 13 notifications need no permission.
  const notificationsAllowed = sdk >= 33 ? await check(NOTIFICATIONS) : true;
  let level: AccessState['level'] = 'none';
  if (fine) level = background ? 'always' : 'whileUsing';
  else if (coarse) level = 'approximate';
  return { level, precise: fine, notificationsAllowed };
}

export type AccessEnvironment = {
  os: string;
  /** Android API level (Platform.Version); ignored on iOS. */
  sdk: number;
  check: (permission: string) => Promise<boolean>;
  requestAccess: (level: AccessLevel) => Promise<AccessState>;
};

/**
 * The current access state without asking the user for anything. iOS has no read-only call in the engine, but
 * requestAccess('whileUsing') shows a prompt only while the user has never been asked (Always is never requested
 * here, because iOS may then wait up to 60 s for an answer that cannot come).
 */
export function readAccess(env: AccessEnvironment): Promise<AccessState> {
  if (env.os === 'android') return readAndroidAccess(env.check, env.sdk);
  return env.requestAccess('whileUsing');
}

/** Whether the optional motion permission exists on this system (Android 10 or later). */
export const motionAsked = (os: string, sdk: number): boolean => os === 'android' && sdk >= 29;

/** What an answer to the motion permission means; a refusal only makes battery saving work less well. */
export function describeMotion(result: string): { granted: boolean; note: string | null } {
  if (result === 'granted') return { granted: true, note: null };
  if (result === 'never_ask_again') {
    return {
      granted: false,
      note: 'Motion detection is off. Sharing still works, with a little more battery use. You can turn it on in Settings, under Permissions.',
    };
  }
  return {
    granted: false,
    note: 'Motion detection is off. Sharing still works, with a little more battery use.',
  };
}

/**
 * The label of the button that asks for location on the Permissions screen, or null to hide it: once location is
 * allowed all the time there is nothing left to ask, and a "Try again" that did nothing visible looked broken.
 */
export function locationButtonLabel(access: AccessState | null): string | null {
  if (!access) return 'Allow location';
  return access.level === 'always' ? null : 'Try again';
}
