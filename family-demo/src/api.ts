import { io } from 'socket.io-client';

import type { LiveEvent } from './liveTrack';

export class ApiError extends Error {
  readonly status: number;
  constructor(status: number, message: string) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
  }
}

/** Where to talk to and as whom. */
export type Endpoint = { url: string; token: string };

export type PresetName = 'precise' | 'balanced' | 'powerSaving';
export type PresetChange = {
  preset: PresetName;
  state: 'pending' | 'delivered' | 'applied';
  queuedAt: number;
  deliveredAt: number | null;
  appliedAt: number | null;
};
export type ChildSummary = {
  id: string;
  name: string;
  lastSeenAt: number | null;
  preset: PresetName;
  presetChange: PresetChange | null;
  paused: boolean;
};

export type ApiJourney = {
  id: number;
  deviceId: string;
  startedAt: number;
  endedAt: number;
  pointCount: number;
  distanceM: number;
};
export type ApiPoint = {
  uuid: string;
  ts: number;
  lat: number;
  lng: number;
  accuracy: number | null;
  speed: number | null;
  heading: number | null;
  isMoving: boolean | null;
  event: string | null;
};

const TIMEOUT_MS = 15000;

type Check<T> = (value: unknown) => value is T;

const isObject = (v: unknown): v is Record<string, unknown> =>
  typeof v === 'object' && v !== null && !Array.isArray(v);
const isText = (v: unknown): v is string => typeof v === 'string' && v.length > 0;
const isNumber = (v: unknown): v is number => typeof v === 'number' && Number.isFinite(v);
const isNumberOrNull = (v: unknown): v is number | null => v === null || isNumber(v);
const isOptionalNumber = (v: unknown): boolean => v === undefined || isNumberOrNull(v);
const PRESET_NAMES: readonly unknown[] = ['precise', 'balanced', 'powerSaving'];
const CHANGE_STATES: readonly unknown[] = ['pending', 'delivered', 'applied'];

const arrayOf =
  <T>(check: Check<T>): Check<T[]> =>
  (v): v is T[] =>
    Array.isArray(v) && v.every(check);

const isParentCreated: Check<{ parentId: string; parentToken: string }> = (v): v is never =>
  isObject(v) && isText(v.parentId) && isText(v.parentToken);
const isPairing: Check<{ code: string; expiresAt: number; link: string }> = (v): v is never =>
  isObject(v) && isText(v.code) && isNumber(v.expiresAt) && isText(v.link);
const isClaim: Check<{ childId: string; childToken: string; parentName: string }> = (
  v
): v is never => isObject(v) && isText(v.childId) && isText(v.childToken) && isText(v.parentName);
const isPresetChange: Check<PresetChange> = (v): v is PresetChange =>
  isObject(v) &&
  PRESET_NAMES.includes(v.preset) &&
  CHANGE_STATES.includes(v.state) &&
  isNumber(v.queuedAt) &&
  isNumberOrNull(v.deliveredAt) &&
  isNumberOrNull(v.appliedAt);
const isChildSummary: Check<ChildSummary> = (v): v is ChildSummary =>
  isObject(v) &&
  isText(v.id) &&
  isText(v.name) &&
  isNumberOrNull(v.lastSeenAt) &&
  PRESET_NAMES.includes(v.preset) &&
  (v.presetChange === null || isPresetChange(v.presetChange)) &&
  typeof v.paused === 'boolean';
const isJourney: Check<ApiJourney> = (v): v is ApiJourney =>
  isObject(v) &&
  isNumber(v.id) &&
  isText(v.deviceId) &&
  isNumber(v.startedAt) &&
  isNumber(v.endedAt) &&
  isNumber(v.pointCount) &&
  isNumber(v.distanceM);
const isPoint: Check<ApiPoint> = (v): v is ApiPoint =>
  isObject(v) &&
  isText(v.uuid) &&
  isNumber(v.ts) &&
  isNumber(v.lat) &&
  isNumber(v.lng) &&
  isOptionalNumber(v.accuracy) &&
  isOptionalNumber(v.speed) &&
  isOptionalNumber(v.heading);

/**
 * One request. Every call refuses redirects (a redirect would carry the token to another host) and checks the
 * answer's shape before anyone uses it; `check` is omitted only for answers with no body.
 */
async function request<T>(
  url: string,
  path: string,
  method: 'GET' | 'POST' | 'DELETE',
  token?: string,
  body?: unknown,
  check?: Check<T>
): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), TIMEOUT_MS);
  let res: Response;
  try {
    res = await fetch(`${url}${path}`, {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
      redirect: 'error',
      signal: controller.signal,
    });
  } catch {
    // The message never carries the URL or headers, so no token can leak through it.
    throw new ApiError(0, 'Could not reach the server');
  } finally {
    clearTimeout(timer);
  }
  if (!res.ok) throw new ApiError(res.status, `Server answered ${res.status}`);
  if (res.status === 204) return undefined as T;
  let answer: unknown;
  try {
    answer = await res.json();
  } catch {
    throw new ApiError(res.status, 'The server answer could not be read');
  }
  // The message never repeats any part of the answer.
  if (check && !check(answer))
    throw new ApiError(res.status, 'The server answer has an unexpected shape');
  return answer as T;
}

/** POST /api/parents with the demo token. */
export const createParent = (url: string, demoToken: string, name: string) =>
  request<{ parentId: string; parentToken: string }>(
    url,
    '/api/parents',
    'POST',
    demoToken,
    {
      name,
    },
    isParentCreated
  );

/** POST /api/pairings with the parent token. */
export const createPairing = (e: Endpoint) =>
  request<{ code: string; expiresAt: number; link: string }>(
    e.url,
    '/api/pairings',
    'POST',
    e.token,
    {},
    isPairing
  );

/** POST /api/pairings/claim; the code is the secret, so no Authorization. */
export const claimPairing = (url: string, code: string, name: string) =>
  request<{ childId: string; childToken: string; parentName: string }>(
    url,
    '/api/pairings/claim',
    'POST',
    undefined,
    { code, name },
    isClaim
  );

/** POST /api/children/me/pause with the child token: the server records that sharing is paused. */
export const pauseSharing = (e: Endpoint) =>
  request<void>(e.url, '/api/children/me/pause', 'POST', e.token, {});

/** POST /api/children/me/resume with the child token. */
export const resumeSharing = (e: Endpoint) =>
  request<void>(e.url, '/api/children/me/resume', 'POST', e.token, {});

/** GET /api/children with the parent token. */
export const listChildren = (e: Endpoint) =>
  request<ChildSummary[]>(
    e.url,
    '/api/children',
    'GET',
    e.token,
    undefined,
    arrayOf(isChildSummary)
  );

/** GET /api/children/:id/journeys with the parent token (newest first). */
export const listJourneys = (e: Endpoint, childId: string) =>
  request<ApiJourney[]>(
    e.url,
    `/api/children/${encodeURIComponent(childId)}/journeys`,
    'GET',
    e.token,
    undefined,
    arrayOf(isJourney)
  );

/** GET /api/journeys/:id/points with the parent token (own child's journey only). */
export const journeyPoints = (e: Endpoint, journeyId: number) =>
  request<ApiPoint[]>(
    e.url,
    `/api/journeys/${journeyId}/points`,
    'GET',
    e.token,
    undefined,
    arrayOf(isPoint)
  );

/** POST /api/children/:id/preset with the parent token: queues a preset change (202). */
export const queuePreset = (e: Endpoint, childId: string, preset: PresetName) =>
  request<{ presetChange: PresetChange }>(
    e.url,
    `/api/children/${encodeURIComponent(childId)}/preset`,
    'POST',
    e.token,
    { preset },
    (v): v is { presetChange: PresetChange } => isObject(v) && isPresetChange(v.presetChange)
  );

/** DELETE /api/children/:id with the parent token: unpairs the child (its points stay). */
export const unpairChild = (e: Endpoint, childId: string) =>
  request<void>(e.url, `/api/children/${encodeURIComponent(childId)}`, 'DELETE', e.token);

export type LiveHandlers = {
  onEvent: (event: LiveEvent) => void;
  /** After every successful watch, first connect included only when the watch was waiting for it, and after each reconnect. */
  onWatching?: () => void;
  /** True on connect, false on disconnect or a failed connect. */
  onConnection?: (up: boolean) => void;
};

export type LiveChannel = {
  /** Follows one child; resolves with the server's { ok }. Waits for the connection when it is not up yet. */
  watch: (deviceId: string) => Promise<boolean>;
  close: () => void;
};

/** The live channel: a Socket.IO connection authenticated with the parent token, with one watched child. */
export function openLiveChannel(e: Endpoint, handlers: LiveHandlers): LiveChannel {
  const socket = io(e.url, { auth: { token: e.token }, transports: ['websocket'] });
  let watched: string | null = null;
  let waiting: ((ok: boolean) => void)[] = [];

  const join = (deviceId: string) =>
    new Promise<boolean>((resolve) =>
      socket.emit('watch', { deviceId }, (ack: { ok?: boolean } | undefined) =>
        resolve(ack?.ok === true)
      )
    );

  socket.on('connect', () => {
    handlers.onConnection?.(true);
    const id = watched;
    if (id === null) return;
    join(id).then((ok) => {
      if (ok) handlers.onWatching?.();
      const resolvers = waiting;
      waiting = [];
      resolvers.forEach((resolve) => resolve(ok));
    });
  });
  socket.on('disconnect', () => handlers.onConnection?.(false));
  socket.on('connect_error', () => handlers.onConnection?.(false));

  const forChild = (fn: (m: Record<string, unknown>) => LiveEvent) => (m: unknown) => {
    if (typeof m === 'object' && m !== null && (m as { deviceId?: unknown }).deviceId === watched) {
      handlers.onEvent(fn(m as Record<string, unknown>));
    }
  };
  socket.on(
    'location',
    forChild((m) => ({ type: 'location', point: m.point as ApiPoint }))
  );
  socket.on(
    'pause',
    forChild((m) => ({ type: 'pause', paused: m.paused === true, at: Number(m.at) }))
  );
  socket.on(
    'unpaired',
    forChild(() => ({ type: 'unpaired' }))
  );
  socket.on(
    'preset',
    forChild((m) => ({
      type: 'preset',
      presetChange: m.presetChange as PresetChange,
      preset: m.preset as PresetName,
    }))
  );

  return {
    watch: (deviceId) => {
      watched = deviceId;
      if (socket.connected) return join(deviceId);
      return new Promise<boolean>((resolve) => waiting.push(resolve));
    },
    close: () => {
      watched = null;
      socket.close();
    },
  };
}
