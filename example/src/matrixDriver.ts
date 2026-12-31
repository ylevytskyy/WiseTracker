import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';
import { BackgroundTracking, type Geofence } from 'wisetracker';

import { authorizationConfig, compareTokens, summarizeAuthorizationEvent } from './matrixAuth';
import {
  GeofenceEventLog,
  TransitionEventLog,
  summarizeGeofenceList,
  summarizeGeofenceStates,
} from './matrixGeofence';
import { matrixBase, matrixEnabled, matrixHeaders } from './matrixGate';

// Debug-only driver of scripts/http-matrix.sh. It polls the mock server's command channel
// (example/server/mock-server.mjs, 127.0.0.1:8787; on Android through adb reverse), runs each command and
// posts the result. Commands: ping, config, queue, sync, events; auth (sets the authorization group through setConfig),
// authcheck (compares the stored tokens with given ones: booleans only), authevents (the `authorization` events: success,
// status, error); state (non-secret fields of getState: enabled, isMoving, trackingMode, ready, odometer, distanceFilter),
// start, stop, changePace (isMoving) (all answer the same fields; used to prepare and check the RPC rows).
// Geofence ops (scripts/geofence-matrix.sh): gfGrid (geofences: adds the given array), gfRemove (identifiers: [] removes nothing), gfRemoveAll, gfList (count, allZero), gfEvents (drains the
// `geofenceschange` events as counts: on, off, overlap, active); counts only, never an identifier or coordinate.
// Transition ops (slice 10.2d rows): startGeofences, gfTransitions (drains the `geofence` events and the geofence rejections of
// `locationfilter` as kind + action + reason words), gfList also reports inside and hits, gfDebug (debugOp transition|fix, identifier,
// action, distance, accuracy: the native debug-only injection, rejected in non-debuggable Android and non-DEBUG iOS builds). It never echoes a token, reads or posts location data,
// request bodies or header values. Started only when __DEV__ is true and the bundle was built with EXPO_PUBLIC_WT_MATRIX=1 (only
// scripts/http-matrix.sh sets it); otherwise it never touches the network. Release builds do not include it,
// and the native queue hook it uses rejects outside debuggable builds.
// Expo inlines EXPO_PUBLIC_* only when read literally, so the variable is named here.
const BASE = matrixBase({ EXPO_PUBLIC_WT_MATRIX_URL: process.env.EXPO_PUBLIC_WT_MATRIX_URL });
const HEADERS = matrixHeaders({
  EXPO_PUBLIC_WT_MATRIX_TOKEN: process.env.EXPO_PUBLIC_WT_MATRIX_TOKEN,
});

type Command = { id: number; op: string; [key: string]: unknown };
type Result = Record<string, unknown>;

const native = requireNativeModule<{
  debugQueue(op: string, count: number, fire: boolean): Promise<Record<string, number>>;
  debugGeofence(
    op: string,
    identifier: string,
    action: string,
    distance: number,
    accuracy: number
  ): Promise<Record<string, number>>;
}>('WiseTracker');

const geofenceLog = new GeofenceEventLog();
const transitionLog = new TransitionEventLog();
const httpEvents: { success: boolean; status: number }[] = [];
const authEvents: { success: boolean; status: number; error?: string }[] = [];
let ready = false;
let started = false;

function describeError(e: unknown): Result {
  const err = e as { code?: unknown; status?: unknown };
  return {
    ok: false,
    code: typeof err?.code === 'string' ? err.code : 'UNKNOWN',
    status: typeof err?.status === 'number' ? err.status : undefined,
  };
}

/** Non-secret fields of a state: never the authorization group, http headers or params, or extras. */
function summarizeState(state: Record<string, unknown>): Result {
  const geo = state.geolocation as Record<string, unknown> | undefined;
  const distanceFilter = geo?.distanceFilter ?? state.distanceFilter;
  return {
    ok: true,
    enabled: state.enabled === true,
    isMoving: state.isMoving === true,
    trackingMode: typeof state.trackingMode === 'string' ? state.trackingMode : undefined,
    ready: state.ready === true,
    odometer: typeof state.odometer === 'number' ? state.odometer : undefined,
    distanceFilter: typeof distanceFilter === 'number' ? distanceFilter : undefined,
  };
}

async function run(cmd: Command): Promise<Result> {
  switch (cmd.op) {
    case 'ping':
      return { ok: true, platform: Platform.OS };
    case 'config': {
      const config = (cmd.config ?? {}) as Record<string, unknown>;
      if (!ready) {
        await BackgroundTracking.ready(config);
        ready = true;
      } else {
        await BackgroundTracking.setConfig(config);
      }
      return { ok: true };
    }
    case 'auth':
      // Token values come in the command and go to the config only; they are never echoed back.
      await BackgroundTracking.setConfig(authorizationConfig(cmd));
      return { ok: true };
    case 'authcheck': {
      const state = (await BackgroundTracking.getState()) as Record<string, unknown>;
      return {
        ok: true,
        ...compareTokens(state, { accessToken: cmd.accessToken, refreshToken: cmd.refreshToken }),
      };
    }
    case 'state':
      return summarizeState(await BackgroundTracking.getState());
    case 'start':
      return summarizeState(await BackgroundTracking.start());
    case 'stop':
      return summarizeState(await BackgroundTracking.stop());
    case 'changePace':
      return summarizeState(await BackgroundTracking.changePace(cmd.isMoving === true));
    case 'gfGrid': {
      // The geofences are built by scripts/geofence-matrix-rows.mjs and forwarded unchanged.
      if (!Array.isArray(cmd.geofences)) return { ok: false, code: 'BAD_ARGS' };
      const geofences = cmd.geofences as Geofence[];
      await BackgroundTracking.addGeofences(geofences);
      return { ok: true, added: geofences.length };
    }
    case 'gfRemove': {
      if (!Array.isArray(cmd.identifiers)) return { ok: false, code: 'BAD_ARGS' };
      await BackgroundTracking.removeGeofences(cmd.identifiers.map(String));
      return { ok: true };
    }
    case 'gfRemoveAll':
      await BackgroundTracking.removeGeofences();
      return { ok: true };
    case 'gfList': {
      const list = await BackgroundTracking.getGeofences();
      return { ok: true, ...summarizeGeofenceList(list), ...summarizeGeofenceStates(list) };
    }
    case 'startGeofences':
      return summarizeState(await BackgroundTracking.startGeofences());
    case 'gfTransitions':
      return { ok: true, ...transitionLog.drain() };
    case 'gfDebug': {
      // Debug-only native injection (rejected in a release build): a transition or a fix placed `distance` metres north of the
      // named geofence's centre. Answers counts only (ok, pending exits).
      const counts = await native.debugGeofence(
        String(cmd.debugOp),
        String(cmd.identifier),
        String(cmd.action ?? ''),
        Number(cmd.distance ?? 0),
        Number(cmd.accuracy ?? 10)
      );
      // A resolved injection is ok on both platforms (iOS answers its counts as integers, ok included).
      return { ...counts, ok: true };
    }
    case 'gfEvents':
      return { ok: true, ...geofenceLog.drain() };
    case 'authevents':
      return { ok: true, events: authEvents.splice(0, authEvents.length) };
    case 'queue': {
      const counts = await native.debugQueue(
        String(cmd.action),
        Number(cmd.count ?? 0),
        cmd.fire === true
      );
      return { ok: true, ...counts };
    }
    case 'sync':
      try {
        const rows = await BackgroundTracking.sync();
        return { ok: true, uploaded: rows.length };
      } catch (e) {
        return describeError(e);
      }
    case 'events': {
      const events = httpEvents.splice(0, httpEvents.length);
      return { ok: true, events };
    }
    default:
      return { ok: false, code: 'UNKNOWN_OP' };
  }
}

async function handle(cmd: Command): Promise<void> {
  let result: Result;
  try {
    result = await run(cmd);
  } catch (e) {
    result = describeError(e);
  }
  try {
    await fetch(BASE + '/__result', {
      method: 'POST',
      headers: HEADERS,
      body: JSON.stringify({ ...result, id: cmd.id }),
    });
  } catch {
    // The script is gone; nothing to report to.
  }
}

async function poll(): Promise<void> {
  for (;;) {
    let delay = 250;
    try {
      const res = await fetch(BASE + '/__cmd', { headers: HEADERS });
      if (res.status === 200) {
        // Not awaited: a sync waiting on the server must not block a queue count.
        void handle((await res.json()) as Command);
        delay = 0;
      }
    } catch {
      delay = 2000; // no mock server: stay quiet
    }
    if (delay > 0) await new Promise((r) => setTimeout(r, delay));
  }
}

export function startMatrixDriver(): void {
  // process.env.EXPO_PUBLIC_* is inlined only when written out in full.
  if (
    !__DEV__ ||
    !matrixEnabled({ EXPO_PUBLIC_WT_MATRIX: process.env.EXPO_PUBLIC_WT_MATRIX }) ||
    started
  )
    return;
  started = true;
  BackgroundTracking.onHttp((e) => httpEvents.push({ success: e.success, status: e.status }));
  BackgroundTracking.onGeofencesChange((e) => geofenceLog.push(e));
  BackgroundTracking.onGeofence((e) => transitionLog.pushGeofence(e));
  BackgroundTracking.onLocationFilter((e) => transitionLog.pushFilter(e));
  BackgroundTracking.onAuthorization((e) => authEvents.push(summarizeAuthorizationEvent(e)));
  void poll();
}
