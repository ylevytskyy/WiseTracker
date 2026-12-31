import { io, Socket } from 'socket.io-client';
import request from 'supertest';

import { startApp, Running, TOKEN, rec } from './helpers';

const auth = { Authorization: `Bearer ${TOKEN}` };
const once = <T>(s: Socket, ev: string) => new Promise<T>((res) => s.once(ev, res));
const connect = (url: string, token: string) =>
  io(url, { auth: { token }, transports: ['websocket'], reconnection: false });

describe('Socket.IO', () => {
  let s: Running;
  const sockets: Socket[] = [];
  const open = (token = TOKEN) => {
    const c = connect(s.url, token);
    sockets.push(c);
    return c;
  };
  beforeEach(async () => {
    s = await startApp();
  });
  afterEach(async () => {
    sockets.splice(0).forEach((c) => c.close());
    await s.close();
  });
  const post = (device: string, body: unknown) =>
    request(s.url)
      .post('/api/locations')
      .set(auth)
      .set('X-Device-Id', device)
      .send(body as object);

  it('refuses a connection with a bad token', async () => {
    const c = open('wrong');
    const err = await once<Error>(c, 'connect_error');
    expect(err.message).toMatch(/unauthori/i);
    expect(c.connected).toBe(false);
  });

  it('refuses a connection without a token', async () => {
    const c = io(s.url, { transports: ['websocket'], reconnection: false });
    sockets.push(c);
    await once(c, 'connect_error');
    expect(c.connected).toBe(false);
  });

  it('delivers location only for the subscribed device, then follows a re-subscribe', async () => {
    const c = open();
    await once(c, 'connect');
    const got: { deviceId: string; journeyId: number; point: { uuid: string } }[] = [];
    c.on('location', (m) => got.push(m));
    c.emit('subscribe', { deviceId: 'a' });
    await new Promise((r) => setTimeout(r, 100));
    const ra = rec();
    const rb = rec();
    await post('b', { location: rb });
    await post('a', { location: ra });
    await new Promise((r) => setTimeout(r, 150));
    expect(got).toHaveLength(1);
    expect(got[0]).toMatchObject({
      deviceId: 'a',
      journeyId: expect.any(Number),
      point: { uuid: ra.uuid, lat: 50.4501, lng: 30.5234 },
    });

    c.emit('subscribe', { deviceId: 'b' });
    await new Promise((r) => setTimeout(r, 100));
    await post('a', { location: rec() });
    const rb2 = rec();
    await post('b', { location: rb2 });
    await new Promise((r) => setTimeout(r, 150));
    expect(got.map((g) => g.deviceId)).toEqual(['a', 'b']);
    expect(got[1].point.uuid).toBe(rb2.uuid);
  });

  it('emits journey to the room when a new journey starts', async () => {
    const c = open();
    await once(c, 'connect');
    c.emit('subscribe', { deviceId: 'a' });
    await new Promise((r) => setTimeout(r, 100));
    const j = once<{ deviceId: string; journey: { pointCount: number } }>(c, 'journey');
    await post('a', { location: rec() });
    expect(await j).toMatchObject({ deviceId: 'a', journey: { pointCount: 1 } });
  });

  it('emits devices to every authed socket when a device is first seen, not on later posts', async () => {
    const c = open();
    await once(c, 'connect');
    const lists: { id: string }[][] = [];
    c.on('devices', (d) => lists.push(d));
    await post('new1', { location: rec() });
    await post('new1', { location: rec() });
    await new Promise((r) => setTimeout(r, 150));
    expect(lists).toHaveLength(1);
    expect(lists[0].map((d) => d.id)).toEqual(['new1']);
  });

  it('ignores a subscribe with an invalid device id', async () => {
    const c = open();
    await once(c, 'connect');
    const got: unknown[] = [];
    c.on('location', (m) => got.push(m));
    c.emit('subscribe', { deviceId: 'bad id' });
    c.emit('subscribe', 'junk');
    await new Promise((r) => setTimeout(r, 100));
    await post('default', { location: rec() });
    await new Promise((r) => setTimeout(r, 100));
    expect(got).toHaveLength(0);
  });
});
