#!/usr/bin/env node
// Scripted mock upload server for HTTP sync tests. Plain node:http, no dependencies.
// Usage: node mock-server.mjs [port]   (or MOCK_SERVER_PORT=8787). Default port 8787.
// MOCK_TLS_DIR=<dir with key.pem and cert.pem> also serves the same state over https on MOCK_TLS_PORT (8788).
// Listens on 127.0.0.1 only. Never writes request bodies or header values to stdout.
//
//   POST /__script    body: JSON array of {status, location?, body?, rpc?, delayMs?, closeConnection?}
//                     queued; one entry is consumed per (non-control) request; 200 when empty. body is sent as is (any status,
//                     also a 401 while no /__auth token is set). rpc (any JSON value) answers the JSON body
//                     {"background_geolocation": <rpc>} (slice 9.1b server-to-device commands); an entry with both body and rpc is rejected.
//   GET  /__received  recorded requests: [{method, path, headerNames, body}]
//   POST /__reset     clears the queue, the recorded requests and the command channel.
//   Command channel (the on-device test driver in example/src/matrixDriver.ts polls it):
//   POST /__cmd       body: JSON object; queued with a new id, answers {id}.
//   GET  /__cmd       the next command {id, ...} (oldest first), 204 when none is waiting.
//   Authorization (slice 8.3b), never printed, never recorded:
//   POST /__auth      body {accessToken, refreshToken?}: the currently valid tokens. While an access token is set, an upload
//                     (any non-control path other than /refresh) answers 401 unless Authorization is `Bearer <it>` or `<it>`;
//                     such a 401 does not consume the script. Recorded requests then carry authorized: true|false.
//   GET  /__auth      {accessHash, refreshCount}: sha256 of the valid access token and how many refresh requests came.
//   POST /__refresh   body: array of {mode?: 'ok'|'401'|'302'|'no-token', accessToken?, refreshToken?, expiresIn?, delayMs?,
//                     location?, activate?}; one entry per POST /refresh (default ok). ok answers 200
//                     {access_token, refresh_token, expires_in} (random tokens unless given) and, unless activate is false,
//                     makes them the valid ones when the response is sent. no-token answers 200 {ok:true}.
//                     Recorded refresh requests have an empty body and refreshTokenOk (the body held the valid refresh token).
//   POST /__result    body: JSON object with the command's id; stored.
//   GET  /__result?id=N   the stored result, 204 while it is pending.
import http from 'node:http';
import https from 'node:https';
import fs from 'node:fs';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';

export const DEFAULT_PORT = 8787;
const MAX_BODY_BYTES = 10 * 1024 * 1024;

function validEntry(e) {
  if (typeof e !== 'object' || e === null || Array.isArray(e)) return false;
  if (
    e.status !== undefined &&
    !(Number.isInteger(e.status) && e.status >= 100 && e.status <= 599)
  ) {
    return false;
  }
  if (e.location !== undefined && typeof e.location !== 'string') return false;
  if (e.body !== undefined && typeof e.body !== 'string') return false;
  if (e.rpc !== undefined && e.body !== undefined) return false;
  if (e.delayMs !== undefined && !(Number.isFinite(e.delayMs) && e.delayMs >= 0)) return false;
  if (e.closeConnection !== undefined && typeof e.closeConnection !== 'boolean') return false;
  return true;
}

const REFRESH_MODES = ['ok', '401', '302', 'no-token'];

function validRefreshEntry(e) {
  if (typeof e !== 'object' || e === null || Array.isArray(e)) return false;
  if (e.mode !== undefined && !REFRESH_MODES.includes(e.mode)) return false;
  for (const k of ['accessToken', 'refreshToken', 'location']) {
    if (e[k] !== undefined && typeof e[k] !== 'string') return false;
  }
  if (e.expiresIn !== undefined && !Number.isFinite(e.expiresIn)) return false;
  if (e.delayMs !== undefined && !(Number.isFinite(e.delayMs) && e.delayMs >= 0)) return false;
  if (e.activate !== undefined && typeof e.activate !== 'boolean') return false;
  return true;
}

const sha256 = (v) => crypto.createHash('sha256').update(v).digest('hex');
const randomToken = () => crypto.randomBytes(24).toString('hex');

/**
 * `controlToken`: when set (a phone run binds the LAN), every `/__*` control route needs header `x-wt-matrix-token`
 * with that value; others on the network get 403. Tracker upload routes stay open (they only record).
 */
export function createMockServer({ controlToken } = {}) {
  let validAccess = null;
  let validRefresh = null;
  let refreshQueue = [];
  let refreshCount = 0;
  let queue = [];
  let received = [];
  let commands = [];
  let results = new Map();
  let nextId = 1;

  const json = (res, status, value) => {
    res.writeHead(status, { 'content-type': 'application/json' });
    res.end(JSON.stringify(value));
  };

  const handler = (req, res) => {
    const chunks = [];
    let size = 0;
    let tooBig = false;
    req.on('data', (c) => {
      size += c.length;
      if (size > MAX_BODY_BYTES) tooBig = true;
      else chunks.push(c);
    });
    req.on('error', () => {});
    req.on('end', () => {
      const path = req.url ?? '/';
      const text = Buffer.concat(chunks).toString('utf8');
      if (tooBig) return json(res, 413, { error: 'body too large' });
      if (
        controlToken &&
        path.startsWith('/__') &&
        req.headers['x-wt-matrix-token'] !== controlToken
      ) {
        return json(res, 403, { error: 'forbidden' });
      }

      if (path === '/__reset' && req.method === 'POST') {
        queue = [];
        received = [];
        commands = [];
        results = new Map();
        validAccess = null;
        validRefresh = null;
        refreshQueue = [];
        refreshCount = 0;
        return json(res, 200, { ok: true });
      }
      if (path === '/__auth' && req.method === 'GET') {
        return json(res, 200, {
          accessHash: validAccess === null ? null : sha256(validAccess),
          refreshCount,
        });
      }
      if ((path === '/__auth' || path === '/__refresh') && req.method === 'POST') {
        let parsed;
        try {
          parsed = JSON.parse(text);
        } catch {
          return json(res, 400, { error: 'invalid JSON' });
        }
        if (path === '/__auth') {
          if (
            typeof parsed !== 'object' ||
            parsed === null ||
            typeof parsed.accessToken !== 'string' ||
            parsed.accessToken === '' ||
            (parsed.refreshToken !== undefined && typeof parsed.refreshToken !== 'string')
          ) {
            return json(res, 400, { error: 'expected {accessToken, refreshToken?}' });
          }
          validAccess = parsed.accessToken;
          validRefresh = parsed.refreshToken ?? null;
          return json(res, 200, { ok: true });
        }
        if (!Array.isArray(parsed) || !parsed.every(validRefreshEntry)) {
          return json(res, 400, { error: 'expected an array of refresh entries' });
        }
        refreshQueue = parsed.slice();
        return json(res, 200, { queued: refreshQueue.length });
      }
      if (path === '/__received' && req.method === 'GET') return json(res, 200, received);
      if (path === '/__cmd' && req.method === 'GET') {
        const next = commands.shift();
        if (!next) {
          res.writeHead(204);
          return res.end();
        }
        return json(res, 200, next);
      }
      if ((path === '/__cmd' || path === '/__result') && req.method === 'POST') {
        let parsed;
        try {
          parsed = JSON.parse(text);
        } catch {
          return json(res, 400, { error: 'invalid JSON' });
        }
        if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
          return json(res, 400, { error: 'expected a JSON object' });
        }
        if (path === '/__cmd') {
          const id = nextId++;
          commands.push({ id, ...parsed });
          return json(res, 200, { id });
        }
        if (!Number.isInteger(parsed.id)) return json(res, 400, { error: 'id required' });
        results.set(parsed.id, parsed);
        return json(res, 200, { ok: true });
      }
      if (path.startsWith('/__result?') && req.method === 'GET') {
        const result = results.get(Number(new URLSearchParams(path.slice(10)).get('id')));
        if (!result) {
          res.writeHead(204);
          return res.end();
        }
        return json(res, 200, result);
      }
      if (path === '/__script' && req.method === 'POST') {
        let parsed;
        try {
          parsed = JSON.parse(text);
        } catch {
          return json(res, 400, { error: 'invalid JSON' });
        }
        if (!Array.isArray(parsed) || !parsed.every(validEntry)) {
          return json(res, 400, { error: 'expected an array of response objects' });
        }
        queue = parsed.slice();
        return json(res, 200, { queued: queue.length });
      }

      if (path === '/refresh' && req.method === 'POST') {
        refreshCount++;
        received.push({
          method: req.method,
          path,
          headerNames: Object.keys(req.headers).sort(),
          body: '',
          refreshTokenOk: validRefresh !== null && text.includes(validRefresh),
        });
        const entry = refreshQueue.shift() ?? {};
        const mode = entry.mode ?? 'ok';
        const answer = () => {
          if (mode === '401') {
            res.writeHead(401);
            return res.end();
          }
          if (mode === '302') {
            res.writeHead(302, { location: entry.location ?? '/moved' });
            return res.end();
          }
          if (mode === 'no-token') return json(res, 200, { ok: true });
          const accessToken = entry.accessToken ?? randomToken();
          const refreshToken = entry.refreshToken ?? randomToken();
          if (entry.activate !== false) {
            validAccess = accessToken;
            validRefresh = refreshToken;
          }
          const out = { access_token: accessToken, refresh_token: refreshToken };
          if (entry.expiresIn !== undefined) out.expires_in = entry.expiresIn;
          return json(res, 200, out);
        };
        if (entry.delayMs > 0) setTimeout(answer, entry.delayMs);
        else answer();
        return;
      }

      const record = {
        method: req.method,
        path,
        headerNames: Object.keys(req.headers).sort(),
        body: text,
      };
      if (validAccess !== null) {
        const header = req.headers.authorization;
        record.authorized = header === 'Bearer ' + validAccess || header === validAccess;
        received.push(record);
        if (!record.authorized) {
          res.writeHead(401);
          return res.end();
        }
      } else {
        received.push(record);
      }
      const step = queue.shift() ?? {};
      const respond = () => {
        if (step.closeConnection) {
          req.socket.destroy();
          return;
        }
        const headers = {};
        let body = step.body ?? '';
        if (step.rpc !== undefined) {
          headers['content-type'] = 'application/json';
          body = JSON.stringify({ background_geolocation: step.rpc });
        }
        if (step.location !== undefined) headers.location = step.location;
        res.writeHead(step.status ?? 200, headers);
        res.end(body);
      };
      if (step.delayMs > 0) setTimeout(respond, step.delayMs);
      else respond();
    });
  };
  const server = http.createServer(handler);
  // An https server on the same state (script queue, recorded requests, command channel): the HTTPS-to-HTTP row.
  server.createTlsTwin = (tls) => https.createServer(tls, handler);
  return server;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const port = Number(process.argv[2] ?? process.env.MOCK_SERVER_PORT ?? DEFAULT_PORT);
  if (!Number.isInteger(port) || port < 0 || port > 65535) {
    console.error('invalid port');
    process.exit(2);
  }
  const server = createMockServer({ controlToken: process.env.MOCK_SERVER_TOKEN || undefined });
  // MOCK_SERVER_HOST: loopback unless a physical-phone run binds the Mac's own LAN address (only for that run).
  const host = process.env.MOCK_SERVER_HOST ?? '127.0.0.1';
  server.listen(port, host, () => {
    console.log(`mock server listening on ${host}:${port}`);
  });
  // Optional: MOCK_TLS_DIR holds key.pem and cert.pem; the https twin listens on MOCK_TLS_PORT (default 8788).
  if (process.env.MOCK_TLS_DIR) {
    const dir = process.env.MOCK_TLS_DIR;
    const tlsPort = Number(process.env.MOCK_TLS_PORT ?? 8788);
    const tls = {
      key: fs.readFileSync(`${dir}/key.pem`),
      cert: fs.readFileSync(`${dir}/cert.pem`),
    };
    server.createTlsTwin(tls).listen(tlsPort, '127.0.0.1', () => {
      console.log(`mock server (tls) listening on 127.0.0.1:${tlsPort}`);
    });
  }
}
