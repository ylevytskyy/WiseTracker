import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { io, Socket } from 'socket.io-client';
import request from 'supertest';

import { startApp, Running, TOKEN, rec } from './helpers';

const demo = { Authorization: `Bearer ${TOKEN}` };
const bearer = (t: string) => ({ Authorization: `Bearer ${t}` });
const T0 = Date.parse('2026-12-10T12:00:00.000Z');
const once = <T>(s: Socket, ev: string) => new Promise<T>((res) => s.once(ev, res));
const ask = (s: Socket, ev: string, body: unknown) =>
  new Promise<{ ok: boolean }>((res) => s.emit(ev, body, res));
/** A round trip: whatever the server sent this socket before answering has arrived. */
const flush = (s: Socket) => ask(s, 'watch', null);
const record = <T>(s: Socket, ev: string) => {
  const got: T[] = [];
  s.on(ev, (m: T) => got.push(m));
  return got;
};
/** Waits until n events of one name were recorded by record(). */
const until = async (got: unknown[], n: number) => {
  while (got.length < n) await new Promise((r) => setTimeout(r, 5));
};

describe('pause, resume and unpair', () => {
  let s: Running;
  let clock: number;
  const sockets: Socket[] = [];
  beforeEach(async () => {
    clock = T0;
    s = await startApp({ publicUrl: 'https://family.example.test', now: () => clock });
  });
  afterEach(async () => {
    sockets.splice(0).forEach((c) => c.close());
    await s.close();
  });

  const makeParent = async (name: string) =>
    (await request(s.url).post('/api/parents').set(demo).send({ name })).body.parentToken as string;
  const addChild = async (parentToken: string, name = 'Kid') => {
    const pairing = await request(s.url).post('/api/pairings').set(bearer(parentToken)).send();
    const claimed = await request(s.url)
      .post('/api/pairings/claim')
      .send({ code: pairing.body.code, name });
    return { id: claimed.body.childId as string, token: claimed.body.childToken as string };
  };
  const upload = (childToken: string) =>
    request(s.url).post('/api/locations').set(bearer(childToken)).send({ location: rec() });
  const connected = async (token: string) => {
    const c = io(s.url, { auth: { token }, transports: ['websocket'], reconnection: false });
    sockets.push(c);
    await once(c, 'connect');
    return c;
  };
  const watching = async (token: string, id: string) => {
    const c = await connected(token);
    await ask(c, 'watch', { deviceId: id });
    return c;
  };
  const children = async (parentToken: string) =>
    (await request(s.url).get('/api/children').set(bearer(parentToken))).body as {
      id: string;
      paused: boolean;
    }[];
  const pause = (childToken: string, what: 'pause' | 'resume' = 'pause') =>
    request(s.url).post(`/api/children/me/${what}`).set(bearer(childToken)).send();

  describe('pause and resume', () => {
    it('answers 204 and shows paused in the children list, then not paused after resume', async () => {
      const parentToken = await makeParent('P');
      const kid = await addChild(parentToken);
      expect((await children(parentToken))[0].paused).toBe(false);
      expect((await pause(kid.token)).status).toBe(204);
      expect((await children(parentToken))[0].paused).toBe(true);
      expect((await pause(kid.token, 'resume')).status).toBe(204);
      expect((await children(parentToken))[0].paused).toBe(false);
    });

    it('keeps the pause state of each child apart', async () => {
      const parentToken = await makeParent('P');
      const a = await addChild(parentToken, 'A');
      const b = await addChild(parentToken, 'B');
      await pause(a.token);
      const list = await children(parentToken);
      expect(Object.fromEntries(list.map((c) => [c.id, c.paused]))).toEqual({
        [a.id]: true,
        [b.id]: false,
      });
    });

    it('survives a restart of the server', async () => {
      const dataDir = mkdtempSync(join(tmpdir(), 'wt-pause-'));
      let run = await startApp({ dataDir, now: () => clock });
      try {
        const parentToken = (
          await request(run.url).post('/api/parents').set(demo).send({ name: 'P' })
        ).body.parentToken;
        const pairing = await request(run.url).post('/api/pairings').set(bearer(parentToken));
        const claimed = await request(run.url)
          .post('/api/pairings/claim')
          .send({ code: pairing.body.code, name: 'Kid' });
        await request(run.url).post('/api/children/me/pause').set(bearer(claimed.body.childToken));
        await run.close();
        run = await startApp({ dataDir, now: () => clock });
        const list = await request(run.url).get('/api/children').set(bearer(parentToken));
        expect(list.body[0].paused).toBe(true);
      } finally {
        await run.close();
        rmSync(dataDir, { recursive: true, force: true });
      }
    });

    it('tells a watching parent pause true then false, with the time, and nobody else', async () => {
      const parentToken = await makeParent('P');
      const kid = await addChild(parentToken);
      const other = await makeParent('Q');
      const otherKid = await addChild(other);
      const watcher = await watching(parentToken, kid.id);
      const stranger = await watching(other, otherKid.id);
      const got = record<object>(watcher, 'pause');
      const strangerGot = record(stranger, 'pause');
      clock = T0 + 1000;
      await pause(kid.token);
      clock = T0 + 2000;
      await pause(kid.token, 'resume');
      await until(got, 2);
      await flush(stranger);
      expect(got).toEqual([
        { deviceId: kid.id, paused: true, at: T0 + 1000 },
        { deviceId: kid.id, paused: false, at: T0 + 2000 },
      ]);
      expect(strangerGot).toHaveLength(0);
    });

    it('treats a repeated pause or resume as a no-op: no new event, the first time kept', async () => {
      const parentToken = await makeParent('P');
      const kid = await addChild(parentToken);
      const watcher = await watching(parentToken, kid.id);
      const got = record<object>(watcher, 'pause');
      clock = T0 + 1000;
      expect((await pause(kid.token)).status).toBe(204);
      clock = T0 + 2000;
      expect((await pause(kid.token)).status).toBe(204);
      clock = T0 + 3000;
      await pause(kid.token, 'resume');
      clock = T0 + 4000;
      expect((await pause(kid.token, 'resume')).status).toBe(204);
      await until(got, 2);
      await flush(watcher);
      expect(got).toEqual([
        { deviceId: kid.id, paused: true, at: T0 + 1000 },
        { deviceId: kid.id, paused: false, at: T0 + 3000 },
      ]);
    });
  });

  describe('unpair', () => {
    let parentToken: string;
    let kid: { id: string; token: string };
    let journeyId: number;
    const unpair = (token = parentToken, id = kid.id) =>
      request(s.url).delete(`/api/children/${id}`).set(bearer(token));

    beforeEach(async () => {
      parentToken = await makeParent('P');
      kid = await addChild(parentToken);
      await upload(kid.token);
      journeyId = (await request(s.url).get(`/api/devices/${kid.id}/journeys`).set(demo)).body[0]
        .id;
    });

    it('answers 204 and the child leaves the list; a second unpair answers 404', async () => {
      const second = await addChild(parentToken, 'Second');
      expect((await unpair()).status).toBe(204);
      expect((await children(parentToken)).map((c) => c.id)).toEqual([second.id]);
      expect((await unpair()).status).toBe(404);
    });

    it('revokes the child token: the next upload and the pause both answer 401', async () => {
      expect((await upload(kid.token)).status).toBe(200);
      await unpair();
      expect((await upload(kid.token)).status).toBe(401);
      expect((await pause(kid.token)).status).toBe(401);
    });

    it('answers an upload with the revoked child token 401 and the stop and destroyLocations commands', async () => {
      await unpair();
      const res = await upload(kid.token);
      expect(res.status).toBe(401);
      expect(res.body).toEqual({ background_geolocation: [['stop'], ['destroyLocations']] });
    });

    it('answers the revoked child token the same after a server restart', async () => {
      await unpair();
      const again = await startApp({ dataDir: s.dataDir, now: () => clock });
      try {
        const res = await request(again.url)
          .post('/api/locations')
          .set(bearer(kid.token))
          .send({ location: rec() });
        expect(res.status).toBe(401);
        expect(res.body).toEqual({ background_geolocation: [['stop'], ['destroyLocations']] });
      } finally {
        await again.close();
      }
    });

    it('answers an upload with a never-issued token the plain 401 without commands', async () => {
      await unpair();
      const res = await upload('y'.repeat(43));
      expect(res.status).toBe(401);
      expect(res.body).toEqual({ statusCode: 401, message: 'Unauthorized' });
    });

    it('keeps a still-paired child uploading after a sibling was unpaired', async () => {
      const sibling = await addChild(parentToken, 'Sibling');
      await unpair();
      const res = await upload(sibling.token);
      expect(res.status).toBe(200);
      expect(res.body.background_geolocation).toBeUndefined();
    });

    it('keeps the points readable with the demo token', async () => {
      await unpair();
      const journeys = await request(s.url).get(`/api/devices/${kid.id}/journeys`).set(demo);
      expect(journeys.body).toHaveLength(1);
      const points = await request(s.url).get(`/api/journeys/${journeyId}/points`).set(demo);
      expect(points.status).toBe(200);
      expect(points.body).toHaveLength(1);
    });

    it('answers the former parent 404 on the journeys and points of the child', async () => {
      expect(
        (await request(s.url).get(`/api/journeys/${journeyId}/points`).set(bearer(parentToken)))
          .status
      ).toBe(200);
      await unpair();
      const journeys = await request(s.url)
        .get(`/api/children/${kid.id}/journeys`)
        .set(bearer(parentToken));
      const points = await request(s.url)
        .get(`/api/journeys/${journeyId}/points`)
        .set(bearer(parentToken));
      expect(journeys.status).toBe(404);
      expect(points.status).toBe(404);
    });

    it('deletes every family row of the child (preset change, pause), and only its own', async () => {
      const other = await makeParent('Q');
      const otherKid = await addChild(other);
      for (const k of [kid, otherKid]) {
        await request(s.url)
          .post(`/api/children/${k.id}/preset`)
          .set(bearer(k === kid ? parentToken : other))
          .send({ preset: 'precise' });
        await pause(k.token);
      }
      const db = new DatabaseSync(join(s.dataDir, 'locations.sqlite'), { readOnly: true });
      const count = (table: string, id: string) =>
        (
          db.prepare(`SELECT COUNT(*) AS n FROM ${table} WHERE child_id = ?`).get(id) as {
            n: number;
          }
        ).n;
      try {
        expect([count('child_presets', kid.id), count('child_pause', kid.id)]).toEqual([1, 1]);
        await unpair();
        expect([count('child_presets', kid.id), count('child_pause', kid.id)]).toEqual([0, 0]);
        expect([count('child_presets', otherKid.id), count('child_pause', otherKid.id)]).toEqual([
          1, 1,
        ]);
      } finally {
        db.close();
      }
    });

    it('leaves another parent and its child alone, and refuses to unpair a stranger child', async () => {
      const other = await makeParent('Q');
      const otherKid = await addChild(other);
      expect((await unpair(other, kid.id)).status).toBe(404);
      expect((await upload(kid.token)).status).toBe(200);
      await unpair();
      expect((await upload(otherKid.token)).status).toBe(200);
      expect((await children(other)).map((c) => c.id)).toEqual([otherKid.id]);
    });

    it('tells the room unpaired, and then the room is empty', async () => {
      const watcher = await watching(parentToken, kid.id);
      const subscriber = await connected(TOKEN);
      await ask(subscriber, 'subscribe', { deviceId: kid.id });
      const unpaired = once<unknown>(watcher, 'unpaired');
      const unpairedDemo = once<unknown>(subscriber, 'unpaired');
      const afterW = record(watcher, 'location');
      const afterS = record(subscriber, 'location');
      await unpair();
      expect(await unpaired).toEqual({ deviceId: kid.id });
      expect(await unpairedDemo).toEqual({ deviceId: kid.id });

      // A demo upload to that device id still stores, and a fresh demo subscribe still hears it
      // (the control); the evicted sockets hear nothing.
      const control = await connected(TOKEN);
      expect(await ask(control, 'subscribe', { deviceId: kid.id })).toEqual({ ok: true });
      const heard = once(control, 'location');
      const res = await request(s.url)
        .post('/api/locations')
        .set(demo)
        .set('X-Device-Id', kid.id)
        .send({ location: rec() });
      expect(res.status).toBe(200);
      await heard;
      await flush(watcher);
      await flush(subscriber);
      expect(afterW).toHaveLength(0);
      expect(afterS).toHaveLength(0);
    });

    it('does not let the former parent watch the child again', async () => {
      await unpair();
      const c = await connected(parentToken);
      expect(await ask(c, 'watch', { deviceId: kid.id })).toEqual({ ok: false });
    });

    it('sends unpaired only to the room of that child', async () => {
      const other = await makeParent('Q');
      const otherKid = await addChild(other);
      const watcher = await watching(parentToken, kid.id);
      const stranger = await watching(other, otherKid.id);
      const got = record(stranger, 'unpaired');
      const mine = once(watcher, 'unpaired');
      await unpair();
      await mine;
      await flush(stranger);
      expect(got).toHaveLength(0);
    });
  });
});
