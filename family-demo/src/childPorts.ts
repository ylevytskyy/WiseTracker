import { PermissionsAndroid, Platform } from 'react-native';
import { BackgroundTracking, requestAccess } from 'wisetracker';

import { readAccess } from './access';
import { pauseSharing, resumeSharing } from './api';
import { flagStore } from './childFlags';
import type { LifecyclePorts } from './childLifecycle';
import type { Session } from './setup';

type Child = Extract<Session, { role: 'child' }>;

/**
 * Deletes every location still queued for upload, in every build type. A failure rejects, and Reset then reports
 * it and keeps the pairing instead of letting old points reach a new pairing.
 */
async function clearQueuedLocations(): Promise<void> {
  await BackgroundTracking.destroyLocations();
}

/** The real device boundaries for one paired child. */
export function childPorts(session: Child): LifecyclePorts {
  const endpoint = { url: session.url, token: session.childToken };
  return {
    session,
    os: Platform.OS,
    engine: {
      ready: (c) => BackgroundTracking.ready(c),
      setConfig: (c) => BackgroundTracking.setConfig(c),
      start: () => BackgroundTracking.start(),
      stop: () => BackgroundTracking.stop(),
      changePace: (m) => BackgroundTracking.changePace(m),
      reset: (c) => BackgroundTracking.reset(c),
    },
    clearQueue: clearQueuedLocations,
    flags: flagStore(session.childId),
    server: {
      pause: () => pauseSharing(endpoint),
      resume: () => resumeSharing(endpoint),
    },
    readAccess: () =>
      readAccess({
        os: Platform.OS,
        sdk: Platform.OS === 'android' ? Number(Platform.Version) : 0,
        check: (p) => PermissionsAndroid.check(p as never),
        requestAccess,
      }),
  };
}
