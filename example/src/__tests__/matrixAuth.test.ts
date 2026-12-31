import { authorizationConfig, compareTokens, summarizeAuthorizationEvent } from '../matrixAuth';

describe('authorizationConfig', () => {
  it('builds the authorization group from the command, keeping only known keys', () => {
    expect(
      authorizationConfig({
        accessToken: 'a',
        refreshToken: 'r',
        refreshUrl: 'http://x/refresh',
        refreshPayload: { t: '{refreshToken}' },
        expires: 5,
        junk: 1,
      })
    ).toEqual({
      authorization: {
        accessToken: 'a',
        refreshToken: 'r',
        refreshUrl: 'http://x/refresh',
        refreshPayload: { t: '{refreshToken}' },
        expires: 5,
      },
    });
  });

  it('passes an empty object for refreshHeaders through (it means no headers)', () => {
    expect(authorizationConfig({ refreshHeaders: {} })).toEqual({
      authorization: { refreshHeaders: {} },
    });
  });
});

describe('compareTokens', () => {
  it('reports only booleans, never the token values', () => {
    const state = { authorization: { accessToken: 'secret-a', refreshToken: 'secret-r' } };
    const r = compareTokens(state, { accessToken: 'secret-a', refreshToken: 'other' });
    expect(r).toEqual({ found: true, accessMatches: true, refreshMatches: false });
    expect(JSON.stringify(r)).not.toContain('secret');
  });

  it('finds flat alias keys too', () => {
    expect(compareTokens({ accessToken: 'a' }, { accessToken: 'a' })).toEqual({
      found: true,
      accessMatches: true,
      refreshMatches: false,
    });
  });

  it('says found:false when the state exposes no token', () => {
    expect(compareTokens({ enabled: true }, { accessToken: 'a' })).toEqual({
      found: false,
      accessMatches: false,
      refreshMatches: false,
    });
  });
});

describe('summarizeAuthorizationEvent', () => {
  it('keeps success, status and error and drops the response', () => {
    expect(
      summarizeAuthorizationEvent({ success: true, status: 200, response: { access_token: 'x' } })
    ).toEqual({ success: true, status: 200 });
    expect(
      summarizeAuthorizationEvent({ success: false, status: 0, error: 'REDIRECT_REFUSED' })
    ).toEqual({ success: false, status: 0, error: 'REDIRECT_REFUSED' });
  });
});
