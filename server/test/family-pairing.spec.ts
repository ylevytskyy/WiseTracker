import { readdirSync, readFileSync } from 'node:fs';
import { networkInterfaces } from 'node:os';
import { join } from 'node:path';
import request from 'supertest';

import { startApp, Running, TOKEN, rec } from './helpers';

const demo = { Authorization: `Bearer ${TOKEN}` };
const bearer = (t: string) => ({ Authorization: `Bearer ${t}` });
const PUBLIC_URL = 'https://family.example.test';
const T0 = Date.parse('2026-12-10T12:00:00.000Z');
const TEN_MINUTES = 10 * 60 * 1000;

describe('family pairing', () => {
  let s: Running;
  let clock: number;
  beforeEach(async () => {
    clock = T0;
    s = await startApp({ publicUrl: PUBLIC_URL, now: () => clock });
  });
  afterEach(async () => {
    await s.close();
  });

  const createParent = async (name = 'Anna') => {
    const res = await request(s.url).post('/api/parents').set(demo).send({ name });
    return res.body as { parentId: string; parentToken: string };
  };
  const askCode = async (parentToken: string) => {
    const res = await request(s.url).post('/api/pairings').set(bearer(parentToken)).send();
    return res.body as { code: string; expiresAt: number; link: string };
  };
  const claim = (code: string, name = 'Max') =>
    request(s.url).post('/api/pairings/claim').send({ code, name });

  describe('parents', () => {
    it('creates a parent with the demo token and answers a parent id and token', async () => {
      const res = await request(s.url).post('/api/parents').set(demo).send({ name: 'Anna' });
      expect(res.status).toBe(201);
      expect(res.body.parentId).toEqual(expect.any(String));
      expect(res.body.parentToken).toMatch(/^[A-Za-z0-9_-]{43}$/); // 256 bits, base64url
    });

    it('gives every parent a different id and token', async () => {
      const a = await createParent();
      const b = await createParent();
      expect(a.parentId).not.toBe(b.parentId);
      expect(a.parentToken).not.toBe(b.parentToken);
    });

    it.each([
      ['no body', undefined],
      ['no name', {}],
      ['an empty name', { name: '  ' }],
      ['a name that is not a string', { name: 7 }],
      ['a name over 50 characters', { name: 'x'.repeat(51) }],
      ['a name with a control character', { name: 'An\u0000na' }],
    ])('answers 400 for %s', async (_n, body) => {
      const res = await request(s.url)
        .post('/api/parents')
        .set(demo)
        .send(body as object);
      expect(res.status).toBe(400);
    });

    it('answers 401 for a parent token, a child token and no token', async () => {
      const p = await createParent();
      const code = (await askCode(p.parentToken)).code;
      const child = (await claim(code)).body;
      const attempt = (h: Record<string, string>) =>
        request(s.url).post('/api/parents').set(h).send({ name: 'Eve' });
      expect((await attempt(bearer(p.parentToken))).status).toBe(401);
      expect((await attempt(bearer(child.childToken))).status).toBe(401);
      expect((await attempt({})).status).toBe(401);
    });

    it('answers 401 before reading an unauthenticated 6 MB body', async () => {
      const res = await request(s.url)
        .post('/api/parents')
        .set('Content-Type', 'application/json')
        .send(JSON.stringify({ name: 'x'.repeat(6 * 1024 * 1024) }));
      expect(res.status).toBe(401);
    });
  });

  describe('pairing codes', () => {
    it('gives a parent a 6-character Crockford code, a 10-minute expiry and a pair link', async () => {
      const p = await createParent();
      const res = await request(s.url).post('/api/pairings').set(bearer(p.parentToken)).send();
      expect(res.status).toBe(201);
      expect(res.body.code).toMatch(/^[0-9ABCDEFGHJKMNPQRSTVWXYZ]{6}$/);
      expect(res.body.expiresAt).toBe(T0 + TEN_MINUTES);
      // The url is one query value, so its ':' and '/' are percent-encoded (written out by hand).
      expect(res.body.link).toBe(
        `wisetracker-family://pair?url=https%3A%2F%2Ffamily.example.test&code=${res.body.code}`
      );
    });

    it('gives different codes to repeated requests', async () => {
      const p = await createParent();
      const codes = new Set<string>();
      for (let i = 0; i < 20; i++) codes.add((await askCode(p.parentToken)).code);
      expect(codes.size).toBe(20);
    });

    it('builds the link from the request origin when no public URL is configured', async () => {
      const bare = await startApp();
      try {
        const p = (await request(bare.url).post('/api/parents').set(demo).send({ name: 'A' })).body;
        const res = await request(bare.url).post('/api/pairings').set(bearer(p.parentToken));
        expect(res.body.link).toBe(
          `wisetracker-family://pair?url=${encodeURIComponent(bare.url)}&code=${res.body.code}`
        );
      } finally {
        await bare.close();
      }
    });

    it('answers 401 to the demo token, a child token and no token', async () => {
      const p = await createParent();
      const child = (await claim((await askCode(p.parentToken)).code)).body;
      const ask = (h: Record<string, string>) => request(s.url).post('/api/pairings').set(h);
      expect((await ask(demo)).status).toBe(401);
      expect((await ask(bearer(child.childToken))).status).toBe(401);
      expect((await ask({})).status).toBe(401);
    });
  });

  describe('claiming', () => {
    it('gives the child an id, a token and the parent name, without any token', async () => {
      const p = await createParent('Anna');
      const { code } = await askCode(p.parentToken);
      const res = await claim(code, 'Max');
      expect(res.status).toBe(201);
      expect(res.body.childId).toEqual(expect.any(String));
      expect(res.body.childToken).toMatch(/^[A-Za-z0-9_-]{43}$/);
      expect(res.body.parentName).toBe('Anna');
    });

    it('answers 404 to a second claim of the same code', async () => {
      const p = await createParent();
      const { code } = await askCode(p.parentToken);
      expect((await claim(code)).status).toBe(201);
      expect((await claim(code)).status).toBe(404);
    });

    it('answers 404 to a code that was never issued', async () => {
      expect((await claim('ABCDEF')).status).toBe(404);
    });

    it('answers 404 to a claim after 10 minutes on the injected clock', async () => {
      const p = await createParent();
      const { code } = await askCode(p.parentToken);
      clock = T0 + TEN_MINUTES;
      expect((await claim(code)).status).toBe(404);
    });

    it('accepts a claim one millisecond before the expiry', async () => {
      const p = await createParent();
      const { code } = await askCode(p.parentToken);
      clock = T0 + TEN_MINUTES - 1;
      expect((await claim(code)).status).toBe(201);
    });

    it('accepts the code in lower case and with look-alike letters (Crockford)', async () => {
      const p = await createParent();
      const { code } = await askCode(p.parentToken);
      const sloppy = code.toLowerCase().replace(/0/g, 'o').replace(/1/g, 'l');
      expect((await claim(sloppy)).status).toBe(201);
    });

    it.each([
      ['no code', { name: 'Max' }],
      ['no name', { code: 'ABCDEF' }],
      ['an empty name', { code: 'ABCDEF', name: '' }],
      ['a code that is not a string', { code: 123456, name: 'Max' }],
      ['a name over 50 characters', { code: 'ABCDEF', name: 'x'.repeat(51) }],
    ])('answers 400 for %s', async (_n, body) => {
      const res = await request(s.url).post('/api/pairings/claim').send(body);
      expect(res.status).toBe(400);
    });

    it('answers 413 for a claim body over 4 KB, 401 stays for every other route', async () => {
      const big = JSON.stringify({ code: 'ABCDEF', name: 'x'.repeat(5000) });
      const res = await request(s.url)
        .post('/api/pairings/claim')
        .set('Content-Type', 'application/json')
        .send(big);
      expect(res.status).toBe(413);
      const other = await request(s.url)
        .post('/api/pairings')
        .set('Content-Type', 'application/json')
        .send(big);
      expect(other.status).toBe(401);
    });
  });

  describe('tokens at rest', () => {
    it('keeps no parent token, child token or pairing code in the data directory', async () => {
      const p = await createParent();
      const { code } = await askCode(p.parentToken);
      const child = (await claim(code)).body;
      const secrets = [p.parentToken, child.childToken, code];
      for (const name of readdirSync(s.dataDir)) {
        const bytes = readFileSync(join(s.dataDir, name)).toString('latin1');
        for (const secret of secrets) expect(bytes).not.toContain(secret);
      }
    });
  });

  describe('child uploads', () => {
    const upload = (token: string, headers: Record<string, string> = {}) =>
      request(s.url)
        .post('/api/locations')
        .set(bearer(token))
        .set(headers)
        .send({ location: rec() });

    const pairedChild = async () => {
      const p = await createParent();
      const { code } = await askCode(p.parentToken);
      const child = (await claim(code)).body as { childId: string; childToken: string };
      return child;
    };

    it.each([
      ['someone-else', 'someone-else'],
      ['an invalid value', 'bad id with spaces'],
    ])('stores an upload under the child id when X-Device-Id is %s', async (_n, value) => {
      const child = await pairedChild();
      const res = await upload(child.childToken, { 'X-Device-Id': value });
      expect(res.status).toBe(200);
      expect(res.body).toEqual({ stored: 1, duplicates: 0 });
      const devices = (await request(s.url).get('/api/devices').set(demo)).body;
      expect(devices.map((d: { id: string }) => d.id)).toEqual([child.childId]);
    });

    it('stores an upload under the child id when no X-Device-Id is sent', async () => {
      const child = await pairedChild();
      expect((await upload(child.childToken)).status).toBe(200);
      const devices = (await request(s.url).get('/api/devices').set(demo)).body;
      expect(devices.map((d: { id: string }) => d.id)).toEqual([child.childId]);
    });

    it('still stores a demo-token upload under its X-Device-Id', async () => {
      const res = await upload(TOKEN, { 'X-Device-Id': 'phone' });
      expect(res.status).toBe(200);
      const devices = (await request(s.url).get('/api/devices').set(demo)).body;
      expect(devices.map((d: { id: string }) => d.id)).toEqual(['phone']);
    });

    it('answers 401 to a child token on the demo read routes', async () => {
      const child = await pairedChild();
      expect((await request(s.url).get('/api/devices').set(bearer(child.childToken))).status).toBe(
        401
      );
      expect(
        (await request(s.url).get('/api/devices/x/journeys').set(bearer(child.childToken))).status
      ).toBe(401);
      expect(
        (await request(s.url).get('/api/journeys/1/points').set(bearer(child.childToken))).status
      ).toBe(401);
    });

    it('answers 401 to a parent token on every demo route, uploads included', async () => {
      const p = await createParent();
      const h = bearer(p.parentToken);
      expect((await request(s.url).get('/api/devices').set(h)).status).toBe(401);
      expect((await upload(p.parentToken)).status).toBe(401);
    });

    it('answers 401 to a made-up token that is not hashed anywhere', async () => {
      expect((await upload('x'.repeat(43))).status).toBe(401);
    });
  });

  describe('failed claims', () => {
    const fail = (headers: Record<string, string> = {}, url = s.url) =>
      request(url).post('/api/pairings/claim').set(headers).send({ code: 'ABCDEF', name: 'Max' });

    it('answers 429 from the 11th failed claim of one IP within 60 s, valid codes included', async () => {
      const p = await createParent();
      const { code } = await askCode(p.parentToken);
      for (let i = 0; i < 10; i++) expect((await fail()).status).toBe(404);
      const limited = await fail();
      expect(limited.status).toBe(429);
      expect(limited.body).toEqual({ statusCode: 429, message: 'Too Many Requests' });
      expect((await claim(code)).status).toBe(429);
    });

    it('lets the same IP claim again 60 s after its failures', async () => {
      const p = await createParent();
      const { code } = await askCode(p.parentToken);
      for (let i = 0; i < 10; i++) await fail();
      expect((await fail()).status).toBe(429);
      clock += 60_000;
      expect((await claim(code)).status).toBe(201);
    });

    it('counts a failure only for its own client IP behind a loopback proxy', async () => {
      for (let i = 0; i < 10; i++) {
        expect((await fail({ 'X-Forwarded-For': '203.0.113.7' })).status).toBe(404);
      }
      expect((await fail({ 'X-Forwarded-For': '203.0.113.7' })).status).toBe(429);
      expect((await fail({ 'X-Forwarded-For': '203.0.113.8' })).status).toBe(404);
    });

    const lan = Object.values(networkInterfaces())
      .flat()
      .find((i) => i?.family === 'IPv4' && !i.internal)?.address;

    it('pins trust proxy to loopback, so only a local proxy may set the client IP', () => {
      const express = s.app.getHttpAdapter().getInstance() as { get(name: string): unknown };
      expect(express.get('trust proxy')).toBe('loopback');
    });

    // Skipped with a visible reason when the machine has no non-loopback IPv4 address.
    const withLan = lan ? it : it.skip;
    const lanTitle = lan
      ? 'counts failures spread over many X-Forwarded-For values against a non-loopback peer'
      : 'counts failures spread over many X-Forwarded-For values against a non-loopback peer (SKIPPED: no non-loopback IPv4 address on this machine)';
    withLan(lanTitle, async () => {
      const wide = await startApp({ now: () => clock, host: '0.0.0.0' });
      try {
        const url = wide.url.replace('127.0.0.1', lan ?? '');
        for (let i = 0; i < 10; i++) {
          expect((await fail({ 'X-Forwarded-For': `198.51.100.${i + 1}` }, url)).status).toBe(404);
        }
        expect((await fail({ 'X-Forwarded-For': '198.51.100.99' }, url)).status).toBe(429);
      } finally {
        await wide.close();
      }
    });

    it('lets a valid claim from another address through after 61 failures from distinct addresses', async () => {
      const p = await createParent();
      const { code } = await askCode(p.parentToken);
      for (let c = 1; c <= 61; c++) {
        expect((await fail({ 'X-Forwarded-For': `192.0.2.${c}` })).status).toBe(404);
      }
      const ok = await request(s.url)
        .post('/api/pairings/claim')
        .set({ 'X-Forwarded-For': '192.0.2.200' })
        .send({ code, name: 'Max' });
      expect(ok.status).toBe(201);
    });
  });
});
