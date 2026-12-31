import { io } from 'socket.io-client';

import {
  ApiError,
  journeyPoints,
  listJourneys,
  openLiveChannel,
  unpairChild,
  claimPairing,
  createPairing,
  createParent,
  listChildren,
  pauseSharing,
  resumeSharing,
} from '../api';

type Call = { url: string; init: RequestInit };
const calls: Call[] = [];
let reply: { status: number; body?: unknown } | Error;

beforeEach(() => {
  calls.length = 0;
  reply = { status: 200, body: {} };
  globalThis.fetch = (async (url: string, init: RequestInit) => {
    calls.push({ url, init });
    if (reply instanceof Error) throw reply;
    return {
      ok: reply.status >= 200 && reply.status < 300,
      status: reply.status,
      json: async () => reply && (reply as { body?: unknown }).body,
    } as Response;
  }) as typeof fetch;
});

const headers = (i: number) => calls[i].init.headers as Record<string, string>;

describe('family API client', () => {
  it('creates a parent with the demo token and the display name', async () => {
    reply = { status: 201, body: { parentId: 'p1', parentToken: 'pt' } };
    const out = await createParent('https://h.example', 'demo-token', 'Alex');
    expect(out).toEqual({ parentId: 'p1', parentToken: 'pt' });
    expect(calls[0].url).toBe('https://h.example/api/parents');
    expect(calls[0].init.method).toBe('POST');
    expect(headers(0).Authorization).toBe('Bearer demo-token');
    expect(JSON.parse(calls[0].init.body as string)).toEqual({ name: 'Alex' });
  });

  it('asks for a pairing code with the parent token', async () => {
    reply = {
      status: 201,
      body: { code: 'K7M2QX', expiresAt: 5, link: 'wisetracker-family://pair?url=u&code=K7M2QX' },
    };
    const out = await createPairing({ url: 'http://localhost:8791', token: 'pt' });
    expect(out.code).toBe('K7M2QX');
    expect(calls[0].url).toBe('http://localhost:8791/api/pairings');
    expect(headers(0).Authorization).toBe('Bearer pt');
  });

  it('claims a code without any Authorization header', async () => {
    reply = { status: 201, body: { childId: 'c1', childToken: 'ct', parentName: 'Alex' } };
    const out = await claimPairing('https://h.example', 'K7M2QX', 'Sam');
    expect(out).toEqual({ childId: 'c1', childToken: 'ct', parentName: 'Alex' });
    expect(calls[0].url).toBe('https://h.example/api/pairings/claim');
    expect(headers(0).Authorization).toBeUndefined();
    expect(JSON.parse(calls[0].init.body as string)).toEqual({ code: 'K7M2QX', name: 'Sam' });
  });

  it('lists children with the parent token', async () => {
    reply = {
      status: 200,
      body: [
        {
          id: 'c1',
          name: 'Sam',
          lastSeenAt: null,
          preset: 'balanced',
          presetChange: null,
          paused: false,
        },
      ],
    };
    const out = await listChildren({ url: 'https://h.example', token: 'pt' });
    expect(out.map((c) => c.id)).toEqual(['c1']);
    expect(calls[0].init.method).toBe('GET');
  });

  it.each([
    ['pause', pauseSharing, '/api/children/me/pause'],
    ['resume', resumeSharing, '/api/children/me/resume'],
  ])(
    'tells the server the child wants to %s, with the child token, and accepts 204 with no body',
    async (_n, call, path) => {
      reply = { status: 204 };
      (globalThis.fetch as unknown) = (async (url: string, init: RequestInit) => {
        calls.push({ url, init });
        return {
          ok: true,
          status: 204,
          json: async () => {
            throw new Error('no body');
          },
        } as unknown as Response;
      }) as typeof fetch;
      await expect(call({ url: 'http://localhost:8791', token: 'ct' })).resolves.toBeUndefined();
      expect(calls[0].url).toBe('http://localhost:8791' + path);
      expect(calls[0].init.method).toBe('POST');
      expect(headers(0).Authorization).toBe('Bearer ct');
    }
  );

  it('reports a 401 on pause as an ApiError with status 401', async () => {
    reply = { status: 401 };
    await expect(pauseSharing({ url: 'https://h.example', token: 'ct' })).rejects.toMatchObject({
      status: 401,
    });
  });

  it('reports the HTTP status of a refusal', async () => {
    reply = { status: 404 };
    await expect(claimPairing('https://h.example', 'K7M2QX', 'Sam')).rejects.toMatchObject({
      name: 'ApiError',
      status: 404,
    });
  });

  it('reports a network failure as status 0, without the token in the message', async () => {
    reply = new Error('Network request failed');
    const err = await createParent('https://h.example', 'secret-demo-token', 'Alex').catch(
      (e) => e
    );
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(0);
    expect(String(err.message)).not.toContain('secret-demo-token');
  });
});

describe('family API client: children, journeys and unpairing', () => {
  const endpoint = { url: 'http://localhost:8791', token: 'pt' };

  it('lists the journeys of one child with the parent token', async () => {
    reply = {
      status: 200,
      body: [{ id: 4, deviceId: 'c1', startedAt: 1, endedAt: 2, pointCount: 3, distanceM: 40 }],
    };
    const out = await listJourneys(endpoint, 'c1');
    expect(out).toHaveLength(1);
    expect(calls[0].url).toBe('http://localhost:8791/api/children/c1/journeys');
    expect(calls[0].init.method).toBe('GET');
    expect(headers(0).Authorization).toBe('Bearer pt');
  });

  it('reads the points of a journey with the parent token', async () => {
    reply = { status: 200, body: [{ uuid: 'u', ts: 1, lat: 1, lng: 2 }] };
    const out = await journeyPoints(endpoint, 4);
    expect(out[0].uuid).toBe('u');
    expect(calls[0].url).toBe('http://localhost:8791/api/journeys/4/points');
    expect(headers(0).Authorization).toBe('Bearer pt');
  });

  it('unpairs a child with DELETE and accepts the empty 204 answer', async () => {
    reply = { status: 204 };
    await expect(unpairChild(endpoint, 'c1')).resolves.toBeUndefined();
    expect(calls[0].url).toBe('http://localhost:8791/api/children/c1');
    expect(calls[0].init.method).toBe('DELETE');
    expect(headers(0).Authorization).toBe('Bearer pt');
  });

  it('reports an unknown child as a 404 ApiError', async () => {
    reply = { status: 404 };
    await expect(unpairChild(endpoint, 'nope')).rejects.toMatchObject({ status: 404 });
  });
});

jest.mock('socket.io-client', () => ({ io: jest.fn() }));

type Listener = (...args: unknown[]) => void;
class FakeSocket {
  connected = false;
  listeners = new Map<string, Listener[]>();
  emitted: { name: string; payload: unknown; ack?: (r: unknown) => void }[] = [];
  closed = false;
  on(name: string, fn: Listener) {
    this.listeners.set(name, [...(this.listeners.get(name) ?? []), fn]);
    return this;
  }
  emit(name: string, payload: unknown, ack?: (r: unknown) => void) {
    this.emitted.push({ name, payload, ack });
    return this;
  }
  close() {
    this.closed = true;
  }
  fire(name: string, ...args: unknown[]) {
    for (const fn of this.listeners.get(name) ?? []) fn(...args);
  }
}

describe('live channel', () => {
  let socket: FakeSocket;
  const events: unknown[] = [];
  let watching = 0;
  const open = () =>
    openLiveChannel(
      { url: 'http://localhost:8791', token: 'pt' },
      { onEvent: (e) => events.push(e), onWatching: () => (watching += 1) }
    );

  beforeEach(() => {
    socket = new FakeSocket();
    events.length = 0;
    watching = 0;
    (io as jest.Mock).mockReset().mockReturnValue(socket);
  });

  it('connects over websocket with the parent token in the handshake auth', () => {
    open();
    expect(io).toHaveBeenCalledWith('http://localhost:8791', {
      auth: { token: 'pt' },
      transports: ['websocket'],
    });
  });

  it('watches a child once connected and resolves with the acknowledgement', async () => {
    const channel = open();
    const result = channel.watch('c1');
    expect(socket.emitted).toEqual([]);
    socket.connected = true;
    socket.fire('connect');
    expect(socket.emitted[0]).toMatchObject({ name: 'watch', payload: { deviceId: 'c1' } });
    socket.emitted[0].ack?.({ ok: true });
    await expect(result).resolves.toBe(true);
    expect(watching).toBe(1);
  });

  it('answers false when the server refuses the watch', async () => {
    const channel = open();
    socket.connected = true;
    const result = channel.watch('c1');
    socket.emitted[0].ack?.({ ok: false });
    await expect(result).resolves.toBe(false);
  });

  it('watches again after a reconnect, because the server forgets rooms', () => {
    const channel = open();
    socket.connected = true;
    channel.watch('c1');
    socket.emitted[0].ack?.({ ok: true });
    socket.fire('disconnect');
    socket.fire('connect');
    expect(socket.emitted.filter((m) => m.name === 'watch')).toHaveLength(2);
  });

  it('turns server messages for the watched child into live events and ignores others', () => {
    const channel = open();
    socket.connected = true;
    channel.watch('c1');
    const point = { uuid: 'u', ts: 1, lat: 1, lng: 2, accuracy: 5 };
    socket.fire('location', { deviceId: 'c1', journeyId: 3, point });
    socket.fire('location', { deviceId: 'other', journeyId: 9, point });
    socket.fire('pause', { deviceId: 'c1', paused: true, at: 7 });
    socket.fire('unpaired', { deviceId: 'c1' });
    socket.fire('preset', {
      deviceId: 'c1',
      presetChange: { preset: 'precise' },
      preset: 'balanced',
    });
    expect(events).toEqual([
      { type: 'location', point },
      { type: 'pause', paused: true, at: 7 },
      { type: 'unpaired' },
      { type: 'preset', presetChange: { preset: 'precise' }, preset: 'balanced' },
    ]);
  });

  it('closes the socket', () => {
    open().close();
    expect(socket.closed).toBe(true);
  });
});

describe('family API client: answers are checked before use', () => {
  const ep = { url: 'https://h.example', token: 'pt' };
  it.each([
    [
      'createParent without a parentToken',
      () => createParent('https://h.example', 'd', 'A'),
      { parentId: 'p1' },
    ],
    [
      'createParent with an empty parentToken',
      () => createParent('https://h.example', 'd', 'A'),
      { parentId: 'p1', parentToken: '' },
    ],
    [
      'createParent with a numeric token',
      () => createParent('https://h.example', 'd', 'A'),
      { parentId: 'p1', parentToken: 5 },
    ],
    ['createPairing without a code', () => createPairing(ep), { expiresAt: 5, link: 'x' }],
    [
      'createPairing with a text expiry',
      () => createPairing(ep),
      { code: 'K7M2QX', expiresAt: 'soon', link: 'x' },
    ],
    [
      'claimPairing without a childId',
      () => claimPairing('https://h.example', 'K7M2QX', 'S'),
      { childToken: 'ct', parentName: 'A' },
    ],
    [
      'claimPairing without a childToken',
      () => claimPairing('https://h.example', 'K7M2QX', 'S'),
      { childId: 'c1', parentName: 'A' },
    ],
    [
      'claimPairing without a parentName',
      () => claimPairing('https://h.example', 'K7M2QX', 'S'),
      { childId: 'c1', childToken: 'ct' },
    ],
    ['claimPairing with a null body', () => claimPairing('https://h.example', 'K7M2QX', 'S'), null],
    ['listChildren that is not a list', () => listChildren(ep), { children: [] }],
    ['listChildren with a child lacking an id', () => listChildren(ep), [{ name: 'Sam' }]],
    ['listJourneys that is not a list', () => listJourneys(ep, 'c1'), 'nope'],
    [
      'journeyPoints with a point lacking a position',
      () => journeyPoints(ep, 7),
      [{ uuid: 'u', ts: 1 }],
    ],
  ])('rejects %s', async (_name, call, body) => {
    reply = { status: 200, body };
    await expect(call()).rejects.toBeInstanceOf(ApiError);
  });

  it('keeps a body it cannot use out of the error message', async () => {
    reply = { status: 201, body: { parentId: 'p1', parentToken: 5, secret: 'leaky-secret' } };
    const err = await createParent('https://h.example', 'd', 'A').catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(String(err.message)).not.toContain('leaky-secret');
  });
});

describe('family API client: redirects', () => {
  it.each([
    ['createParent', () => createParent('https://h.example', 'demo', 'A')],
    ['createPairing', () => createPairing({ url: 'https://h.example', token: 'pt' })],
    ['claimPairing', () => claimPairing('https://h.example', 'K7M2QX', 'S')],
    ['pauseSharing', () => pauseSharing({ url: 'https://h.example', token: 'ct' })],
    ['resumeSharing', () => resumeSharing({ url: 'https://h.example', token: 'ct' })],
    ['listChildren', () => listChildren({ url: 'https://h.example', token: 'pt' })],
    ['listJourneys', () => listJourneys({ url: 'https://h.example', token: 'pt' }, 'c1')],
    ['journeyPoints', () => journeyPoints({ url: 'https://h.example', token: 'pt' }, 1)],
    ['unpairChild', () => unpairChild({ url: 'https://h.example', token: 'pt' }, 'c1')],
  ])('%s never follows a redirect', async (_n, call) => {
    reply = { status: 204 };
    await call().catch(() => {});
    expect(calls).toHaveLength(1);
    expect(calls[0].init.redirect).toBe('error');
  });
});
