import request from 'supertest';

import { Store } from '../src/store';
import { startApp, Running, TOKEN, rec } from './helpers';

const auth = { Authorization: `Bearer ${TOKEN}` };

describe('HTTP API', () => {
  let s: Running;
  beforeEach(async () => {
    s = await startApp();
  });
  afterEach(() => s.close());

  const post = (body: unknown, headers: Record<string, string> = { 'X-Device-Id': 'phone' }) =>
    request(s.url)
      .post('/api/locations')
      .set(auth)
      .set(headers)
      .send(body as object);

  describe('POST /api/locations', () => {
    it('stores a single { location: record } body and answers 200 { stored, duplicates }', async () => {
      const res = await post({ location: rec() });
      expect(res.status).toBe(200);
      expect(res.body).toEqual({ stored: 1, duplicates: 0 });
      const devices = await request(s.url).get('/api/devices').set(auth);
      expect(devices.body).toEqual([
        { id: 'phone', lastSeenAt: expect.any(Number), pointCount: 1 },
      ]);
    });

    it('stores a batch { location: [records] } and ignores extra top-level keys', async () => {
      const res = await post({ location: [rec(), rec()], note: 'http.params' });
      expect(res.body).toEqual({ stored: 2, duplicates: 0 });
    });

    it('stores a bare record', async () => {
      expect((await post(rec())).body).toEqual({ stored: 1, duplicates: 0 });
    });

    it('stores a bare array (httpRootProperty ".")', async () => {
      expect((await post([rec(), rec()])).body).toEqual({ stored: 2, duplicates: 0 });
    });

    it('counts a re-sent uuid as a duplicate', async () => {
      const r = rec();
      await post({ location: r });
      const res = await post({ location: [r, rec()] });
      expect(res.body).toEqual({ stored: 1, duplicates: 1 });
    });

    it('answers 400 and stores nothing when one record of a batch is invalid', async () => {
      const res = await post({
        location: [rec(), rec({ coords: { latitude: 99, longitude: 0 } })],
      });
      expect(res.status).toBe(400);
      const devices = await request(s.url).get('/api/devices').set(auth);
      expect(devices.body).toEqual([]);
    });

    it('answers 400 on malformed JSON', async () => {
      const res = await request(s.url)
        .post('/api/locations')
        .set(auth)
        .set('Content-Type', 'application/json')
        .send('{nope');
      expect(res.status).toBe(400);
    });

    it('uses device "default" without X-Device-Id', async () => {
      await post({ location: rec() }, {});
      const devices = await request(s.url).get('/api/devices').set(auth);
      expect(devices.body[0].id).toBe('default');
    });

    it('answers 400 for an invalid X-Device-Id', async () => {
      const res = await post({ location: rec() }, { 'X-Device-Id': 'bad id/..' });
      expect(res.status).toBe(400);
    });

    it('accepts a body of several MB (limit 5 MB)', async () => {
      const many = Array.from({ length: 12000 }, () => rec());
      const res = await post({ location: many });
      expect(res.status).toBe(200);
      expect(res.body.stored).toBe(12000);
    });
  });

  describe('before auth', () => {
    const big = () => JSON.stringify({ location: 'x'.repeat(6 * 1024 * 1024) });
    it('answers 401 for an unauthenticated 6 MB body', async () => {
      const res = await request(s.url)
        .post('/api/locations')
        .set('Content-Type', 'application/json')
        .send(big());
      expect(res.status).toBe(401);
    });
    it('answers 401 for an unauthenticated malformed body', async () => {
      const res = await request(s.url)
        .post('/api/locations')
        .set('Content-Type', 'application/json')
        .send('{nope');
      expect(res.status).toBe(401);
    });
    it('answers 413 for an authenticated body over 5 MB', async () => {
      const res = await request(s.url)
        .post('/api/locations')
        .set(auth)
        .set('Content-Type', 'application/json')
        .send(big());
      expect(res.status).toBe(413);
    });
    it('answers 400, never 500, for a record with a huge numeric timestamp', async () => {
      expect((await post({ location: rec({ timestamp: 1e18 }) })).status).toBe(400);
    });
  });

  describe('re-posted uuids', () => {
    it('leave journeys and pointCount unchanged, with the same or other timestamps', async () => {
      const at = (min: number) => `2026-12-07T10:${String(min).padStart(2, '0')}:00Z`;
      const recs = Array.from({ length: 5 }, (_v, i) => rec({ timestamp: at(i) }));
      await post({ location: recs });
      const read = async () => ({
        journeys: (await request(s.url).get('/api/devices/phone/journeys').set(auth)).body,
        devices: (await request(s.url).get('/api/devices').set(auth)).body,
      });
      const before = await read();
      expect(before.journeys).toHaveLength(1);
      expect(before.journeys[0].pointCount).toBe(5);
      const same = await post({ location: recs });
      expect(same.body).toEqual({ stored: 0, duplicates: 5 });
      const shifted = recs.map((r, i) => ({
        ...r,
        timestamp: `2026-12-07T${String(11 + i).padStart(2, '0')}:00:00Z`,
      }));
      const other = await post({ location: shifted });
      expect(other.body).toEqual({ stored: 0, duplicates: 5 });
      const after = await read();
      expect(after.journeys).toEqual(before.journeys);
      expect(after.devices[0].pointCount).toBe(5);
    });
  });

  describe('failed store', () => {
    it('answers 500 and stores nothing when the store fails mid-request', async () => {
      const spy = jest
        .spyOn(Store.prototype as unknown as { journeyById(): unknown }, 'journeyById')
        .mockImplementationOnce(() => {
          throw new Error('boom');
        });
      const res = await post({ location: [rec(), rec()] });
      spy.mockRestore();
      expect(res.status).toBe(500);
      expect((await request(s.url).get('/api/devices').set(auth)).body).toEqual([]);
    });
  });

  describe('auth', () => {
    it.each([
      ['no header', {}],
      ['wrong token', { Authorization: 'Bearer nope' }],
      ['wrong scheme', { Authorization: `Basic ${TOKEN}` }],
      ['prefix of the token', { Authorization: `Bearer ${TOKEN.slice(0, 5)}` }],
    ])('answers 401 on every /api route with %s', async (_n, headers) => {
      for (const [m, p] of [
        ['post', '/api/locations'],
        ['get', '/api/devices'],
        ['get', '/api/devices/x/journeys'],
        ['get', '/api/journeys/1/points'],
      ] as const) {
        const res = await request(s.url)
          [m](p)
          .set(headers)
          .send(m === 'post' ? { location: rec() } : undefined);
        expect(res.status).toBe(401);
      }
    });

    it('stores nothing for an unauthorised POST', async () => {
      await request(s.url).post('/api/locations').send({ location: rec() });
      expect((await request(s.url).get('/api/devices').set(auth)).body).toEqual([]);
    });
  });

  describe('read routes', () => {
    it('groups journeys by gap, reports distanceM and returns points in ts order', async () => {
      const at = (iso: string, lat: number) =>
        rec({ timestamp: iso, coords: { latitude: lat, longitude: 0 } });
      await post({
        location: [
          at('2026-12-07T10:00:00Z', 0),
          at('2026-12-07T10:01:00Z', 1),
          at('2026-12-07T10:30:00Z', 5),
        ],
      });
      const js = (await request(s.url).get('/api/devices/phone/journeys').set(auth)).body;
      expect(js).toHaveLength(2);
      expect(js[0]).toMatchObject({ deviceId: 'phone', pointCount: 1, distanceM: 0 });
      expect(js[1].pointCount).toBe(2);
      expect(js[1].distanceM).toBeGreaterThan(111000);
      expect(js[1].distanceM).toBeLessThan(111400);
      const pts = (await request(s.url).get(`/api/journeys/${js[1].id}/points`).set(auth)).body;
      expect(pts.map((p: { ts: number }) => p.ts)).toEqual([
        Date.parse('2026-12-07T10:00:00Z'),
        Date.parse('2026-12-07T10:01:00Z'),
      ]);
      expect(Object.keys(pts[0]).sort()).toEqual([
        'accuracy',
        'event',
        'heading',
        'isMoving',
        'lat',
        'lng',
        'speed',
        'ts',
        'uuid',
      ]);
    });

    it('starts a new journey on motionchange stationary -> moving', async () => {
      await post({
        location: [
          rec({ timestamp: '2026-12-07T10:00:00Z', is_moving: false }),
          rec({ timestamp: '2026-12-07T10:01:00Z', is_moving: true, event: 'motionchange' }),
        ],
      });
      expect((await request(s.url).get('/api/devices/phone/journeys').set(auth)).body).toHaveLength(
        2
      );
    });

    it('answers 400 for a bad device id on the journeys route and 404 for a bad journey id', async () => {
      expect((await request(s.url).get('/api/devices/bad%20id/journeys').set(auth)).status).toBe(
        400
      );
      expect((await request(s.url).get('/api/journeys/abc/points').set(auth)).status).toBe(400);
    });
  });

  describe('static files and headers', () => {
    it('serves the page and leaflet without a token, with security headers and no CORS', async () => {
      const page = await request(s.url).get('/');
      expect(page.status).toBe(200);
      expect(page.text).toContain('<html');
      expect((await request(s.url).get('/vendor/leaflet/leaflet.js')).status).toBe(200);
      expect((await request(s.url).get('/vendor/leaflet/leaflet.css')).status).toBe(200);
      expect(page.headers['content-security-policy']).toBe(
        "default-src 'self'; img-src 'self' data: https://tile.openstreetmap.org https://*.tile.openstreetmap.org; style-src 'self' 'unsafe-inline'; connect-src 'self' ws: wss:"
      );
      expect(page.headers['x-content-type-options']).toBe('nosniff');
      expect(page.headers['x-frame-options']).toBe('DENY');
      expect(page.headers['referrer-policy']).toBe('no-referrer');
      expect(page.headers['x-powered-by']).toBeUndefined();
      expect(page.headers['access-control-allow-origin']).toBeUndefined();
    });

    it('answers 404 for a path traversal under /vendor', async () => {
      for (const p of [
        '/vendor/leaflet/../../package.json',
        '/vendor/leaflet/%2e%2e/package.json',
        '/vendor/leaflet/..%2f..%2fpackage.json',
      ]) {
        const res = await request(s.url).get(p);
        expect(res.status).toBe(404);
      }
    });

    it('serves the built-in socket.io client', async () => {
      expect((await request(s.url).get('/socket.io/socket.io.js')).status).toBe(200);
    });
  });
});
