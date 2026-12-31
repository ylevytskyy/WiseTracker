import { builtInServer } from '../setup';

describe('server built into the app at build time', () => {
  const URL_FLAG = 'EXPO_PUBLIC_WT_SERVER_URL';
  const TOKEN_FLAG = 'EXPO_PUBLIC_WT_DEMO_TOKEN';
  const saved = { url: process.env[URL_FLAG], token: process.env[TOKEN_FLAG] };
  const restore = (flag: string, value: string | undefined) => {
    if (value === undefined) delete process.env[flag];
    else process.env[flag] = value;
  };
  afterEach(() => {
    restore(URL_FLAG, saved.url);
    restore(TOKEN_FLAG, saved.token);
  });

  it('gives the address and demo token when both are built in', () => {
    process.env[URL_FLAG] = 'https://demo.example.com/';
    process.env[TOKEN_FLAG] = ' built-in-demo-token ';
    expect(builtInServer(false)).toEqual({
      url: 'https://demo.example.com',
      token: 'built-in-demo-token',
    });
  });

  it.each([
    [undefined, 'tok'],
    ['https://demo.example.com', undefined],
    ['https://demo.example.com', '  '],
    ['', 'tok'],
  ])('has none when the address is %j and the token is %j', (url, token) => {
    restore(URL_FLAG, url);
    restore(TOKEN_FLAG, token);
    expect(builtInServer(false)).toBeNull();
  });

  it('has none when the address is plain http in a release build', () => {
    process.env[URL_FLAG] = 'http://192.168.1.5:3000';
    process.env[TOKEN_FLAG] = 'tok';
    expect(builtInServer(false)).toBeNull();
  });
});
