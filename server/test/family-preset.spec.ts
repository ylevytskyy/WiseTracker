import { io, Socket } from 'socket.io-client';
import request from 'supertest';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { runInNewContext } from 'node:vm';
import ts from 'typescript';

import { PRESET_APP, PRESET_GEOLOCATION, PRESET_NAMES } from '../src/presets';
import { startApp, Running, TOKEN, rec } from './helpers';

// precisionConfig() of example/src/demoConfig.ts, written out once more so a typo in presets.ts
// cannot hide behind the equality test below.
const PRECISE = {
  desiredAccuracy: -2,
  distanceFilter: 5,
  disableElasticity: true,
  locationUpdateInterval: 1000,
  fastestLocationUpdateInterval: 1000,
};
const POWER_SAVING = {
  desiredAccuracy: 100,
  distanceFilter: 50,
  disableElasticity: false,
  locationUpdateInterval: 1000,
  fastestLocationUpdateInterval: -1,
};

// The app group of each command. Only preventSuspend: the engine derives the heartbeat from it on iOS (60 s) and
// leaves it off on Android, so sending an explicit heartbeatInterval would switch on Android's 60 s heartbeat alarm.
const APP = {
  precise: { preventSuspend: true },
  balanced: { preventSuspend: false },
  powerSaving: { preventSuspend: false },
};

const demo = { Authorization: `Bearer ${TOKEN}` };
const bearer = (t: string) => ({ Authorization: `Bearer ${t}` });
const T0 = Date.parse('2026-12-10T12:00:00.000Z');
const once = <T>(s: Socket, ev: string) => new Promise<T>((res) => s.once(ev, res));

interface PresetEvent {
  deviceId: string;
  preset: string;
  presetChange: Record<string, unknown>;
}
/** Collects the events of one name; next(n) resolves once n have arrived (in order). */
const collect = <T>(s: Socket, ev: string) => {
  const all: T[] = [];
  const waiting: (() => void)[] = [];
  s.on(ev, (m: T) => {
    all.push(m);
    waiting.splice(0).forEach((w) => w());
  });
  return {
    all,
    async next(n: number): Promise<T[]> {
      while (all.length < n) await new Promise<void>((r) => waiting.push(r));
      return all.slice(0, n);
    },
  };
};
/** A round trip on the socket: packets the server sent before it was answered have arrived. */
const flush = (s: Socket) => new Promise<unknown>((res) => s.emit('watch', null, res));

/**
 * precisionConfig() of the example app, from its own source. Importing the file would pull the
 * engine's React Native types into this package's type check (it breaks process.env), so the file is
 * transpiled here; it only has type imports, so it runs without the engine.
 */
function examplePrecisionConfig(mode: string): { geolocation: Record<string, unknown> } {
  const source = readFileSync(join(__dirname, '../../example/src/demoConfig.ts'), 'utf8');
  const js = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText;
  const sandbox = { exports: {} as Record<string, unknown>, require: () => ({}) };
  runInNewContext(js, sandbox);
  return (
    sandbox.exports.precisionConfig as (m: string) => { geolocation: Record<string, unknown> }
  )(mode);
}

describe('presets module', () => {
  it('has the five geolocation keys of every preset, equal to the example app', () => {
    expect([...PRESET_NAMES].sort()).toEqual(['balanced', 'powerSaving', 'precise']);
    for (const name of PRESET_NAMES) {
      const keys = Object.keys(PRESET_GEOLOCATION[name]).sort();
      expect(keys).toEqual([
        'desiredAccuracy',
        'disableElasticity',
        'distanceFilter',
        'fastestLocationUpdateInterval',
        'locationUpdateInterval',
      ]);
      expect(PRESET_GEOLOCATION[name]).toEqual(examplePrecisionConfig(name).geolocation);
    }
  });

  it('sets preventSuspend on Precise only, and no heartbeatInterval key for any preset', () => {
    for (const name of PRESET_NAMES) expect(PRESET_APP[name]).toEqual(APP[name]);
  });
});

describe('preset change', () => {
  let s: Running;
  let clock: number;
  let parentToken: string;
  let childId: string;
  let childToken: string;
  const sockets: Socket[] = [];

  beforeEach(async () => {
    clock = T0;
    s = await startApp({ publicUrl: 'https://family.example.test', now: () => clock });
    const p = (await request(s.url).post('/api/parents').set(demo).send({ name: 'P' })).body;
    parentToken = p.parentToken;
    const pairing = await request(s.url).post('/api/pairings').set(bearer(parentToken)).send();
    const claimed = await request(s.url)
      .post('/api/pairings/claim')
      .send({ code: pairing.body.code, name: 'Kid' });
    childId = claimed.body.childId;
    childToken = claimed.body.childToken;
  });
  afterEach(async () => {
    sockets.splice(0).forEach((c) => c.close());
    await s.close();
  });

  const queue = (preset: unknown, token = parentToken, id = childId) =>
    request(s.url).post(`/api/children/${id}/preset`).set(bearer(token)).send({ preset });
  const upload = (xPreset?: string, body: object = { location: rec() }) => {
    const r = request(s.url).post('/api/locations').set(bearer(childToken));
    if (xPreset !== undefined) r.set('X-Preset', xPreset);
    return r.send(body);
  };
  /** A parent socket that watches the child; resolves once the server has answered the watch. */
  const watching = async (token: string, id: string) => {
    const c: Socket = io(s.url, {
      auth: { token },
      transports: ['websocket'],
      reconnection: false,
    });
    sockets.push(c);
    await once(c, 'connect');
    await new Promise((res) => c.emit('watch', { deviceId: id }, res));
    return c;
  };
  const child = async () =>
    (await request(s.url).get('/api/children').set(bearer(parentToken))).body[0];

  describe('queueing', () => {
    it('answers 202 with a pending change and shows it in the children list', async () => {
      clock = T0 + 5;
      const res = await queue('precise');
      expect(res.status).toBe(202);
      const expected = {
        preset: 'precise',
        state: 'pending',
        queuedAt: T0 + 5,
        deliveredAt: null,
        appliedAt: null,
      };
      expect(res.body).toEqual({ presetChange: expected });
      expect(await child()).toMatchObject({ preset: 'balanced', presetChange: expected });
    });

    it.each([undefined, null, 'turbo', '', 'Precise', 42, ['precise'], { a: 1 }, '__proto__'])(
      'answers 400 for the preset %j and changes nothing',
      async (preset) => {
        const res = await queue(preset);
        expect(res.status).toBe(400);
        expect(await child()).toMatchObject({ presetChange: null });
        expect((await upload()).body).not.toHaveProperty('background_geolocation');
      }
    );

    it('answers 400 for a body that is not an object', async () => {
      const res = await request(s.url)
        .post(`/api/children/${childId}/preset`)
        .set(bearer(parentToken))
        .set('Content-Type', 'application/json')
        .send('[]');
      expect(res.status).toBe(400);
    });
  });

  describe('delivery', () => {
    it('sends the command with the five keys and the whole header map, and marks Delivered', async () => {
      await queue('precise');
      clock = T0 + 1000;
      const res = await upload();
      expect(res.status).toBe(200);
      expect(res.body).toEqual({
        stored: 1,
        duplicates: 0,
        background_geolocation: [
          [
            'setConfig',
            {
              geolocation: PRECISE,
              app: APP.precise,
              http: {
                headers: { Authorization: `Bearer ${childToken}`, 'X-Preset': 'precise' },
              },
            },
          ],
        ],
      });
      expect((await child()).presetChange).toEqual({
        preset: 'precise',
        state: 'delivered',
        queuedAt: T0,
        deliveredAt: T0 + 1000,
        appliedAt: null,
      });
    });

    it('sends the command on every later 200 response until Applied, keeping the first deliveredAt', async () => {
      await queue('precise');
      clock = T0 + 1000;
      const first = await upload();
      clock = T0 + 9000;
      const second = await upload('balanced'); // the engine still runs the old preset
      const third = await upload(); // no X-Preset at all
      expect(second.body.background_geolocation).toEqual(first.body.background_geolocation);
      expect(third.body.background_geolocation).toEqual(first.body.background_geolocation);
      expect((await child()).presetChange).toMatchObject({
        state: 'delivered',
        deliveredAt: T0 + 1000,
        appliedAt: null,
      });
    });

    it('sends the command when the upload only holds duplicates', async () => {
      await queue('precise');
      const same = { location: rec() };
      await upload('balanced', same);
      const again = await upload('balanced', same);
      expect(again.body).toMatchObject({ stored: 0, duplicates: 1 });
      expect(again.body.background_geolocation).toHaveLength(1);
    });

    it('sends nothing to the demo token, and the demo upload changes nothing', async () => {
      await queue('precise');
      const res = await request(s.url)
        .post('/api/locations')
        .set(demo)
        .set('X-Device-Id', childId)
        .set('X-Preset', 'precise')
        .send({ location: rec() });
      expect(res.body).toEqual({ stored: 1, duplicates: 0 });
      // The point went to the child's device id, yet the change neither delivered nor applied.
      expect(
        (await request(s.url).get(`/api/devices/${childId}/journeys`).set(demo)).body
      ).toHaveLength(1);
      expect((await child()).presetChange).toMatchObject({
        state: 'pending',
        deliveredAt: null,
        appliedAt: null,
      });
    });

    it('sends nothing while no change was queued', async () => {
      expect((await upload('precise')).body).toEqual({ stored: 1, duplicates: 0 });
      expect(await child()).toMatchObject({ preset: 'balanced', presetChange: null });
    });
  });

  describe('applying', () => {
    it('marks Applied on the matching X-Preset, updates the preset and sends no command', async () => {
      await queue('precise');
      await upload();
      clock = T0 + 20_000;
      const res = await upload('precise');
      expect(res.status).toBe(200);
      expect(res.body).toEqual({ stored: 1, duplicates: 0 });
      expect(await child()).toMatchObject({
        preset: 'precise',
        presetChange: {
          preset: 'precise',
          state: 'applied',
          queuedAt: T0,
          deliveredAt: expect.any(Number),
          appliedAt: T0 + 20_000,
        },
      });
      expect((await upload('precise')).body).toEqual({ stored: 1, duplicates: 0 });
      expect((await upload()).body).not.toHaveProperty('background_geolocation');
    });

    it('leaves the change Delivered on a non-matching X-Preset', async () => {
      await queue('precise');
      await upload();
      const res = await upload('powerSaving');
      expect(res.body).toHaveProperty('background_geolocation');
      expect(await child()).toMatchObject({
        preset: 'balanced',
        presetChange: { state: 'delivered', appliedAt: null },
      });
    });

    it('does not apply on an invalid X-Preset value', async () => {
      await queue('precise');
      await upload();
      await upload('PRECISE');
      await upload('precise, precise');
      expect((await child()).presetChange).toMatchObject({ state: 'delivered' });
    });

    it('ignores a matching X-Preset when no change is queued or the last one is Applied', async () => {
      await queue('precise');
      await upload('precise');
      expect(await child()).toMatchObject({ preset: 'precise' });
      await upload('powerSaving');
      expect(await child()).toMatchObject({
        preset: 'precise',
        presetChange: { preset: 'precise', state: 'applied' },
      });
    });

    it('tells a watching parent every state of the change, Pending then Delivered then Applied', async () => {
      const c = await watching(parentToken, childId);
      const events = collect<PresetEvent>(c, 'preset');
      await queue('precise');
      clock = T0 + 1000;
      await upload();
      await upload('balanced'); // a resend is not a new state: no event
      clock = T0 + 7000;
      await upload('precise');
      const got = await events.next(3);
      expect(got).toEqual([
        {
          deviceId: childId,
          preset: 'balanced',
          presetChange: {
            preset: 'precise',
            state: 'pending',
            queuedAt: T0,
            deliveredAt: null,
            appliedAt: null,
          },
        },
        {
          deviceId: childId,
          preset: 'balanced',
          presetChange: {
            preset: 'precise',
            state: 'delivered',
            queuedAt: T0,
            deliveredAt: T0 + 1000,
            appliedAt: null,
          },
        },
        {
          deviceId: childId,
          preset: 'precise',
          presetChange: {
            preset: 'precise',
            state: 'applied',
            queuedAt: T0,
            deliveredAt: T0 + 1000,
            appliedAt: T0 + 7000,
          },
        },
      ]);
      await flush(c);
      expect(events.all).toHaveLength(3);
    });

    it('tells a watching parent a replacing change as a new Pending one', async () => {
      const c = await watching(parentToken, childId);
      const events = collect<PresetEvent>(c, 'preset');
      await queue('precise');
      await upload();
      clock = T0 + 50;
      await queue('powerSaving');
      const got = await events.next(3);
      expect(got[2]).toMatchObject({
        preset: 'balanced',
        presetChange: { preset: 'powerSaving', state: 'pending', queuedAt: T0 + 50 },
      });
    });

    it('sends no preset event to a parent that does not watch the child', async () => {
      const other = await request(s.url).post('/api/parents').set(demo).send({ name: 'Q' });
      const c = await watching(other.body.parentToken, 'no-such-child'); // the watch is refused
      const events = collect<PresetEvent>(c, 'preset');
      await queue('precise');
      await upload();
      await flush(c);
      expect(events.all).toHaveLength(0);
    });
  });

  describe('rejected uploads', () => {
    it('a 400 upload neither delivers nor applies', async () => {
      await queue('precise');
      const bad = await upload('precise', { location: { uuid: 'x', timestamp: 'nope' } });
      expect(bad.status).toBe(400);
      expect(JSON.stringify(bad.body)).not.toContain('setConfig');
      expect((await child()).presetChange).toMatchObject({
        state: 'pending',
        deliveredAt: null,
        appliedAt: null,
      });
      const empty = await upload('precise', {});
      expect(empty.status).toBe(400);
      expect((await child()).presetChange).toMatchObject({ state: 'pending' });
    });

    it('a 400 upload leaves a Delivered change Delivered', async () => {
      await queue('precise');
      await upload();
      const bad = await upload('precise', { location: [] });
      expect(bad.status).toBe(400);
      expect((await child()).presetChange).toMatchObject({ state: 'delivered', appliedAt: null });
      expect((await upload()).body).toHaveProperty('background_geolocation');
    });
  });

  describe('replacing', () => {
    it('sends only the newer change when it replaces a pending one', async () => {
      await queue('precise');
      clock = T0 + 10;
      await queue('powerSaving');
      const res = await upload();
      expect(res.body.background_geolocation).toHaveLength(1);
      expect(res.body.background_geolocation[0][1]).toMatchObject({
        geolocation: POWER_SAVING,
        app: APP.powerSaving,
        http: { headers: { 'X-Preset': 'powerSaving' } },
      });
      expect((await child()).presetChange).toMatchObject({
        preset: 'powerSaving',
        queuedAt: T0 + 10,
      });
    });

    it('starts again at Pending when it replaces a Delivered one, and the old preset no longer applies', async () => {
      await queue('precise');
      await upload();
      clock = T0 + 50;
      const replaced = await queue('powerSaving');
      expect((await child()).presetChange).toEqual({
        preset: 'powerSaving',
        state: 'pending',
        queuedAt: T0 + 50,
        deliveredAt: null,
        appliedAt: null,
      });
      expect(replaced.body.presetChange).toEqual({
        preset: 'powerSaving',
        state: 'pending',
        queuedAt: T0 + 50,
        deliveredAt: null,
        appliedAt: null,
      });
      const res = await upload('precise'); // the old change took effect, but it is not the wanted one
      expect(res.body.background_geolocation[0][1].http.headers['X-Preset']).toBe('powerSaving');
      expect(await child()).toMatchObject({
        preset: 'balanced',
        presetChange: { preset: 'powerSaving', state: 'delivered' },
      });
    });

    it('queues a new change after one was Applied', async () => {
      await queue('precise');
      await upload('precise');
      await queue('balanced');
      const res = await upload('precise');
      expect(res.body.background_geolocation[0][1].geolocation).toEqual(
        PRESET_GEOLOCATION.balanced
      );
      // Balanced has to undo what Precise set: setConfig merges the app group.
      expect(res.body.background_geolocation[0][1].app).toEqual(APP.balanced);
      await upload('balanced');
      expect(await child()).toMatchObject({
        preset: 'balanced',
        presetChange: { preset: 'balanced', state: 'applied' },
      });
    });
  });
});
