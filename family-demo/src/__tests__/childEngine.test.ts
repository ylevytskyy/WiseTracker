import { PRESET_GEOLOCATION } from '../../../server/src/presets';
import { startSharing, type Engine } from '../childEngine';
import type { Session } from '../setup';

type Child = Extract<Session, { role: 'child' }>;
const session: Child = {
  role: 'child',
  url: 'http://localhost:8791',
  childToken: 'new-token',
  childId: 'c1',
  parentName: 'Alex',
};
const URL = 'http://localhost:8791/api/locations';

type Stored = {
  geolocation?: Record<string, unknown>;
  http?: Record<string, unknown>;
  app?: Record<string, unknown>;
  logger?: Record<string, unknown>;
};
type Cfg = Record<string, any>;

/**
 * An engine that stores config the way TrackingRuntime does: the first boot commits whatever ready() gets, a later
 * ready() commits only when reset is not false, setConfig merges one level deep and replaces http.headers whole.
 */
function fakeEngine(opts: { firstBoot: boolean; stored?: Stored; enabled?: boolean }) {
  let firstBoot = opts.firstBoot;
  let enabled = opts.enabled ?? false;
  let stored: Stored = JSON.parse(JSON.stringify(opts.stored ?? {}));
  const calls: { name: string; arg?: Cfg | boolean }[] = [];
  const state = () => ({
    ...stored,
    ready: true,
    enabled,
    isMoving: false,
    isFirstBoot: firstBoot,
  });
  const merge = (c: Cfg) => {
    const { reset: _reset, ...rest } = c;
    stored = {
      geolocation: { ...stored.geolocation, ...rest.geolocation },
      http: {
        ...stored.http,
        ...rest.http,
        headers: rest.http?.headers ?? stored.http?.headers,
      },
      app: { ...stored.app, ...rest.app },
      ...(stored.logger || rest.logger ? { logger: { ...stored.logger, ...rest.logger } } : {}),
    };
  };
  const engine: Engine = {
    async ready(c: Cfg) {
      calls.push({ name: 'ready', arg: c });
      if (firstBoot || c.reset !== false) {
        stored = {};
        merge(c);
        firstBoot = false;
      }
      return state() as never;
    },
    async setConfig(c: Cfg) {
      calls.push({ name: 'setConfig', arg: c });
      merge(c);
      return state() as never;
    },
    async start() {
      calls.push({ name: 'start' });
      enabled = true;
      return state() as never;
    },
    async changePace(m: boolean) {
      calls.push({ name: 'changePace', arg: m });
      return state() as never;
    },
  };
  return {
    engine,
    calls,
    get stored() {
      return stored;
    },
    names: () => calls.map((c) => c.name),
  };
}

/** The app keys of a phone that survives the OS killing the app and a reboot. */
const SURVIVING_APP = { stopOnTerminate: false, startOnBoot: true, notification: { sticky: true } };

const preciseStored: Stored = {
  app: { ...SURVIVING_APP },
  geolocation: { ...PRESET_GEOLOCATION.precise },
  http: {
    url: URL,
    method: 'POST',
    headers: { Authorization: 'Bearer new-token', 'X-Preset': 'precise' },
  },
};

describe('starting the engine for a paired child', () => {
  it('on the very first boot stores the session upload address, token and the Balanced preset', async () => {
    const f = fakeEngine({ firstBoot: true });
    await startSharing(f.engine, session, { kick: true });
    expect(f.stored.http).toMatchObject({
      url: URL,
      headers: { Authorization: 'Bearer new-token', 'X-Preset': 'balanced' },
    });
    expect(f.stored.geolocation).toEqual(PRESET_GEOLOCATION.balanced);
    expect(f.names()).toEqual(['ready', 'start', 'changePace']);
  });

  it('keeps the preset the parent set when the app is opened again (every cold start is ready: true)', async () => {
    const f = fakeEngine({ firstBoot: false, stored: preciseStored, enabled: true });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.http?.headers).toEqual({
      Authorization: 'Bearer new-token',
      'X-Preset': 'precise',
    });
    expect(f.stored.geolocation).toEqual(PRESET_GEOLOCATION.precise);
    expect(f.names()).not.toContain('setConfig');
  });

  it('never asks ready() to reset the stored config', async () => {
    const f = fakeEngine({ firstBoot: false, stored: preciseStored });
    await startSharing(f.engine, session, { kick: false });
    expect(f.calls[0]).toMatchObject({ name: 'ready', arg: { reset: false } });
  });

  it('points a stored config at the session when the token changed, keeping X-Preset and the geolocation keys', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        ...preciseStored,
        http: {
          ...preciseStored.http,
          headers: { Authorization: 'Bearer old-token', 'X-Preset': 'precise' },
        },
      },
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.http?.headers).toEqual({
      Authorization: 'Bearer new-token',
      'X-Preset': 'precise',
    });
    expect(f.stored.geolocation).toEqual(PRESET_GEOLOCATION.precise);
    const set = f.calls.find((c) => c.name === 'setConfig')?.arg as Cfg;
    expect(set.geolocation).toBeUndefined();
  });

  it('points a stored config at the session when the server address changed', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        geolocation: { ...PRESET_GEOLOCATION.powerSaving },
        http: {
          url: 'https://other.example/api/locations',
          headers: { Authorization: 'Bearer new-token', 'X-Preset': 'powerSaving' },
        },
      },
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.http).toMatchObject({ url: URL });
    expect(f.stored.http?.headers).toEqual({
      Authorization: 'Bearer new-token',
      'X-Preset': 'powerSaving',
    });
    expect(f.stored.geolocation).toEqual(PRESET_GEOLOCATION.powerSaving);
  });

  it('repairs a missing X-Preset header with Balanced when the address and token already match', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        geolocation: { ...PRESET_GEOLOCATION.balanced },
        http: { url: URL, method: 'POST', headers: { Authorization: 'Bearer new-token' } },
      },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.http?.headers).toEqual({
      Authorization: 'Bearer new-token',
      'X-Preset': 'balanced',
    });
    const set = f.calls.find((c) => c.name === 'setConfig')?.arg as Cfg;
    expect(set.geolocation).toEqual(PRESET_GEOLOCATION.balanced);
  });

  it("repairs a missing X-Preset header with preventSuspend off too, so the Balanced keys do not keep Precise's", async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        app: { ...SURVIVING_APP, preventSuspend: true },
        geolocation: { ...PRESET_GEOLOCATION.precise },
        http: { url: URL, method: 'POST', headers: { Authorization: 'Bearer new-token' } },
      },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.http?.headers).toMatchObject({ 'X-Preset': 'balanced' });
    expect(f.stored.app).toEqual({ ...SURVIVING_APP, preventSuspend: false });
  });

  it('keeps the stored preventSuspend of the parent preset while repairing the app keys', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        ...preciseStored,
        app: { stopOnTerminate: true, startOnBoot: false, preventSuspend: true },
      },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.app).toEqual({ ...SURVIVING_APP, preventSuspend: true });
    const set = f.calls.find((c) => c.name === 'setConfig')?.arg as Cfg;
    expect(set.app).toEqual(SURVIVING_APP);
  });

  it('repairs the header together with the Balanced keys when the stored keys were another preset', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        geolocation: { ...PRESET_GEOLOCATION.precise },
        http: { url: URL, method: 'POST', headers: { Authorization: 'Bearer new-token' } },
      },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.http?.headers).toMatchObject({ 'X-Preset': 'balanced' });
    expect(f.stored.geolocation).toEqual(PRESET_GEOLOCATION.balanced);
  });

  it('sends the Balanced config only when nothing is stored', async () => {
    const f = fakeEngine({ firstBoot: false, stored: {} });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.http?.headers).toEqual({
      Authorization: 'Bearer new-token',
      'X-Preset': 'balanced',
    });
    expect(f.stored.geolocation).toEqual(PRESET_GEOLOCATION.balanced);
  });

  it('starts tracking when it is off and leaves it running when it is on', async () => {
    const off = fakeEngine({ firstBoot: false, stored: preciseStored, enabled: false });
    await startSharing(off.engine, session, { kick: false });
    expect(off.names()).toContain('start');
    const on = fakeEngine({ firstBoot: false, stored: preciseStored, enabled: true });
    await startSharing(on.engine, session, { kick: false });
    expect(on.names()).not.toContain('start');
  });

  it('moves to the moving state only when asked to kick', async () => {
    const quiet = fakeEngine({ firstBoot: false, stored: preciseStored });
    await startSharing(quiet.engine, session, { kick: false });
    expect(quiet.names()).not.toContain('changePace');
    const kicked = fakeEngine({ firstBoot: false, stored: preciseStored });
    await startSharing(kicked.engine, session, { kick: true });
    expect(kicked.calls.find((c) => c.name === 'changePace')?.arg).toBe(true);
  });
});

describe('keeping the sharing alive after the OS kills the app or the phone reboots', () => {
  it('on the very first boot asks for stopOnTerminate off and startOnBoot on', async () => {
    const f = fakeEngine({ firstBoot: true });
    await startSharing(f.engine, session, { kick: true });
    expect(f.stored.app).toMatchObject(SURVIVING_APP);
  });

  it('repairs an already paired phone whose stored app keys are the defaults, with only the two app keys', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        ...preciseStored,
        app: { stopOnTerminate: true, startOnBoot: false, heartbeatInterval: -1 },
      },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    const set = f.calls.find((c) => c.name === 'setConfig')?.arg as Cfg;
    expect(set).toEqual({ app: SURVIVING_APP });
    expect(f.stored.app).toEqual({ ...SURVIVING_APP, heartbeatInterval: -1 });
  });

  it('turns the lasting notification on for a phone paired before it existed', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: { ...preciseStored, app: { stopOnTerminate: false, startOnBoot: true } },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.app).toEqual(SURVIVING_APP);
  });

  it('repairs a stored state that has no app group at all', async () => {
    const { app: _app, ...withoutApp } = preciseStored;
    const f = fakeEngine({ firstBoot: false, stored: withoutApp, enabled: true });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.app).toEqual(SURVIVING_APP);
  });

  it('repairs a half-set app group (only one of the two keys wrong)', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: { ...preciseStored, app: { stopOnTerminate: false, startOnBoot: false } },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.app).toEqual(SURVIVING_APP);
  });

  it('keeps the parent preset keys and the X-Preset header while repairing the app keys', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: { ...preciseStored, app: { stopOnTerminate: true, startOnBoot: false } },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.geolocation).toEqual(PRESET_GEOLOCATION.precise);
    expect(f.stored.http?.headers).toEqual({
      Authorization: 'Bearer new-token',
      'X-Preset': 'precise',
    });
    const set = f.calls.find((c) => c.name === 'setConfig')?.arg as Cfg;
    expect(set.geolocation).toBeUndefined();
    expect(set.http).toBeUndefined();
  });

  it('repairs the app keys in the same change as a new token, keeping X-Preset', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        ...preciseStored,
        app: { stopOnTerminate: true, startOnBoot: false },
        http: {
          ...preciseStored.http,
          headers: { Authorization: 'Bearer old-token', 'X-Preset': 'precise' },
        },
      },
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.calls.filter((c) => c.name === 'setConfig')).toHaveLength(1);
    expect(f.stored.app).toEqual(SURVIVING_APP);
    expect(f.stored.http?.headers).toEqual({
      Authorization: 'Bearer new-token',
      'X-Preset': 'precise',
    });
  });

  it('repairs the app keys together with a missing X-Preset header', async () => {
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        geolocation: { ...PRESET_GEOLOCATION.balanced },
        http: { url: URL, method: 'POST', headers: { Authorization: 'Bearer new-token' } },
      },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.app).toEqual({ ...SURVIVING_APP, preventSuspend: false });
    expect(f.stored.http?.headers).toMatchObject({ 'X-Preset': 'balanced' });
  });

  it('sends the app keys with the full config when nothing is stored', async () => {
    const f = fakeEngine({ firstBoot: false, stored: {} });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.app).toEqual(SURVIVING_APP);
  });

  it('changes nothing when the app keys already survive and the session matches', async () => {
    const f = fakeEngine({ firstBoot: false, stored: preciseStored, enabled: true });
    await startSharing(f.engine, session, { kick: false });
    expect(f.names()).toEqual(['ready']);
  });
});

describe('the diagnostic log level build flag', () => {
  const FLAG = 'EXPO_PUBLIC_WT_LOG_LEVEL';
  const saved = process.env[FLAG];
  afterEach(() => {
    if (saved === undefined) delete process.env[FLAG];
    else process.env[FLAG] = saved;
  });
  const LOGGER = { logLevel: 'Debug', logMaxDays: 3 };

  it('adds only the logger keys to an already paired phone, keeping X-Preset, headers and geolocation', async () => {
    process.env[FLAG] = 'debug';
    const f = fakeEngine({ firstBoot: false, stored: preciseStored, enabled: true });
    await startSharing(f.engine, session, { kick: false });
    const set = f.calls.find((c) => c.name === 'setConfig')?.arg as Cfg;
    expect(set).toEqual({ logger: LOGGER });
    expect(f.stored.logger).toEqual(LOGGER);
    expect(f.stored.http).toEqual(preciseStored.http);
    expect(f.stored.geolocation).toEqual(PRESET_GEOLOCATION.precise);
  });

  it('replaces a different stored level and max days', async () => {
    process.env[FLAG] = 'Debug';
    const f = fakeEngine({
      firstBoot: false,
      stored: { ...preciseStored, logger: { logLevel: 'Off', logMaxDays: 7, debug: false } },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.logger).toEqual({ ...LOGGER, debug: false });
  });

  it('changes nothing when the stored logger keys already match, in any letter case', async () => {
    process.env[FLAG] = 'debug';
    const f = fakeEngine({
      firstBoot: false,
      stored: { ...preciseStored, logger: { logLevel: 'DEBUG', logMaxDays: 3 } },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.names()).toEqual(['ready']);
  });

  it('adds the logger keys in the same change as a new token, keeping X-Preset', async () => {
    process.env[FLAG] = 'debug';
    const f = fakeEngine({
      firstBoot: false,
      stored: {
        ...preciseStored,
        http: { url: URL, headers: { Authorization: 'Bearer old', 'X-Preset': 'precise' } },
      },
      enabled: true,
    });
    await startSharing(f.engine, session, { kick: false });
    expect(f.stored.logger).toEqual(LOGGER);
    expect(f.stored.http?.headers).toEqual({
      Authorization: 'Bearer new-token',
      'X-Preset': 'precise',
    });
  });

  it('on the very first boot stores the logger keys with the full config', async () => {
    process.env[FLAG] = 'debug';
    const f = fakeEngine({ firstBoot: true });
    await startSharing(f.engine, session, { kick: true });
    expect(f.stored.logger).toEqual(LOGGER);
  });

  it('leaves a stored logger alone when the flag is unset, empty or not a level name', async () => {
    for (const value of [undefined, '', 'loud']) {
      if (value === undefined) delete process.env[FLAG];
      else process.env[FLAG] = value;
      const f = fakeEngine({
        firstBoot: false,
        stored: { ...preciseStored, logger: { logLevel: 'Off', logMaxDays: 9 } },
        enabled: true,
      });
      await startSharing(f.engine, session, { kick: false });
      expect(f.names()).toEqual(['ready']);
    }
  });
});
