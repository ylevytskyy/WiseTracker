#!/usr/bin/env node
// The rows of the HTTP matrix (slice 8.2b). Started by scripts/http-matrix.sh once the mock server runs and the
// debug example app is up and polling the mock server's command channel. Plain node, no dependencies.
//
// Environment: PLATFORM (label), MOCK_URL (default http://127.0.0.1:8787, as the script sees the mock server),
// APP_URL (the same server as the app sees it, default the same), APP_TLS_URL (https endpoint as the app sees it,
// optional: without it the HTTPS-to-HTTP row is reported as SKIP), KILL_CMD and LAUNCH_CMD (shell commands that end
// and start the app process), ONLY (comma separated row names to run).
// WT_MATRIX_SEED (required by the authorization rows, set by http-matrix.sh) makes every test token distinctive;
// http-matrix.sh scans logs/ for it afterwards. Tokens are never printed.
// Output: one PASS or FAIL line per row and a summary. Request bodies and header values are never printed;
// the only body reads are in-memory comparisons of the uploaded record ids. Exit 1 when any row failed.
import { execSync } from 'node:child_process';
import { withholdSeed } from './http-matrix-guard.mjs';

const MOCK = process.env.MOCK_URL ?? 'http://127.0.0.1:8787';
const APP = process.env.APP_URL ?? MOCK;
const APP_TLS = process.env.APP_TLS_URL ?? '';
const PLATFORM = process.env.PLATFORM ?? 'unknown';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function mock(method, path, value) {
  const res = await fetch(MOCK + path, {
    method,
    body: value === undefined ? undefined : JSON.stringify(value),
  });
  const text = await res.text();
  return { status: res.status, json: text ? JSON.parse(text) : null };
}
const resetMock = () => mock('POST', '/__reset');
const script = (list) => mock('POST', '/__script', list);
const received = async () => (await mock('GET', '/__received')).json;

async function waitFor(fn, ms, what) {
  const end = Date.now() + ms;
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() > end) throw new Error('timed out waiting for ' + what);
    await sleep(100);
  }
}

/** Sends a command to the app and returns its result without waiting for it. */
async function send(op, args = {}) {
  const { json } = await mock('POST', '/__cmd', { op, ...args });
  return json.id;
}
async function result(id, ms, what) {
  return waitFor(
    async () => {
      const r = await mock('GET', '/__result?id=' + id);
      return r.status === 200 ? r.json : null;
    },
    ms,
    what
  );
}
async function cmd(op, args = {}, ms = 30000) {
  return result(await send(op, args), ms, 'the app to answer ' + op);
}

const queue = (action, count = 0, fire = false) => cmd('queue', { action, count, fire });
const HTTP_DEFAULTS = { autoSync: false, batchSync: true, maxBatchSize: 50, timeout: 5000 };
const configure = (http) =>
  cmd('config', { config: { http: { url: APP + '/u', ...HTTP_DEFAULTS, ...http } } });

/** Resets the mock server and the queue, configures http and fills the queue with n made-up rows. */
async function setup(n, http = {}) {
  await resetMock();
  await queue('clear');
  await cmd('events');
  await configure(http);
  if (n > 0) await queue('insert', n);
}

/** Http events of the app, accumulated until there are at least n (or 4 s pass). */
async function collectEvents(n, op = 'events') {
  const all = [];
  const end = Date.now() + 4000;
  for (;;) {
    all.push(...(await cmd(op)).events);
    if (all.length >= n || Date.now() > end) return all;
    await sleep(150);
  }
}

const uuids = (body) => [...String(body).matchAll(/mx-[0-9A-Fa-f-]{36}/g)].map((m) => m[0]);

class Row {
  constructor() {
    this.problems = [];
  }
  eq(actual, expected, what) {
    if (JSON.stringify(actual) !== JSON.stringify(expected)) {
      this.problems.push(
        `${what}: expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`
      );
    }
  }
  ok(cond, what) {
    if (!cond) this.problems.push(what);
  }
}

const rows = [];
const row = (name, fn) => rows.push({ name, fn });

for (const status of [200, 201, 204]) {
  row(`${status} success`, async (t) => {
    await setup(3);
    await script([{ status }]);
    const r = await cmd('sync');
    t.eq([r.ok, r.uploaded], [true, 3], 'sync result');
    t.eq((await queue('count')).total, 0, 'rows left');
    t.eq((await received()).length, 1, 'requests');
    t.eq((await collectEvents(1)).at(-1), { success: true, status }, 'last http event');
  });
}

/** A failing drain: sync rejects with SYNC_FAILED and the status, nothing is deleted, one http failure event. */
function failRow(name, steps, { status, requests = 1, http, extra } = {}) {
  row(name, async (t) => {
    await setup(3, http);
    await script(steps);
    const started = Date.now();
    const r = await cmd('sync');
    t.eq([r.ok, r.code, r.status], [false, 'SYNC_FAILED', status], 'sync result');
    const q = await queue('count');
    t.eq([q.total, q.uploadable], [3, 3], 'rows kept and unlocked');
    t.eq((await received()).length, requests, 'requests');
    t.eq((await collectEvents(1)).at(-1), { success: false, status }, 'last http event');
    if (extra) await extra(t, Date.now() - started);
  });
}

const OTHER = 'http://127.0.0.1:8787/moved';
failRow('202 is a failure', [{ status: 202 }], { status: 202 });
failRow('301 is not followed', [{ status: 301, location: OTHER }, { status: 200 }], {
  status: 301,
});
failRow(
  '302 is not followed, nothing deleted',
  [{ status: 302, location: OTHER }, { status: 200 }],
  { status: 302 }
);
failRow('303 is not followed', [{ status: 303, location: OTHER }, { status: 200 }], {
  status: 303,
});
failRow(
  '307 to another host fails',
  [{ status: 307, location: 'http://localhost:8787/x' }, { status: 200 }],
  {
    status: 307,
  }
);
failRow(
  '21 redirects fail',
  Array.from({ length: 25 }, () => ({ status: 307, location: OTHER })),
  {
    status: 307,
    requests: 21,
  }
);
failRow('401 is a failure', [{ status: 401, body: 'no' }], { status: 401 });
failRow('500 is a failure', [{ status: 500 }], { status: 500 });
failRow('timeout', [{ status: 200, delayMs: 8000 }], {
  status: 0,
  http: { timeout: 1500 },
  extra: (t, ms) =>
    t.ok(ms < 6000, `timeout fired after ${ms} ms, expected well under the 8000 ms delay`),
});
failRow('server closes the connection', [{ closeConnection: true }], { status: 0 });

for (const status of [307, 308]) {
  row(`${status} same host is followed`, async (t) => {
    await setup(3);
    await script([{ status, location: 'http://127.0.0.1:8787/again' }, { status: 200 }]);
    const r = await cmd('sync');
    t.eq([r.ok, r.uploaded], [true, 3], 'sync result');
    const got = await received();
    t.eq(
      got.map((g) => [g.method, g.path]),
      [
        ['POST', '/u'],
        ['POST', '/again'],
      ],
      'requests'
    );
    t.ok(
      got.length === 2 && got[0].body === got[1].body && got[0].body.length > 0,
      'same body resent'
    );
    t.eq((await queue('count')).total, 0, 'rows left');
    t.eq((await collectEvents(1)).at(-1), { success: true, status: 200 }, 'last http event');
  });
}

if (APP_TLS) {
  row('308 HTTPS to HTTP fails', async (t) => {
    await setup(3, { url: APP_TLS + '/u' });
    await script([{ status: 308, location: 'http://127.0.0.1:8787/down' }, { status: 200 }]);
    const r = await cmd('sync');
    t.eq([r.ok, r.code, r.status], [false, 'SYNC_FAILED', 308], 'sync result');
    t.eq((await received()).length, 1, 'requests (the http target must not be called)');
    const q = await queue('count');
    t.eq([q.total, q.uploadable], [3, 3], 'rows kept and unlocked');
    t.eq((await collectEvents(1)).at(-1), { success: false, status: 308 }, 'last http event');
  });
}

row('batch failure keeps the rest (120 rows, batches of 50: 200 then 500)', async (t) => {
  await setup(120);
  await script([{ status: 200 }, { status: 500 }]);
  const r = await cmd('sync');
  t.eq([r.ok, r.status], [false, 500], 'sync result');
  const q = await queue('count');
  t.eq([q.total, q.uploadable], [70, 70], 'rows left');
});

row('blank URL: sync rejects NO_URL and deletes nothing', async (t) => {
  await setup(3, { url: '' });
  const r = await cmd('sync');
  t.eq([r.ok, r.code], [false, 'NO_URL'], 'sync result');
  t.eq((await queue('count')).total, 3, 'rows left');
  t.eq((await received()).length, 0, 'requests');
});

row('new record trigger uploads on its own (autoSync)', async (t) => {
  await setup(0, { autoSync: true });
  await script([{ status: 200 }]);
  await queue('insert', 2, true);
  const events = await collectEvents(1);
  t.eq(events.at(-1), { success: true, status: 200 }, 'http event');
  t.eq((await queue('count')).total, 0, 'rows left');
  t.eq((await received()).length, 1, 'requests');
});

row(
  'process killed mid-request: claimed rows recovered after restart, uploaded once',
  async (t) => {
    await setup(3, { timeout: 30000 });
    await script([{ status: 200, delayMs: 20000 }]);
    await send('sync');
    const first = await waitFor(
      async () => (await received())[0],
      15000,
      'the request to reach the server'
    );
    const before = new Set(uuids(first.body));
    t.eq(before.size, 3, 'record ids in the interrupted request');
    const mid = await queue('count');
    t.eq(
      [mid.total, mid.uploadable, mid.claimed],
      [3, 0, 3],
      'rows claimed while the request is in flight'
    );
    await relaunch();
    await resetMock();
    await configure({ timeout: 30000 });
    const q = await queue('count');
    t.eq([q.total, q.uploadable, q.claimed], [3, 3, 0], 'rows after restart (recovered, unlocked)');
    const r = await cmd('sync');
    t.eq([r.ok, r.uploaded], [true, 3], 'sync after restart');
    const got = await received();
    t.eq(got.length, 1, 'requests after restart');
    const after = new Set(uuids(got[0]?.body));
    t.ok(
      after.size === 3 && [...after].every((u) => before.has(u)),
      'the same three records are uploaded'
    );
    t.eq((await queue('count')).total, 0, 'rows left');
  }
);

async function relaunch() {
  if (!process.env.KILL_CMD || !process.env.LAUNCH_CMD)
    throw new Error('KILL_CMD and LAUNCH_CMD are required');
  execSync(process.env.KILL_CMD, { stdio: 'ignore' });
  await sleep(1500);
  await resetMock();
  for (let attempt = 1; ; attempt++) {
    execSync(process.env.LAUNCH_CMD, { stdio: 'ignore' });
    try {
      await cmd('ping', {}, 90000);
      return;
    } catch (e) {
      if (attempt >= 3) throw e;
      execSync(process.env.KILL_CMD, { stdio: 'ignore' });
      await resetMock();
    }
  }
}

// ---------------------------------------------------------------- Authorization (slice 8.3b)
// The mock server checks the Authorization header of uploads against the token it currently holds as valid
// (POST /__auth) and answers refresh requests as scripted (POST /__refresh). Every token below contains the run's
// random seed; rows compare and never print them. The "authorized" flag on each recorded upload is the proof of
// which token the app sent.
const SEED = process.env.WT_MATRIX_SEED ?? '';
const tok = (name) => `wtm-${SEED}-${name}`;
const authEvents = (n) => collectEvents(n, 'authevents');
const refreshScript = (list) => mock('POST', '/__refresh', list);
const mockAuth = (accessToken, refreshToken) =>
  mock('POST', '/__auth', { accessToken, refreshToken });
const refreshCount = async () => (await mock('GET', '/__auth')).json.refreshCount;
const paths = (got) => got.map((g) => g.path);
const uploadAuth = (got) => got.filter((g) => g.path === '/u').map((g) => g.authorized);

/**
 * n rows in the queue; the app holds `app` tokens (and a refresh setup unless refresh is false), the mock server
 * accepts `server` as the access token. expires: Unix seconds or -1.
 */
async function authSetup(n, { app, server, expires = -1, refresh = true }) {
  if (!SEED) throw new Error('WT_MATRIX_SEED is required for the authorization rows');
  await setup(n);
  await cmd('authevents');
  await mockAuth(server.access, server.refresh);
  await cmd('auth', {
    strategy: 'JWT',
    accessToken: app.access,
    refreshToken: app.refresh,
    refreshUrl: refresh ? APP + '/refresh' : '',
    refreshPayload: refresh ? { refresh_token: '{refreshToken}' } : {},
    refreshHeaders: {},
    expires,
  });
}
const nowSec = () => Math.floor(Date.now() / 1000);

row('auth: proactive refresh before the first upload', async (t) => {
  await authSetup(3, {
    app: { access: tok('p-old'), refresh: tok('p-r-old') },
    server: { access: tok('p-old'), refresh: tok('p-r-old') },
    expires: nowSec() + 30,
  });
  await refreshScript([
    { accessToken: tok('p-new'), refreshToken: tok('p-r-new'), expiresIn: 3600 },
  ]);
  await script([{ status: 204 }]);
  const r = await cmd('sync');
  t.eq([r.ok, r.uploaded], [true, 3], 'sync result');
  const got = await received();
  t.eq(paths(got), ['/refresh', '/u'], 'requests (refresh first)');
  t.eq(got[0]?.refreshTokenOk, true, 'refresh payload carried the refresh token');
  t.eq(uploadAuth(got), [true], 'the upload used the refreshed token');
  t.eq(await authEvents(1), [{ success: true, status: 200 }], 'authorization events');
  t.eq((await collectEvents(1)).at(-1), { success: true, status: 204 }, 'last http event');
  const c = await cmd('authcheck', { accessToken: tok('p-new'), refreshToken: tok('p-r-new') });
  t.eq(c.found, true, 'the stored tokens can be read');
  t.ok(c.accessMatches && c.refreshMatches, 'the refreshed tokens are stored');
  t.eq((await queue('count')).total, 0, 'rows left');
});

row('auth: 401 then refresh then retry is accepted (204)', async (t) => {
  await authSetup(3, {
    app: { access: tok('a-old'), refresh: tok('a-r-old') },
    server: { access: tok('a-srv'), refresh: tok('a-r-old') },
  });
  await refreshScript([
    { accessToken: tok('a-new'), refreshToken: tok('a-r-new'), expiresIn: 3600 },
  ]);
  await script([{ status: 204 }]);
  const r = await cmd('sync');
  t.eq([r.ok, r.uploaded], [true, 3], 'sync result');
  const got = await received();
  t.eq(paths(got), ['/u', '/refresh', '/u'], 'requests');
  t.eq(uploadAuth(got), [false, true], 'first upload rejected, retry authorized');
  t.eq(got[1]?.refreshTokenOk, true, 'refresh payload carried the refresh token');
  t.eq(await authEvents(1), [{ success: true, status: 200 }], 'authorization events');
  t.eq(
    await collectEvents(2),
    [
      { success: false, status: 401 },
      { success: true, status: 204 },
    ],
    'http events (one per attempt)'
  );
  const c = await cmd('authcheck', { accessToken: tok('a-new'), refreshToken: tok('a-r-new') });
  t.eq(c.found, true, 'the stored tokens can be read');
  t.ok(c.accessMatches && c.refreshMatches, 'the refreshed tokens are stored');
  t.eq((await queue('count')).total, 0, 'rows left');
});

row('auth: 401 then refresh then 401 unlocks and halts, no second refresh', async (t) => {
  await authSetup(3, {
    app: { access: tok('b-old'), refresh: tok('b-r-old') },
    server: { access: tok('b-srv'), refresh: tok('b-r-old') },
  });
  // The new token is issued but the server does not accept it.
  await refreshScript([
    { accessToken: tok('b-new'), activate: false },
    { accessToken: tok('b-new2') },
  ]);
  const r = await cmd('sync');
  t.eq([r.ok, r.code, r.status], [false, 'SYNC_FAILED', 401], 'sync result');
  const got = await received();
  t.eq(paths(got), ['/u', '/refresh', '/u'], 'requests');
  t.eq(uploadAuth(got), [false, false], 'both uploads rejected');
  t.eq(await refreshCount(), 1, 'refresh requests');
  const q = await queue('count');
  t.eq([q.total, q.uploadable], [3, 3], 'rows kept and unlocked');
  t.eq(
    await collectEvents(2),
    [
      { success: false, status: 401 },
      { success: false, status: 401 },
    ],
    'http events'
  );
});

row('auth: refresh answered 302 is refused (REDIRECT_REFUSED)', async (t) => {
  await authSetup(3, {
    app: { access: tok('c-old'), refresh: tok('c-r-old') },
    server: { access: tok('c-srv'), refresh: tok('c-r-old') },
  });
  await refreshScript([{ mode: '302', location: '/moved' }]);
  const r = await cmd('sync');
  t.eq([r.ok, r.code, r.status], [false, 'SYNC_FAILED', 401], 'sync result');
  t.eq(paths(await received()), ['/u', '/refresh'], 'requests (the redirect is not followed)');
  t.eq(
    await authEvents(1),
    [{ success: false, status: 302, error: 'REDIRECT_REFUSED' }],
    'authorization events'
  );
  const q = await queue('count');
  t.eq([q.total, q.uploadable], [3, 3], 'rows kept and unlocked');
  t.eq((await collectEvents(1)).at(-1), { success: false, status: 401 }, 'last http event');
});

row('auth: refresh 2xx without a token is NO_TOKEN and the upload fails as 401', async (t) => {
  await authSetup(3, {
    app: { access: tok('d-old'), refresh: tok('d-r-old') },
    server: { access: tok('d-srv'), refresh: tok('d-r-old') },
  });
  await refreshScript([{ mode: 'no-token' }, { mode: 'no-token' }]);
  const r = await cmd('sync');
  t.eq([r.ok, r.code, r.status], [false, 'SYNC_FAILED', 401], 'sync result');
  const got = await received();
  t.eq(paths(got).slice(0, 2), ['/u', '/refresh'], 'requests start with upload then refresh');
  t.ok(
    uploadAuth(got).every((a) => a === false),
    'every upload was rejected'
  );
  t.eq(await refreshCount(), 1, 'refresh requests (no second refresh)');
  const [ev] = await authEvents(1);
  t.eq([ev?.success, ev?.status, ev?.error], [true, 200, 'NO_TOKEN'], 'authorization event');
  const q = await queue('count');
  t.eq([q.total, q.uploadable], [3, 3], 'rows kept and unlocked');
  t.eq((await collectEvents(1)).at(-1), { success: false, status: 401 }, 'last http event');
});

row('auth: setConfig during a slow refresh keeps the app token and retries with it', async (t) => {
  await authSetup(3, {
    app: { access: tok('e-old'), refresh: tok('e-r-old') },
    // the server accepts the token the app will set while the refresh is in flight
    server: { access: tok('e-app'), refresh: tok('e-r-app') },
  });
  await refreshScript([
    {
      accessToken: tok('e-issued'),
      refreshToken: tok('e-r-issued'),
      delayMs: 3000,
      activate: false,
    },
  ]);
  await script([{ status: 204 }]);
  const syncId = await send('sync');
  await waitFor(
    async () => (await received()).some((g) => g.path === '/refresh'),
    15000,
    'the refresh request to reach the server'
  );
  await cmd('auth', { accessToken: tok('e-app'), refreshToken: tok('e-r-app') });
  const r = await result(syncId, 30000, 'the sync to finish');
  t.eq([r.ok, r.uploaded], [true, 3], 'sync result');
  const got = await received();
  t.eq(paths(got), ['/u', '/refresh', '/u'], 'requests');
  t.eq(uploadAuth(got), [false, true], 'the retry used the app token');
  const c = await cmd('authcheck', { accessToken: tok('e-app'), refreshToken: tok('e-r-app') });
  t.eq(c.found, true, 'the stored tokens can be read');
  t.ok(c.accessMatches && c.refreshMatches, 'the app tokens were not overwritten');
  t.eq((await queue('count')).total, 0, 'rows left');
});

// ---------------------------------------------------------------- Server-to-device RPC (slice 9.1b)
// A location-upload response (200 or 401) may carry {"background_geolocation": [...]} (mock-server script field
// `rpc`). The app runs the commands on a separate worker after the sync returned, so every check polls. The marker
// below holds the run's seed and travels as a setConfig argument: http-matrix.sh's log scan then proves no RPC
// argument value reaches logs/.
const rpcMarker = () => tok('rpc-marker');
const stateNow = () => cmd('state');
/** Polls the app state until pred(state) holds; returns that state. */
const stateWhere = (pred, what, ms = 15000) =>
  waitFor(
    async () => {
      const s = await stateNow();
      return pred(s) ? s : null;
    },
    ms,
    what
  );
const countIs = (n, what) => waitFor(async () => (await queue('count')).total === n, 15000, what);

/** Runs fn with tracking stopped before and after, and the distance filter and extras put back afterwards. */
async function rpcNeutral(fn) {
  await cmd('stop');
  const base = (await stateNow()).distanceFilter;
  try {
    await fn();
  } finally {
    await cmd('stop').catch(() => {});
    if (typeof base === 'number')
      await cmd('config', {
        config: { geolocation: { distanceFilter: base }, persistence: { extras: {} } },
      }).catch(() => {});
  }
}

row('rpc setConfig on 200', async (t) => {
  await rpcNeutral(async () => {
    await setup(3);
    const before = (await stateNow()).distanceFilter;
    t.ok(before !== 37, 'the distance filter must not start at the value the RPC sets');
    await script([
      {
        status: 200,
        rpc: [
          [
            'setConfig',
            {
              geolocation: { distanceFilter: 37 },
              persistence: { extras: { rpcMarker: rpcMarker() } },
            },
          ],
        ],
      },
    ]);
    const r = await cmd('sync');
    t.eq([r.ok, r.uploaded], [true, 3], 'sync result');
    await stateWhere((s) => s.distanceFilter === 37, 'the distance filter to become 37');
    t.eq((await queue('count')).total, 0, 'rows left');
  });
});

row('rpc stop on 200 (single command form)', async (t) => {
  await rpcNeutral(async () => {
    await setup(3);
    t.eq((await cmd('start')).enabled, true, 'tracking started');
    await script([{ status: 200, rpc: ['stop'] }]);
    const r = await cmd('sync');
    t.ok(
      r.ok === true && r.uploaded >= 3,
      'sync result: ok with at least the 3 rows (tracking may add fixes), got ' +
        JSON.stringify([r.ok, r.uploaded])
    );
    await stateWhere((s) => s.enabled === false, 'tracking to stop');
  });
});

row('rpc changePace on 200', async (t) => {
  await rpcNeutral(async () => {
    await setup(3);
    const started = await cmd('start');
    t.eq([started.enabled, started.isMoving], [true, false], 'tracking started, stationary');
    await script([{ status: 200, rpc: [['changePace', true]] }]);
    const r = await cmd('sync');
    t.ok(
      r.ok === true && r.uploaded >= 3,
      'sync result: ok with at least the 3 rows (tracking may add fixes), got ' +
        JSON.stringify([r.ok, r.uploaded])
    );
    await stateWhere((s) => s.enabled === true && s.isMoving === true, 'isMoving to become true');
  });
});

row('rpc single command form with an argument (changePace false)', async (t) => {
  await rpcNeutral(async () => {
    await setup(3);
    t.eq((await cmd('start')).enabled, true, 'tracking started');
    t.eq((await cmd('changePace', { isMoving: true })).isMoving, true, 'moving before the RPC');
    await script([{ status: 200, rpc: ['changePace', false] }]);
    const r = await cmd('sync');
    t.ok(
      r.ok === true && r.uploaded >= 3,
      'sync result: ok with at least the 3 rows (tracking may add fixes), got ' +
        JSON.stringify([r.ok, r.uploaded])
    );
    await stateWhere((s) => s.isMoving === false, 'isMoving to become false');
  });
});

row('rpc invalid commands are skipped, stop still runs', async (t) => {
  await rpcNeutral(async () => {
    await setup(3);
    t.eq((await cmd('start')).enabled, true, 'tracking started');
    await script([
      {
        status: 200,
        rpc: [['bogus'], ['setConfig', 'not-an-object'], ['changePace', 'yes'], ['stop']],
      },
    ]);
    const r = await cmd('sync');
    t.ok(
      r.ok === true && r.uploaded >= 3,
      'sync result: ok with at least the 3 rows (tracking may add fixes), got ' +
        JSON.stringify([r.ok, r.uploaded])
    );
    await stateWhere((s) => s.enabled === false, 'tracking to stop');
  });
});

row('rpc destroyLocations on 200 deletes the rows of the next batch too', async (t) => {
  await rpcNeutral(async () => {
    // 3 rows, batches of 1: batch 1 answers 200 with the command, batch 2 answers 500 (without the RPC two rows
    // would stay: the 500 keeps them). Total 0 can only come from destroyLocations.
    await setup(3, { maxBatchSize: 1, batchSync: true });
    await script([
      { status: 200, rpc: [['destroyLocations']] },
      { status: 500, delayMs: 500 },
    ]);
    await cmd('sync');
    await countIs(0, 'destroyLocations to empty the queue');
    t.ok((await received()).length <= 2, 'at most the first two batches were requested');
  });
});

row('rpc destroyLocations on 401 (rows kept by the 401 are then destroyed)', async (t) => {
  await rpcNeutral(async () => {
    await setup(3);
    // The auth rows leave tokens and a refresh URL behind; without them the 401 is final (no refresh, no retry).
    await cmd('auth', {
      accessToken: '',
      refreshToken: '',
      refreshUrl: '',
      refreshPayload: {},
      refreshHeaders: {},
      expires: -1,
    });
    await script([{ status: 401, rpc: [['destroyLocations']] }]);
    const r = await cmd('sync');
    t.eq([r.ok, r.code, r.status], [false, 'SYNC_FAILED', 401], 'sync result');
    await countIs(0, 'destroyLocations to empty the queue (a plain 401 keeps the rows)');
  });
});

const only = (process.env.ONLY ?? '').split(',').filter(Boolean);
const selected = rows.filter((r) => only.length === 0 || only.some((o) => r.name.includes(o)));
if (!APP_TLS && only.length === 0) {
  console.log('SKIP [' + PLATFORM + '] 308 HTTPS to HTTP fails: no APP_TLS_URL');
}
let failed = 0;
const summary = [];
try {
  const ping = await cmd('ping', {}, 180000);
  if (ping.platform !== PLATFORM)
    throw new Error(
      `the app on the channel is ${ping.platform}, not ${PLATFORM} (another app is polling?)`
    );
} catch (e) {
  console.log(
    'FAIL [' + PLATFORM + '] the app does not answer on the command channel: ' + e.message
  );
  process.exit(1);
}
for (const { name, fn } of selected) {
  const t = new Row();
  const started = Date.now();
  try {
    await fn(t);
  } catch (e) {
    t.problems.push('error: ' + (e instanceof Error ? e.message : String(e)));
  }
  const ms = Date.now() - started;
  // A row never prints a token: a line holding this run's seed is withheld and the row fails.
  const shown = withholdSeed(t.problems.join('; '), SEED);
  if (shown.leaked) t.problems = ['a test token reached the output (withheld)'];
  if (t.problems.length === 0) {
    summary.push(`PASS [${PLATFORM}] ${name} (${ms} ms)`);
  } else {
    failed++;
    summary.push(`FAIL [${PLATFORM}] ${name} (${ms} ms): ${shown.text}`);
  }
  console.log(withholdSeed(summary.at(-1), SEED).text);
}
console.log(`\n${selected.length - failed} of ${selected.length} rows passed on ${PLATFORM}`);
process.exit(failed === 0 && selected.length > 0 ? 0 : 1);
