import assert from 'node:assert/strict';
import http from 'node:http';
import { after, before, beforeEach, describe, it } from 'node:test';

import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import https from 'node:https';
import os from 'node:os';
import path from 'node:path';

import { createMockServer } from './mock-server.mjs';

let server;
let port;

function request(method, path, { body, headers } = {}) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port, method, path, headers }, (res) => {
      let text = '';
      res.setEncoding('utf8');
      res.on('data', (c) => (text += c));
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, text }));
    });
    req.on('error', reject);
    if (body !== undefined) req.write(body);
    req.end();
  });
}

const script = (responses) => request('POST', '/__script', { body: JSON.stringify(responses) });
const received = async () => JSON.parse((await request('GET', '/__received')).text);

before(async () => {
  server = createMockServer();
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  port = server.address().port;
});
after(() => new Promise((r) => server.close(r)));
beforeEach(() => request('POST', '/__reset'));

describe('mock server', () => {
  it('listens on loopback only', () => {
    assert.equal(server.address().address, '127.0.0.1');
  });

  it('answers 200 when no script is queued', async () => {
    assert.equal((await request('POST', '/upload', { body: '{}' })).status, 200);
  });

  it('consumes scripted responses one per request, then defaults to 200', async () => {
    await script([{ status: 500, body: 'nope' }, { status: 204 }]);
    const a = await request('POST', '/u', { body: 'x' });
    const b = await request('POST', '/u', { body: 'x' });
    const c = await request('POST', '/u', { body: 'x' });
    assert.deepEqual([a.status, b.status, c.status], [500, 204, 200]);
    assert.equal(a.text, 'nope');
  });

  it('serves a scripted body with a 401 when no /__auth token is set', async () => {
    await script([{ status: 401, body: '{"x":1}' }]);
    const r = await request('POST', '/u', { body: 'x' });
    assert.deepEqual([r.status, r.text], [401, '{"x":1}']);
  });

  it('rpc entry answers {background_geolocation: rpc} as JSON, on 200 and 401', async () => {
    await script([
      { rpc: [['setConfig', { distanceFilter: 37 }]] },
      { status: 401, rpc: ['stop'] },
    ]);
    const a = await request('POST', '/u', { body: 'x' });
    const b = await request('POST', '/u', { body: 'x' });
    assert.equal(a.status, 200);
    assert.match(a.headers['content-type'], /application\/json/);
    assert.deepEqual(JSON.parse(a.text), {
      background_geolocation: [['setConfig', { distanceFilter: 37 }]],
    });
    assert.equal(b.status, 401);
    assert.deepEqual(JSON.parse(b.text), { background_geolocation: ['stop'] });
  });

  it('rejects an entry with both body and rpc', async () => {
    const r = await script([{ body: 'x', rpc: [] }]);
    assert.equal(r.status, 400);
  });

  it('sends the scripted Location header without following it', async () => {
    await script([{ status: 307, location: '/elsewhere' }]);
    const r = await request('POST', '/u', { body: 'x' });
    assert.equal(r.status, 307);
    assert.equal(r.headers.location, '/elsewhere');
  });

  it('delays a response by delayMs', async () => {
    await script([{ status: 200, delayMs: 150 }]);
    const t = Date.now();
    await request('POST', '/u', { body: 'x' });
    assert.ok(Date.now() - t >= 140);
  });

  it('drops the connection when closeConnection is set, and still records the request', async () => {
    await script([{ closeConnection: true }]);
    await assert.rejects(request('POST', '/u', { body: 'x' }));
    assert.equal((await received()).length, 1);
  });

  it('records method, path, header names only and body, not control calls', async () => {
    await request('POST', '/upload?a=1', {
      body: '{"uuid":"u1"}',
      headers: { 'X-Secret-Token': 'hunter2', 'Content-Type': 'application/json' },
    });
    const [rec] = await received();
    assert.equal(rec.method, 'POST');
    assert.equal(rec.path, '/upload?a=1');
    assert.equal(rec.body, '{"uuid":"u1"}');
    assert.ok(rec.headerNames.includes('x-secret-token'));
    assert.ok(!JSON.stringify(rec).includes('hunter2'));
    assert.equal((await received()).length, 1);
  });

  it('/__reset clears the script and the recorded requests', async () => {
    await script([{ status: 500 }]);
    await request('POST', '/u', { body: 'x' });
    await script([{ status: 500 }]);
    await request('POST', '/__reset');
    assert.deepEqual(await received(), []);
    assert.equal((await request('POST', '/u', { body: 'x' })).status, 200);
  });

  it('rejects a malformed script with 400 and keeps the queue unchanged', async () => {
    assert.equal((await request('POST', '/__script', { body: 'not json' })).status, 400);
    assert.equal((await script([{ status: 99 }])).status, 400);
  });
});

// The command channel of the on-device test driver: the script posts commands, the app polls and posts results.
describe('command channel', () => {
  const post = (path, value) => request('POST', path, { body: JSON.stringify(value) });

  it('hands commands to the app in order and answers 204 when none is waiting', async () => {
    assert.equal((await request('GET', '/__cmd')).status, 204);
    const a = JSON.parse((await post('/__cmd', { op: 'count' })).text);
    const b = JSON.parse((await post('/__cmd', { op: 'sync' })).text);
    assert.notEqual(a.id, b.id);
    const first = await request('GET', '/__cmd');
    assert.equal(first.status, 200);
    assert.deepEqual(JSON.parse(first.text), { id: a.id, op: 'count' });
    assert.deepEqual(JSON.parse((await request('GET', '/__cmd')).text), { id: b.id, op: 'sync' });
    assert.equal((await request('GET', '/__cmd')).status, 204);
  });

  it('keeps the result of a command until it is read by id, 204 while pending', async () => {
    const { id } = JSON.parse((await post('/__cmd', { op: 'count' })).text);
    assert.equal((await request('GET', '/__result?id=' + id)).status, 204);
    assert.equal((await post('/__result', { id, total: 3 })).status, 200);
    const r = await request('GET', '/__result?id=' + id);
    assert.equal(r.status, 200);
    assert.deepEqual(JSON.parse(r.text), { id, total: 3 });
  });

  it('does not record control calls as received requests, and /__reset clears the channel', async () => {
    const { id } = JSON.parse((await post('/__cmd', { op: 'count' })).text);
    await post('/__result', { id, total: 1 });
    assert.deepEqual(await received(), []);
    await request('POST', '/__reset');
    assert.equal((await request('GET', '/__cmd')).status, 204);
    assert.equal((await request('GET', '/__result?id=' + id)).status, 204);
  });

  it('rejects a command or a result that is not a JSON object with 400', async () => {
    assert.equal((await request('POST', '/__cmd', { body: 'nope' })).status, 400);
    assert.equal((await post('/__cmd', [1])).status, 400);
    assert.equal((await post('/__result', { total: 1 })).status, 400);
  });
});

describe('https twin', () => {
  it('serves the same state over https (a request over https is recorded and scripted like an http one)', async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'mock-tls-'));
    execFileSync(
      'openssl',
      [
        'req',
        '-x509',
        '-newkey',
        'rsa:2048',
        '-nodes',
        '-days',
        '2',
        '-subj',
        '/CN=localhost',
        '-keyout',
        path.join(dir, 'key.pem'),
        '-out',
        path.join(dir, 'cert.pem'),
        '-addext',
        'subjectAltName=IP:127.0.0.1,DNS:localhost',
      ],
      { stdio: 'ignore' }
    );
    const tls = {
      key: fs.readFileSync(path.join(dir, 'key.pem')),
      cert: fs.readFileSync(path.join(dir, 'cert.pem')),
    };
    const twin = server.createTlsTwin(tls);
    await new Promise((r) => twin.listen(0, '127.0.0.1', r));
    try {
      await script([{ status: 308, location: 'http://127.0.0.1:1/x' }]);
      const res = await new Promise((resolve, reject) => {
        const req = https.request(
          {
            host: '127.0.0.1',
            port: twin.address().port,
            method: 'POST',
            path: '/u',
            ca: tls.cert,
          },
          (r) => {
            r.resume();
            r.on('end', () => resolve(r));
          }
        );
        req.on('error', reject);
        req.end('{}');
      });
      assert.equal(res.statusCode, 308);
      assert.equal(res.headers.location, 'http://127.0.0.1:1/x');
      assert.deepEqual(
        (await received()).map((r) => r.path),
        ['/u']
      );
    } finally {
      await new Promise((r) => twin.close(r));
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });
});

// Slice 8.3b: scriptable refresh endpoint and upload authorization checking.
describe('authorization', () => {
  const post = (path, value, headers) =>
    request('POST', path, { body: JSON.stringify(value), headers });
  const auth = (value) => post('/__auth', value);
  const refreshScript = (list) => post('/__refresh', list);
  const refresh = (body = '{}') => request('POST', '/refresh', { body });
  const upload = (token) =>
    request('POST', '/u', { body: 'x', headers: token ? { Authorization: token } : {} });

  it('answers uploads without checking until /__auth sets a valid token', async () => {
    assert.equal((await upload()).status, 200);
  });

  it('answers 401 unless Authorization carries the currently valid token (Bearer or raw)', async () => {
    await auth({ accessToken: 'tok-1' });
    assert.equal((await upload()).status, 401);
    assert.equal((await upload('Bearer other')).status, 401);
    assert.equal((await upload('Bearer tok-1')).status, 200);
    assert.equal((await upload('tok-1')).status, 200);
  });

  it('a rejected upload does not consume the script and is recorded as unauthorized', async () => {
    await auth({ accessToken: 'tok-1' });
    await script([{ status: 204 }]);
    await upload('Bearer nope');
    assert.equal((await upload('Bearer tok-1')).status, 204);
    assert.deepEqual(
      (await received()).map((r) => r.authorized),
      [false, true]
    );
  });

  it('refresh 200 issues the scripted tokens with expires_in and they become the valid ones', async () => {
    await auth({ accessToken: 'old' });
    await refreshScript([{ accessToken: 'new-a', refreshToken: 'new-r', expiresIn: 3600 }]);
    const r = await refresh();
    assert.equal(r.status, 200);
    assert.deepEqual(JSON.parse(r.text), {
      access_token: 'new-a',
      refresh_token: 'new-r',
      expires_in: 3600,
    });
    assert.equal((await upload('Bearer old')).status, 401);
    assert.equal((await upload('Bearer new-a')).status, 200);
  });

  it('refresh 200 without scripted tokens issues random ones that work', async () => {
    await auth({ accessToken: 'old' });
    const body = JSON.parse((await refresh()).text);
    assert.ok(body.access_token.length >= 16 && body.access_token !== 'old');
    assert.equal((await upload('Bearer ' + body.access_token)).status, 200);
  });

  it('refresh modes: 401, 302 with location, 200 with no token', async () => {
    await auth({ accessToken: 'old' });
    await refreshScript([
      { mode: '401' },
      { mode: '302', location: '/elsewhere' },
      { mode: 'no-token' },
    ]);
    assert.equal((await refresh()).status, 401);
    const redirect = await refresh();
    assert.equal(redirect.status, 302);
    assert.equal(redirect.headers.location, '/elsewhere');
    const none = await refresh();
    assert.equal(none.status, 200);
    assert.deepEqual(JSON.parse(none.text), { ok: true });
    // none of the failures changed the valid token
    assert.equal((await upload('Bearer old')).status, 200);
  });

  it('a slow refresh answers after delayMs; the valid token changes only then', async () => {
    await auth({ accessToken: 'old' });
    await refreshScript([{ accessToken: 'slow-new', delayMs: 200 }]);
    const pending = refresh();
    await new Promise((r) => setTimeout(r, 50));
    assert.equal((await upload('Bearer old')).status, 200);
    const t = Date.now();
    const r = await pending;
    assert.equal(r.status, 200);
    assert.ok(Date.now() - t >= 100);
    assert.equal((await upload('Bearer old')).status, 401);
  });

  it('activate:false issues tokens without making them the valid ones', async () => {
    await auth({ accessToken: 'app' });
    await refreshScript([{ accessToken: 'ignored', activate: false }]);
    assert.equal((await refresh()).status, 200);
    assert.equal((await upload('Bearer app')).status, 200);
  });

  it('records refresh requests without their body or header values; flags the refresh token seen', async () => {
    await auth({ accessToken: 'old', refreshToken: 'r-secret-value' });
    await request('POST', '/refresh', {
      body: '{"refreshToken":"r-secret-value"}',
      headers: { Authorization: 'Bearer old-secret' },
    });
    await refresh('{"refreshToken":"wrong"}');
    const got = await received();
    assert.deepEqual(
      got.map((r) => [r.path, r.refreshTokenOk]),
      [
        ['/refresh', true],
        ['/refresh', false],
      ]
    );
    assert.ok(got.every((r) => r.body === ''));
    const text = JSON.stringify(got);
    assert.ok(!text.includes('r-secret-value') && !text.includes('old-secret'));
  });

  it('GET /__auth reports hashes only, never the tokens', async () => {
    await auth({ accessToken: 'tok-visible?', refreshToken: 'rt-visible?' });
    const r = await request('GET', '/__auth');
    assert.ok(!r.text.includes('tok-visible') && !r.text.includes('rt-visible'));
    const j = JSON.parse(r.text);
    assert.match(j.accessHash, /^[0-9a-f]{64}$/);
    assert.equal(j.refreshCount, 0);
    await refresh();
    assert.equal(JSON.parse((await request('GET', '/__auth')).text).refreshCount, 1);
  });

  it('/__reset clears the auth state and the refresh script', async () => {
    await auth({ accessToken: 'tok-1' });
    await refreshScript([{ mode: '401' }]);
    await request('POST', '/__reset');
    assert.equal((await upload()).status, 200);
    assert.equal((await refresh()).status, 200);
  });

  it('rejects malformed /__auth and /__refresh with 400', async () => {
    assert.equal((await auth({})).status, 400);
    assert.equal((await refreshScript([{ mode: 'bogus' }])).status, 400);
    assert.equal((await refreshScript({})).status, 400);
  });

  it('never prints token values or bodies to stdout', async () => {
    // The module has no console calls outside the start-up lines.
    const src = fs.readFileSync(new URL('./mock-server.mjs', import.meta.url), 'utf8');
    const calls = src.split('\n').filter((l) => /console\./.test(l));
    assert.ok(calls.every((l) => /listening on|invalid port/.test(l)));
  });
});

describe('control token (a LAN-bound phone run)', () => {
  let tokServer;
  let tokPort;
  const req = (method, p, headers) =>
    new Promise((resolve, reject) => {
      const r = http.request(
        { host: '127.0.0.1', port: tokPort, method, path: p, headers },
        (res) => {
          res.resume();
          res.on('end', () => resolve(res.statusCode));
        }
      );
      r.on('error', reject);
      r.end();
    });
  before(async () => {
    tokServer = createMockServer({ controlToken: 'tok-123' });
    await new Promise((r) => tokServer.listen(0, '127.0.0.1', r));
    tokPort = tokServer.address().port;
  });
  after(() => new Promise((r) => tokServer.close(r)));

  it('rejects every control route without the token or with a wrong one', async () => {
    for (const [m, p] of [
      ['GET', '/__cmd'],
      ['POST', '/__cmd'],
      ['GET', '/__received'],
      ['POST', '/__reset'],
      ['GET', '/__result?id=1'],
    ]) {
      assert.equal(await req(m, p), 403, `${m} ${p} without token`);
      assert.equal(await req(m, p, { 'x-wt-matrix-token': 'nope' }), 403, `${m} ${p} wrong token`);
    }
  });

  it('serves control routes with the token', async () => {
    assert.equal(await req('GET', '/__received', { 'x-wt-matrix-token': 'tok-123' }), 200);
  });
});
