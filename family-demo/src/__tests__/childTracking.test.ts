import { PRESET_GEOLOCATION } from '../../../server/src/presets';
import {
  afterHttp,
  buildChildConfig,
  describeAccess,
  parseFlags,
  presetFromState,
  uploadAge,
  type ChildView,
} from '../childTracking';
import type { Session } from '../setup';

type Child = Extract<Session, { role: 'child' }>;
const session: Child = {
  role: 'child',
  url: 'http://localhost:8791',
  childToken: 'child-secret-token-123',
  childId: 'c1',
  parentName: 'Alex',
};

describe('child tracking config', () => {
  it('uploads batches to <url>/api/locations with the child token and the Balanced preset header', () => {
    const config = buildChildConfig(session);
    expect(config.http).toEqual({
      url: 'http://localhost:8791/api/locations',
      method: 'POST',
      autoSync: true,
      batchSync: true,
      maxBatchSize: 50,
      headers: { Authorization: 'Bearer child-secret-token-123', 'X-Preset': 'balanced' },
    });
  });

  it('keeps tracking after the OS kills the app and after a reboot: stopOnTerminate off, startOnBoot on', () => {
    expect(buildChildConfig(session).app).toEqual({
      stopOnTerminate: false,
      startOnBoot: true,
      notification: { sticky: true },
    });
  });

  it('sends the five Balanced geolocation keys', () => {
    expect(buildChildConfig(session).geolocation).toEqual({
      desiredAccuracy: 10,
      distanceFilter: 10,
      disableElasticity: false,
      locationUpdateInterval: 1000,
      fastestLocationUpdateInterval: -1,
    });
  });

  it('equals the Balanced preset the server sends in a setConfig command', () => {
    expect(buildChildConfig(session).geolocation).toEqual(PRESET_GEOLOCATION.balanced);
  });

  it('keeps the token out of everything but the Authorization header, with no params or extras', () => {
    const config = buildChildConfig(session);
    const http = config.http as Record<string, unknown>;
    const headers = http.headers as Record<string, string>;
    const rest = JSON.stringify({
      ...config,
      http: { ...http, headers: { 'X-Preset': headers['X-Preset'] } },
    });
    expect(rest).not.toContain(session.childToken);
    expect(http.params).toBeUndefined();
    expect(config.extras).toBeUndefined();
    expect(http.extras).toBeUndefined();
  });

  it('does not double the slash when the address ends with one', () => {
    const http = buildChildConfig({ ...session, url: 'https://h.example/' }).http as {
      url: string;
    };
    expect(http.url).toBe('https://h.example/api/locations');
  });
});

describe('current preset', () => {
  it.each([
    ['precise', { http: { headers: { 'X-Preset': 'precise' } } }],
    ['powerSaving', { http: { headers: { 'X-Preset': 'powerSaving' } } }],
    ['balanced', { http: { headers: { 'X-Preset': 'balanced' } } }],
    ['balanced', { http: { headers: {} } }],
    ['balanced', { http: {} }],
    ['balanced', {}],
    ['balanced', { http: { headers: { 'X-Preset': 'turbo' } } }],
    ['balanced', { http: { headers: { 'X-Preset': 5 } } }],
    ['balanced', { http: null }],
  ])('reads %s from %j', (expected, state) => {
    expect(presetFromState(state as never)).toBe(expected);
  });
});

describe('screen state after an upload event', () => {
  const view: ChildView = { phase: 'sharing', lastUploadAt: null };
  it('records the time of a successful upload', () => {
    expect(afterHttp(view, { success: true, status: 200 }, 1000)).toEqual({
      phase: 'sharing',
      lastUploadAt: 1000,
    });
  });
  it('keeps the last good time when an upload fails without 401', () => {
    const v: ChildView = { phase: 'sharing', lastUploadAt: 500 };
    expect(afterHttp(v, { success: false, status: 500 }, 1000)).toEqual(v);
    expect(afterHttp(v, { success: false, status: 0 }, 1000)).toEqual(v);
  });
  it('shows Not paired on a 401 and keeps it there', () => {
    const v: ChildView = { phase: 'sharing', lastUploadAt: 500 };
    const out = afterHttp(v, { success: false, status: 401 }, 1000);
    expect(out).toEqual({ phase: 'unpaired', lastUploadAt: 500 });
    expect(afterHttp(out, { success: true, status: 200 }, 2000).phase).toBe('unpaired');
  });
  it('ignores upload events while sharing is paused', () => {
    const v: ChildView = { phase: 'paused', lastUploadAt: 500 };
    expect(afterHttp(v, { success: true, status: 200 }, 1000)).toEqual(v);
  });
});

describe('time since the last upload', () => {
  it.each([
    [null, 10_000, 'none yet'],
    [10_000, 10_000, 'just now'],
    [10_000, 14_000, 'just now'],
    [10_000, 40_000, '30 s ago'],
    [0, 119_000, '119 s ago'],
    [0, 120_000, '2 min ago'],
    [0, 3_599_000, '59 min ago'],
    [0, 3_600_000, '1 h ago'],
    [20_000, 10_000, 'just now'],
  ])('last %s at %s reads "%s"', (last, now, label) => {
    expect(uploadAge(last, now)).toBe(label);
  });
});

describe('permission steps', () => {
  it('is ready on Always access', () => {
    expect(
      describeAccess({ level: 'always', precise: true, notificationsAllowed: true }, 'android')
    ).toMatchObject({
      ready: true,
      problem: null,
    });
  });
  it('explains a refused foreground access', () => {
    const d = describeAccess({ level: 'none', precise: false }, 'android');
    expect(d.ready).toBe(false);
    expect(d.problem).toMatch(/location/i);
    expect(d.problem).toMatch(/settings/i);
  });
  it('asks for "Allow all the time" when only While using the app is granted', () => {
    const d = describeAccess({ level: 'whileUsing', precise: true }, 'android');
    expect(d.ready).toBe(false);
    expect(d.problem).toMatch(/Allow all the time/);
    expect(describeAccess({ level: 'whileUsing', precise: true }, 'ios').problem).toMatch(/Always/);
  });
  it('treats approximate location as not enough', () => {
    const d = describeAccess({ level: 'approximate', precise: false }, 'ios');
    expect(d.ready).toBe(false);
    expect(d.problem).toMatch(/precise/i);
  });
  it('still shares when Android notifications are refused, and says what that hides', () => {
    const d = describeAccess(
      { level: 'always', precise: true, notificationsAllowed: false },
      'android'
    );
    expect(d.ready).toBe(true);
    expect(d.problem).toBeNull();
    expect(d.notice).toMatch(/notification/i);
  });
  it('has no notice when notifications are allowed or not reported', () => {
    expect(describeAccess({ level: 'always', precise: true }, 'ios').notice).toBeNull();
    expect(
      describeAccess({ level: 'always', precise: true, notificationsAllowed: true }, 'android')
        .notice
    ).toBeNull();
  });
});

describe('stored child flags', () => {
  const off = {
    paused: false,
    permissionsAsked: false,
    unpaired: false,
    pendingServerPause: false,
    paceKicked: false,
  };
  it.each([
    [null, off],
    ['', off],
    ['not json', off],
    ['[1]', off],
    ['{"paused":true}', { ...off, paused: true }],
    ['{"paused":"yes","permissionsAsked":true}', { ...off, permissionsAsked: true }],
    ['{"unpaired":true}', { ...off, unpaired: true }],
    [
      '{"pendingServerPause":true,"paused":true}',
      { ...off, paused: true, pendingServerPause: true },
    ],
    ['{"paceKicked":true}', { ...off, paceKicked: true }],
  ])('reads %j', (raw, expected) => {
    expect(parseFlags(raw)).toEqual(expected);
  });
});

describe('diagnostic log level build flag', () => {
  const FLAG = 'EXPO_PUBLIC_WT_LOG_LEVEL';
  const saved = process.env[FLAG];
  afterEach(() => {
    if (saved === undefined) delete process.env[FLAG];
    else process.env[FLAG] = saved;
  });

  it('adds no logger keys when the flag is unset or empty', () => {
    delete process.env[FLAG];
    expect(buildChildConfig(session)).not.toHaveProperty('logger');
    process.env[FLAG] = '';
    expect(buildChildConfig(session)).not.toHaveProperty('logger');
  });

  it('adds logLevel and logMaxDays 3 with the canonical level name', () => {
    process.env[FLAG] = 'debug';
    expect(buildChildConfig(session).logger).toEqual({ logLevel: 'Debug', logMaxDays: 3 });
    process.env[FLAG] = ' VERBOSE ';
    expect(buildChildConfig(session).logger).toEqual({ logLevel: 'Verbose', logMaxDays: 3 });
  });

  it('ignores a value that is not a level name', () => {
    process.env[FLAG] = 'loud';
    expect(buildChildConfig(session)).not.toHaveProperty('logger');
  });

  it('keeps the token out of the logger keys', () => {
    process.env[FLAG] = 'debug';
    expect(JSON.stringify(buildChildConfig(session).logger)).not.toContain(
      'child-secret-token-123'
    );
  });
});
