import type { TrackingConfig, TrackingState } from 'wisetracker';

import { buildChildConfig, diagnosticLogger, loggerMatches, survivesOs } from './childTracking';
import type { Session } from './setup';

type Child = Extract<Session, { role: 'child' }>;

/** The part of BackgroundTracking that starting needs (a fake stands in for it in tests). */
export type Engine = {
  ready(config: TrackingConfig): Promise<TrackingState>;
  setConfig(config: TrackingConfig): Promise<TrackingState>;
  start(): Promise<TrackingState>;
  changePace(isMoving: boolean): Promise<TrackingState>;
};

const asRecord = (v: unknown): Record<string, unknown> =>
  typeof v === 'object' && v !== null ? (v as Record<string, unknown>) : {};

/**
 * What to change in the stored engine config so it uploads for this session, or null when it already does.
 * The stored preset (its geolocation keys and the X-Preset header) is the parent's choice and is never replaced:
 * a nested http.headers map replaces the whole stored map, so it is rebuilt with the stored X-Preset. Only a
 * config with no stored upload address at all gets the full Balanced config. A phone paired before the app keys
 * existed (stopOnTerminate true, startOnBoot false, no sticky notification) also gets just those keys, so the OS killing the app or a
 * reboot does not stop sharing; setConfig merges the `app` group one level deep, so no other app key changes.
 * The diagnostic build flag adds the same way: only the two logger keys, and only when they are missing or differ.
 */
export function reconcileConfig(
  state: Record<string, unknown>,
  session: Child
): TrackingConfig | null {
  const wanted = buildChildConfig(session);
  const wantedHttp = asRecord(wanted.http);
  const wantedAuth = asRecord(wantedHttp.headers).Authorization;
  const wantedLogger = diagnosticLogger();
  const appChange = {
    ...(survivesOs(state) ? {} : { app: wanted.app }),
    ...(wantedLogger && !loggerMatches(state, wantedLogger) ? { logger: wantedLogger } : {}),
  };
  const changed = Object.keys(appChange).length > 0;
  const http = asRecord(state.http);
  if (typeof http.url !== 'string' || http.url === '') return wanted;
  const headers = asRecord(http.headers);
  const hasPreset = typeof headers['X-Preset'] === 'string' && headers['X-Preset'] !== '';
  if (http.url === wantedHttp.url && headers.Authorization === wantedAuth && hasPreset) {
    return changed ? appChange : null;
  }
  // A stored map without X-Preset is repaired with Balanced, header and keys together so they agree; the
  // server's resend corrects it if a change is pending. preventSuspend goes off with it: only Precise has it on.
  if (!hasPreset) {
    return {
      ...appChange,
      app: { ...(wanted.app ?? {}), ...(appChange.app ?? {}), preventSuspend: false },
      geolocation: wanted.geolocation,
      http: {
        url: wantedHttp.url,
        headers: { ...headers, Authorization: wantedAuth, 'X-Preset': 'balanced' },
      },
    };
  }
  return {
    ...appChange,
    http: {
      url: wantedHttp.url,
      headers: {
        ...headers,
        Authorization: wantedAuth,
        'X-Preset': headers['X-Preset'],
      },
    },
  };
}

/**
 * Brings the engine up for a paired child. ready() runs with reset:false: state.ready is true on every cold start
 * (it is per process), and a reset would commit Balanced over a preset the parent changed remotely; the very first
 * boot still commits the config it is given. Then the stored config is pointed at this session if it is not yet.
 * `kick` moves the engine to the moving state so sharing begins at once instead of waiting for motion detection;
 * do it only on the first start after pairing or a resume.
 */
export async function startSharing(
  engine: Engine,
  session: Child,
  options: { kick: boolean }
): Promise<void> {
  const state = await engine.ready({ ...buildChildConfig(session), reset: false });
  const change = reconcileConfig(state, session);
  if (change) await engine.setConfig(change);
  if (change || state.enabled !== true) await engine.start();
  if (options.kick) await engine.changePace(true);
}
