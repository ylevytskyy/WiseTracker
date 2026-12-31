import { io, Socket } from 'socket.io-client';
import request from 'supertest';

import { startApp, Running, TOKEN, rec } from './helpers';

const demo = { Authorization: `Bearer ${TOKEN}` };
const bearer = (t: string) => ({ Authorization: `Bearer ${t}` });
const T0 = Date.parse('2026-12-10T12:00:00.000Z');
const once = <T>(s: Socket, ev: string) => new Promise<T>((res) => s.once(ev, res));
/** Emits with an acknowledgement callback and resolves with what the server answered. */
const ask = (s: Socket, ev: string, body: unknown) =>
  new Promise<{ ok: boolean }>((res) => s.emit(ev, body, res));
/**
 * A round trip on the socket: packets the server sent before it answered have arrived by now, so
 * after this a "got nothing" check is not a race against a slow delivery.
 */
const flush = (s: Socket) => ask(s, 'watch', null);
/** Records the events of one name. */
const record = <T>(s: Socket, ev: string) => {
  const got: T[] = [];
  s.on(ev, (m: T) => got.push(m));
  return got;
};

interface Family {
  parentId: string;
  parentToken: string;
  name: string;
  /** Children of this parent, oldest first. */
  children: { id: string; token: string }[];
  /** The journey of children[0], once it has uploaded. */
  journeyId: number;
}

describe('family scope', () => {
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

  const addChild = async (f: { parentToken: string }, name: string) => {
    const pairing = await request(s.url).post('/api/pairings').set(bearer(f.parentToken)).send();
    const claimed = await request(s.url)
      .post('/api/pairings/claim')
      .send({ code: pairing.body.code, name });
    return { id: claimed.body.childId as string, token: claimed.body.childToken as string };
  };
  const upload = (childToken: string) =>
    request(s.url).post('/api/locations').set(bearer(childToken)).send({ location: rec() });

  /** A parent with one child that has uploaded one point. */
  const makeFamily = async (name: string, childName: string): Promise<Family> => {
    const p = (await request(s.url).post('/api/parents').set(demo).send({ name })).body;
    const f: Family = { ...p, name, children: [], journeyId: 0 };
    f.children.push(await addChild(f, childName));
    expect((await upload(f.children[0].token)).status).toBe(200);
    // The demo route is the independent way to find the journey id.
    const journeys = await request(s.url)
      .get(`/api/devices/${f.children[0].id}/journeys`)
      .set(demo);
    f.journeyId = journeys.body[0].id;
    return f;
  };

  const open = (token: string) => {
    const c = io(s.url, { auth: { token }, transports: ['websocket'], reconnection: false });
    sockets.push(c);
    return c;
  };
  const connected = async (token: string) => {
    const c = open(token);
    await once(c, 'connect');
    return c;
  };

  describe('scope matrix', () => {
    /**
     * Every route that is scoped to a child. To cover a new route add ONE row:
     *   - url: the path for a given child id and journey id
     *   - childScoped: the parent must own the child or journey, else 404
     *   - demoOk: the demo token is accepted too (every other route is parent only)
     *   - as: 'child' for a route only a child token may call (default 'parent')
     * Methods other than GET set `method` and `body`.
     */
    interface Row {
      route: string;
      url: (childId: string, journeyId: number) => string;
      childScoped: boolean;
      demoOk?: boolean;
      as?: 'parent' | 'child';
      method?: 'get' | 'post' | 'delete';
      body?: object;
    }
    const rows: Row[] = [
      { route: 'GET /api/children', url: () => '/api/children', childScoped: false },
      {
        route: 'GET /api/children/:id/journeys',
        url: (c) => `/api/children/${c}/journeys`,
        childScoped: true,
      },
      {
        route: 'GET /api/journeys/:id/points',
        url: (_c, j) => `/api/journeys/${j}/points`,
        childScoped: true,
        demoOk: true,
      },
      {
        route: 'POST /api/children/:id/preset',
        url: (c) => `/api/children/${c}/preset`,
        childScoped: true,
        method: 'post',
        body: { preset: 'precise' },
      },
      {
        route: 'DELETE /api/children/:id',
        url: (c) => `/api/children/${c}`,
        childScoped: true,
        method: 'delete',
      },
      {
        route: 'POST /api/children/me/pause',
        url: () => '/api/children/me/pause',
        childScoped: false,
        as: 'child',
        method: 'post',
      },
      {
        route: 'POST /api/children/me/resume',
        url: () => '/api/children/me/resume',
        childScoped: false,
        as: 'child',
        method: 'post',
      },
    ];
    const call = (row: Row, url: string, headers: Record<string, string>) =>
      request(s.url)
        [row.method ?? 'get'](url)
        .set(headers)
        .send(row.body as object);

    let p: Family;
    let q: Family;
    beforeEach(async () => {
      p = await makeFamily('P', 'Pchild');
      q = await makeFamily('Q', 'Qchild');
    });

    const scoped = rows.filter((r) => r.childScoped);
    const parentRows = rows.filter((r) => r.as !== 'child');
    const childRows = rows.filter((r) => r.as === 'child');

    it.each(parentRows)('$route answers a parent for its own child', async (row) => {
      const res = await call(row, row.url(p.children[0].id, p.journeyId), bearer(p.parentToken));
      expect(res.status).toBeLessThan(300);
    });

    it.each(scoped)("$route answers 404 for another parent's child", async (row) => {
      const res = await call(row, row.url(q.children[0].id, q.journeyId), bearer(p.parentToken));
      expect(res.status).toBe(404);
    });

    it.each(scoped)('$route answers 404 for an unknown child or journey', async (row) => {
      const res = await call(row, row.url('no-such-child', 987654), bearer(p.parentToken));
      expect(res.status).toBe(404);
    });

    it.each(childRows)('$route answers a child token with 204', async (row) => {
      const res = await call(
        row,
        row.url(p.children[0].id, p.journeyId),
        bearer(p.children[0].token)
      );
      expect(res.status).toBe(204);
    });

    it.each(childRows)('$route answers 401 to a parent token', async (row) => {
      const res = await call(row, row.url(p.children[0].id, p.journeyId), bearer(p.parentToken));
      expect(res.status).toBe(401);
    });

    it.each(parentRows)('$route answers 401 to a child token', async (row) => {
      const res = await call(
        row,
        row.url(p.children[0].id, p.journeyId),
        bearer(p.children[0].token)
      );
      expect(res.status).toBe(401);
    });

    it.each(rows)('$route answers 401 without a token', async (row) => {
      const res = await call(row, row.url(p.children[0].id, p.journeyId), {});
      expect(res.status).toBe(401);
    });

    it.each(rows)('$route treats the demo token as the row says', async (row) => {
      const res = await call(row, row.url(p.children[0].id, p.journeyId), demo);
      if (row.demoOk) expect(res.status).toBe(200);
      else expect(res.status).toBe(401);
    });
  });

  describe('children list and journeys', () => {
    it('lists the parent own children with name, last seen, balanced preset and no change', async () => {
      const p = await makeFamily('P', 'Pchild');
      await makeFamily('Q', 'Qchild');
      const second = await addChild(p, 'Pchild2');
      const res = await request(s.url).get('/api/children').set(bearer(p.parentToken));
      expect(res.status).toBe(200);
      expect(res.body).toHaveLength(2);
      const byId = Object.fromEntries(res.body.map((c: { id: string }) => [c.id, c]));
      expect(byId[p.children[0].id]).toEqual({
        id: p.children[0].id,
        name: 'Pchild',
        lastSeenAt: expect.any(Number),
        preset: 'balanced',
        presetChange: null,
        paused: false,
      });
      expect(byId[second.id]).toMatchObject({ name: 'Pchild2', lastSeenAt: null });
    });

    it("returns a child's journeys in the journeys route shape", async () => {
      const p = await makeFamily('P', 'Pchild');
      const res = await request(s.url)
        .get(`/api/children/${p.children[0].id}/journeys`)
        .set(bearer(p.parentToken));
      expect(res.body).toEqual([
        expect.objectContaining({ id: p.journeyId, deviceId: p.children[0].id, pointCount: 1 }),
      ]);
      const points = await request(s.url)
        .get(`/api/journeys/${p.journeyId}/points`)
        .set(bearer(p.parentToken));
      expect(points.body).toHaveLength(1);
    });
  });

  describe('live channel', () => {
    it('refuses a child token at the handshake', async () => {
      const p = await makeFamily('P', 'Pchild');
      const c = open(p.children[0].token);
      const err = await once<Error>(c, 'connect_error');
      expect(err.message).toMatch(/unauthori/i);
      expect(c.connected).toBe(false);
    });

    it('accepts a parent token at the handshake', async () => {
      const p = await makeFamily('P', 'Pchild');
      const c = await connected(p.parentToken);
      expect(c.connected).toBe(true);
    });

    it('answers a watch of an own child with ok, and any other watch with not ok', async () => {
      const p = await makeFamily('P', 'Pchild');
      const q = await makeFamily('Q', 'Qchild');
      const c = await connected(p.parentToken);
      expect(await ask(c, 'watch', { deviceId: p.children[0].id })).toEqual({ ok: true });
      expect(await ask(c, 'watch', { deviceId: q.children[0].id })).toEqual({ ok: false });
      expect(await ask(c, 'watch', 'junk')).toEqual({ ok: false });
      expect(await ask(c, 'watch', { deviceId: 42 })).toEqual({ ok: false });
    });

    it('gives a watching parent the locations of its own child', async () => {
      const p = await makeFamily('P', 'Pchild');
      const c = await connected(p.parentToken);
      await ask(c, 'watch', { deviceId: p.children[0].id });
      const location = once<{ deviceId: string }>(c, 'location');
      await upload(p.children[0].token);
      expect((await location).deviceId).toBe(p.children[0].id);
    });

    it("gives a parent nothing of another parent's child, while that parent still gets it", async () => {
      const p = await makeFamily('P', 'Pchild');
      const q = await makeFamily('Q', 'Qchild');
      const cp = await connected(p.parentToken);
      const cq = await connected(q.parentToken);
      const gotP = record(cp, 'location');
      await ask(cp, 'watch', { deviceId: q.children[0].id });
      await ask(cq, 'watch', { deviceId: q.children[0].id });
      const control = once(cq, 'location'); // Q watches its own child: this one must arrive
      await upload(q.children[0].token);
      await control;
      await flush(cp);
      expect(gotP).toHaveLength(0);
    });

    it('moves a parent watch from one own child to the next', async () => {
      const p = await makeFamily('P', 'Pchild');
      const second = await addChild(p, 'Pchild2');
      const c = await connected(p.parentToken);
      const got = record<{ deviceId: string }>(c, 'location');
      await ask(c, 'watch', { deviceId: p.children[0].id });
      await ask(c, 'watch', { deviceId: second.id });
      await upload(p.children[0].token);
      const control = once(c, 'location'); // the second child is the watched one now
      await upload(second.token);
      await control;
      await flush(c);
      expect(got.map((g) => g.deviceId)).toEqual([second.id]);
    });

    it("keeps the previous watch when the parent asks for another parent's child", async () => {
      const p = await makeFamily('P', 'Pchild');
      const q = await makeFamily('Q', 'Qchild');
      const c = await connected(p.parentToken);
      const got = record<{ deviceId: string }>(c, 'location');
      await ask(c, 'watch', { deviceId: p.children[0].id });
      await ask(c, 'watch', { deviceId: q.children[0].id });
      await ask(c, 'watch', 'junk');
      await ask(c, 'watch', { deviceId: 42 });
      await upload(q.children[0].token);
      const control = once(c, 'location'); // the kept watch: this one must arrive
      await upload(p.children[0].token);
      await control;
      await flush(c);
      expect(got.map((g) => g.deviceId)).toEqual([p.children[0].id]);
    });

    it('ignores a watch from a demo socket', async () => {
      const p = await makeFamily('P', 'Pchild');
      const watcher = await connected(TOKEN);
      const subscriber = await connected(TOKEN);
      const got = record(watcher, 'location');
      expect(await ask(watcher, 'watch', { deviceId: p.children[0].id })).toEqual({ ok: false });
      await ask(subscriber, 'subscribe', { deviceId: p.children[0].id });
      const control = once(subscriber, 'location'); // a demo subscribe does work
      await upload(p.children[0].token);
      await control;
      await flush(watcher);
      expect(got).toHaveLength(0);
    });

    it('joins nothing when a parent subscribes', async () => {
      const p = await makeFamily('P', 'Pchild');
      const subscriber = await connected(p.parentToken);
      const watcher = await connected(p.parentToken);
      const got = record(subscriber, 'location');
      expect(await ask(subscriber, 'subscribe', { deviceId: p.children[0].id })).toEqual({
        ok: false,
      });
      await ask(watcher, 'watch', { deviceId: p.children[0].id });
      const control = once(watcher, 'location'); // a parent watch does work
      await upload(p.children[0].token);
      await control;
      await flush(subscriber);
      expect(got).toHaveLength(0);
    });

    it('sends devices to a demo socket and never to a parent socket', async () => {
      const p = await makeFamily('P', 'Pchild');
      const cp = await connected(p.parentToken);
      const cd = await connected(TOKEN);
      const gotP = record(cp, 'devices');
      const gotD = once<{ id: string }[]>(cd, 'devices');
      const fresh = await addChild(p, 'Pchild2');
      await upload(fresh.token);
      expect((await gotD).map((d) => d.id)).toContain(fresh.id);
      await flush(cp);
      expect(gotP).toHaveLength(0);
    });
  });
});
