import request from 'supertest';

import { startApp, Running, TOKEN, rec } from './helpers';

const bearer = (t: string) => ({ Authorization: `Bearer ${t}` });

describe('logging', () => {
  it('writes no coordinates, tokens or bodies to stdout or stderr', async () => {
    const chunks: string[] = [];
    const grab = (c: unknown) => {
      chunks.push(String(c));
      return true;
    };
    const so = jest.spyOn(process.stdout, 'write').mockImplementation(grab);
    const se = jest.spyOn(process.stderr, 'write').mockImplementation(grab);
    let s: Running | undefined;
    try {
      s = await startApp();
      const coords = { latitude: 12.3456789, longitude: 98.7654321 };
      const h = { Authorization: `Bearer ${TOKEN}`, 'X-Device-Id': 'phone' };
      await request(s.url)
        .post('/api/locations')
        .set(h)
        .send({ location: rec({ coords }) });
      await request(s.url)
        .post('/api/locations')
        .set(h)
        .send({ location: rec({ coords: { latitude: 12.3456789, longitude: 999 } }) });
      await request(s.url)
        .post('/api/locations')
        .set(h)
        .set('Content-Type', 'application/json')
        .send('{"lat": 12.3456789,');
      await request(s.url)
        .post('/api/locations')
        .set({ Authorization: 'Bearer secret-wrong-token-xyz' })
        .send({});
      await request(s.url).get('/api/devices').set(h);
    } finally {
      await s?.close();
      so.mockRestore();
      se.mockRestore();
    }
    const out = chunks.join('');
    expect(out).not.toMatch(/12\.3456789|98\.7654321|secret-wrong-token-xyz|test-token-0123456789/);
    expect(out).toMatch(/stored/);
  });

  it('writes no token, pairing code, name or coordinate for parents, pairing and child uploads', async () => {
    const chunks: string[] = [];
    const grab = (c: unknown) => {
      chunks.push(String(c));
      return true;
    };
    const so = jest.spyOn(process.stdout, 'write').mockImplementation(grab);
    const se = jest.spyOn(process.stderr, 'write').mockImplementation(grab);
    let s: Running | undefined;
    const secrets: string[] = [];
    try {
      s = await startApp({ publicUrl: 'https://family.example.test' });
      const parent = (
        await request(s.url)
          .post('/api/parents')
          .set(bearer(TOKEN))
          .send({ name: 'Zelda-Parent-Name' })
      ).body;
      secrets.push(parent.parentToken);
      const pairing = (
        await request(s.url).post('/api/pairings').set(bearer(parent.parentToken)).send()
      ).body;
      secrets.push(pairing.code, pairing.link);
      const claim = (
        await request(s.url)
          .post('/api/pairings/claim')
          .send({ code: pairing.code, name: 'Link-Child-Name' })
      ).body;
      secrets.push(claim.childToken);
      await request(s.url) // a second claim and a wrong one: 404, nothing about the code
        .post('/api/pairings/claim')
        .send({ code: pairing.code, name: 'Link-Child-Name' });
      await request(s.url)
        .post('/api/pairings/claim')
        .send({ code: 'QQQQQQ', name: 'Link-Child-Name' });
      for (let i = 0; i < 11; i++) {
        await request(s.url).post('/api/pairings/claim').send({ code: 'ZZZZZZ', name: 'x' });
      }
      const h = { ...bearer(claim.childToken), 'X-Device-Id': 'child-device-secret' };
      await request(s.url)
        .post('/api/locations')
        .set(h)
        .send({ location: rec({ coords: { latitude: 12.3456789, longitude: 98.7654321 } }) });
      await request(s.url).post('/api/locations').set(bearer('made-up-child-token-xyz')).send({});
      await request(s.url).get('/api/devices').set(bearer(claim.childToken));
    } finally {
      await s?.close();
      so.mockRestore();
      se.mockRestore();
    }
    const out = chunks.join('');
    for (const secret of secrets) expect(out).not.toContain(secret);
    expect(out).not.toMatch(
      /12\.3456789|98\.7654321|made-up-child-token-xyz|Zelda-Parent-Name|Link-Child-Name|child-device-secret|QQQQQQ|ZZZZZZ/
    );
    expect(out).toMatch(/parent created/);
    expect(out).toMatch(/pairing created/);
    expect(out).toMatch(/claim ok/);
    expect(out).toMatch(/claim rejected status=404/);
    expect(out).toMatch(/claim rejected status=429/);
  });

  it('writes no command, header value or token while a preset change is queued, sent and applied', async () => {
    const chunks: string[] = [];
    const grab = (c: unknown) => {
      chunks.push(String(c));
      return true;
    };
    const so = jest.spyOn(process.stdout, 'write').mockImplementation(grab);
    const se = jest.spyOn(process.stderr, 'write').mockImplementation(grab);
    let s: Running | undefined;
    const secrets: string[] = [];
    try {
      s = await startApp({ publicUrl: 'https://family.example.test' });
      const parent = (
        await request(s.url).post('/api/parents').set(bearer(TOKEN)).send({ name: 'Preset-Parent' })
      ).body;
      secrets.push(parent.parentToken);
      const pairing = (
        await request(s.url).post('/api/pairings').set(bearer(parent.parentToken)).send()
      ).body;
      const claim = (
        await request(s.url)
          .post('/api/pairings/claim')
          .send({ code: pairing.code, name: 'Preset-Child' })
      ).body;
      secrets.push(claim.childToken, `Bearer ${claim.childToken}`);
      const queued = await request(s.url)
        .post(`/api/children/${claim.childId}/preset`)
        .set(bearer(parent.parentToken))
        .send({ preset: 'precise' });
      expect(queued.status).toBe(202);
      await request(s.url)
        .post(`/api/children/${claim.childId}/preset`)
        .set(bearer(parent.parentToken))
        .send({ preset: 'secret-bad-preset' });
      const sent = await request(s.url)
        .post('/api/locations')
        .set(bearer(claim.childToken))
        .send({ location: rec() });
      expect(sent.body).toHaveProperty('background_geolocation'); // the secret really is in play
      await request(s.url)
        .post('/api/locations')
        .set(bearer(claim.childToken))
        .send({ location: rec() });
      await request(s.url)
        .post('/api/locations')
        .set(bearer(claim.childToken))
        .set('X-Preset', 'precise')
        .send({ location: rec() });
    } finally {
      await s?.close();
      so.mockRestore();
      se.mockRestore();
    }
    const out = chunks.join('');
    for (const secret of secrets) expect(out).not.toContain(secret);
    expect(out).not.toMatch(
      /setConfig|background_geolocation|Authorization|X-Preset|secret-bad-preset/
    );
    expect(out).not.toMatch(/desiredAccuracy|distanceFilter|Preset-Parent|Preset-Child/);
    expect(out).toMatch(/preset queued/);
    expect(out).toMatch(/preset delivered/);
    expect(out).toMatch(/preset applied/);
  });
});
