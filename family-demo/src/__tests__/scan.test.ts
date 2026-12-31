import { handleScan } from '../scan';

const PAIR = 'wisetracker-family://pair?url=https%3A%2F%2Fh.example&code=K7M2QX';
const SETUP = 'wisetracker-family://setup?url=https%3A%2F%2Fh.example&token=abc123';

describe('a scanned QR code', () => {
  it('gives the pair link to the pairing screen', () => {
    expect(handleScan(PAIR, 'pair', false)).toEqual({
      ok: true,
      link: { kind: 'pair', url: 'https://h.example', code: 'K7M2QX' },
    });
  });
  it('gives the setup link to the parent setup screen', () => {
    expect(handleScan(SETUP, 'setup', false)).toEqual({
      ok: true,
      link: { kind: 'setup', url: 'https://h.example', token: 'abc123' },
    });
  });
  it('says so when a setup QR is scanned on the pairing screen, and the other way round', () => {
    const a = handleScan(SETUP, 'pair', false);
    expect(a.ok === false && a.message).toMatch(/setup/i);
    const b = handleScan(PAIR, 'setup', false);
    expect(b.ok === false && b.message).toMatch(/pairing/i);
  });
  it.each([
    'https://example.com',
    'hello',
    '',
    'wisetracker-family://pair?url=http://evil.example&code=K7M2QX',
  ])('refuses %j without echoing it', (data) => {
    const r = handleScan(data, 'pair', false);
    expect(r.ok).toBe(false);
    expect(JSON.stringify(r)).not.toContain('evil.example');
  });
});
