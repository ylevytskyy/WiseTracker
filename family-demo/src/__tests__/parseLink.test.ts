import { parseLink, parseServerUrl } from '../setup';

const SETUP = 'wisetracker-family://setup';
const PAIR = 'wisetracker-family://pair';
const TOKEN = 'abc123_-XYZ';

describe('parseLink', () => {
  describe('accepts exactly the valid links', () => {
    const valid: [string, string, { dev: boolean }, object][] = [
      [
        'setup link, https, encoded url',
        `${SETUP}?url=https%3A%2F%2Fdemo.example.com&token=${TOKEN}`,
        { dev: false },
        { kind: 'setup', url: 'https://demo.example.com', token: TOKEN },
      ],
      [
        'pair link, https, url not encoded (as the server prints it)',
        `${PAIR}?url=https://demo.example.com&code=K7M2QX`,
        { dev: false },
        { kind: 'pair', url: 'https://demo.example.com', code: 'K7M2QX' },
      ],
      [
        'pair link with a lower case code and look-alike letters',
        `${PAIR}?url=https://demo.example.com&code=k7m2ql`,
        { dev: false },
        { kind: 'pair', url: 'https://demo.example.com', code: 'K7M2Q1' },
      ],
      [
        'pair link, https, url encoded',
        `${PAIR}?url=https%3A%2F%2Fdemo.example.com&code=K7M2QX`,
        { dev: false },
        { kind: 'pair', url: 'https://demo.example.com', code: 'K7M2QX' },
      ],
      [
        'setup link, https, url not encoded',
        `${SETUP}?url=https://demo.example.com&token=${TOKEN}`,
        { dev: false },
        { kind: 'setup', url: 'https://demo.example.com', token: TOKEN },
      ],
      [
        'trailing slash on the url is dropped',
        `${PAIR}?code=K7M2QX&url=https%3A%2F%2Fexample.org%2F`,
        { dev: false },
        { kind: 'pair', url: 'https://example.org', code: 'K7M2QX' },
      ],
      [
        'https with a port',
        `${SETUP}?url=https%3A%2F%2Fexample.org%3A8443&token=${TOKEN}`,
        { dev: false },
        { kind: 'setup', url: 'https://example.org:8443', token: TOKEN },
      ],
      [
        'http to localhost in Debug',
        `${SETUP}?url=http%3A%2F%2Flocalhost%3A8791&token=${TOKEN}`,
        { dev: true },
        { kind: 'setup', url: 'http://localhost:8791', token: TOKEN },
      ],
      [
        'http to 127.0.0.1 in Debug',
        `${PAIR}?url=http://127.0.0.1:8791&code=K7M2QX`,
        { dev: true },
        { kind: 'pair', url: 'http://127.0.0.1:8791', code: 'K7M2QX' },
      ],
      [
        'http to the emulator host alias 10.0.2.2 in Debug',
        `${PAIR}?url=http://10.0.2.2:8791&code=K7M2QX`,
        { dev: true },
        { kind: 'pair', url: 'http://10.0.2.2:8791', code: 'K7M2QX' },
      ],
      [
        'http to a 192.168 LAN address in Debug',
        `${PAIR}?url=http://192.168.1.20:8791&code=K7M2QX`,
        { dev: true },
        { kind: 'pair', url: 'http://192.168.1.20:8791', code: 'K7M2QX' },
      ],
      [
        'http to a 172.16 LAN address in Debug',
        `${PAIR}?url=http://172.31.255.1:8791&code=K7M2QX`,
        { dev: true },
        { kind: 'pair', url: 'http://172.31.255.1:8791', code: 'K7M2QX' },
      ],
      [
        'http to a 10.x LAN address in Debug',
        `${PAIR}?url=http://10.20.30.40:8791&code=K7M2QX`,
        { dev: true },
        { kind: 'pair', url: 'http://10.20.30.40:8791', code: 'K7M2QX' },
      ],
    ];
    it.each(valid)('%s', (_name, link, options, expected) => {
      expect(parseLink(link, options)).toEqual(expected);
    });
  });

  describe('rejects everything else', () => {
    const invalid: [string, string, { dev: boolean }][] = [
      [
        'wrong scheme',
        `https://demo.example.com/pair?url=https://x.org&code=K7M2QX`,
        { dev: true },
      ],
      [
        'another app scheme',
        `wisetrackerexample://pair?url=https://x.org&code=K7M2QX`,
        { dev: true },
      ],
      ['unknown action', `wisetracker-family://claim?url=https://x.org&code=K7M2QX`, { dev: true }],
      ['pair link without url', `${PAIR}?code=K7M2QX`, { dev: true }],
      ['pair link without code', `${PAIR}?url=https://x.org`, { dev: true }],
      ['setup link without token', `${SETUP}?url=https://x.org`, { dev: true }],
      ['setup link with an empty token', `${SETUP}?url=https://x.org&token=`, { dev: true }],
      ['setup link without url', `${SETUP}?token=${TOKEN}`, { dev: true }],
      ['pair code of the wrong length', `${PAIR}?url=https://x.org&code=K7M2Q`, { dev: true }],
      [
        'pair code with a letter Crockford does not use',
        `${PAIR}?url=https://x.org&code=K7M2QU`,
        { dev: true },
      ],
      ['no query at all', PAIR, { dev: true }],
      ['empty string', '', { dev: true }],
      [
        'http to a public host in Debug',
        `${PAIR}?url=http://example.org&code=K7M2QX`,
        { dev: true },
      ],
      [
        'http to a public host in Release',
        `${PAIR}?url=http://example.org&code=K7M2QX`,
        { dev: false },
      ],
      [
        'http to localhost in Release',
        `${PAIR}?url=http://localhost:8791&code=K7M2QX`,
        { dev: false },
      ],
      [
        'http to a LAN address in Release',
        `${PAIR}?url=http://192.168.1.20:8791&code=K7M2QX`,
        { dev: false },
      ],
      [
        'http to 172.32.x (not private) in Debug',
        `${PAIR}?url=http://172.32.0.1&code=K7M2QX`,
        { dev: true },
      ],
      [
        'http host that only starts like localhost',
        `${PAIR}?url=http://localhost.evil.org&code=K7M2QX`,
        { dev: true },
      ],
      [
        'http host that only starts like a LAN address',
        `${PAIR}?url=http://192.168.1.20.evil.org&code=K7M2QX`,
        { dev: true },
      ],
      ['other url scheme', `${PAIR}?url=ftp://x.org&code=K7M2QX`, { dev: true }],
      ['url with credentials', `${PAIR}?url=https://user:pw@x.org&code=K7M2QX`, { dev: true }],
      ['url with a path', `${PAIR}?url=https://x.org/api&code=K7M2QX`, { dev: true }],
      ['url with a query', `${PAIR}?url=https%3A%2F%2Fx.org%3Fa%3Db&code=K7M2QX`, { dev: true }],
      ['url that is not a url', `${PAIR}?url=not-a-url&code=K7M2QX`, { dev: true }],
    ];
    it.each(invalid)('%s', (_name, link, options) => {
      expect(parseLink(link, options)).toBeNull();
    });
  });
});

describe('private hosts in Debug builds', () => {
  it.each([
    'http://10.0.0.1:8791',
    'http://10.0.2.2:8791',
    'http://192.168.1.5',
    'http://172.16.0.1',
    'http://172.31.255.255',
    'http://127.0.0.1',
    'http://localhost:8791',
  ])('accepts %s', (url) => {
    expect(parseServerUrl(url, true)).toBe(url);
  });
  it.each([
    'http://010.0.0.1:8791',
    'http://10.00.0.1',
    'http://192.168.01.5',
    'http://172.016.0.1',
    'http://127.0.0.01',
    'http://0127.0.0.1',
    'http://10.0.0.256',
    'http://172.32.0.1',
    'http://11.0.0.1',
  ])('rejects %s', (url) => {
    expect(parseServerUrl(url, true)).toBeNull();
  });
});
