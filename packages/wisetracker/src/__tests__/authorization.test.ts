import { BackgroundTracking } from '../index';
import type {
  AuthorizationConfig,
  AuthorizationEvent,
  AuthorizationErrorCode,
  TrackingConfig,
} from '../index';
import native from '../WiseTrackerModule';

let nativeEventHandler: ((event: { name: string; payload: { value: unknown } }) => void) | null =
  null;

jest.mock('../WiseTrackerModule', () => ({
  __esModule: true,
  default: {
    setConfig: jest.fn(),
    addListener: jest.fn((event: string, fn: (p: unknown) => void) => {
      if (event === 'nativeEvent') nativeEventHandler = fn as typeof nativeEventHandler;
      return { remove: jest.fn() };
    }),
  },
}));

const mock = native as unknown as Record<string, jest.Mock>;

function emit(value: unknown): void {
  nativeEventHandler?.({ name: 'authorization', payload: { value } });
}

describe('authorization config group', () => {
  it('is passed to the native setConfig as given', async () => {
    const authorization: AuthorizationConfig = {
      strategy: 'JWT',
      accessToken: 'a',
      refreshToken: 'r',
      refreshUrl: 'https://example.invalid/refresh',
      refreshPayload: { refresh_token: 'Bearer {refreshToken}' },
      refreshHeaders: { 'Content-Type': 'application/json' },
      expires: -1,
    };
    const config: TrackingConfig = { authorization };
    mock.setConfig.mockResolvedValueOnce({});
    await BackgroundTracking.setConfig(config);
    expect(mock.setConfig).toHaveBeenCalledWith({ authorization });
  });

  it('types the strategy as JWT or SAS only', () => {
    const ok: AuthorizationConfig = { strategy: 'SAS' };
    expect(ok.strategy).toBe('SAS');
    // @ts-expect-error an unknown strategy is a type error
    const bad: AuthorizationConfig = { strategy: 'OAUTH' };
    expect(bad).toBeDefined();
  });

  it('types the string maps and the expiry', () => {
    // @ts-expect-error refreshPayload values are strings
    const a: AuthorizationConfig = { refreshPayload: { n: 1 } };
    // @ts-expect-error refreshHeaders values are strings
    const b: AuthorizationConfig = { refreshHeaders: { h: true } };
    // @ts-expect-error expires is a number of Unix seconds
    const c: AuthorizationConfig = { expires: '1700000000' };
    expect([a, b, c]).toHaveLength(3);
  });

  it('types the group inside TrackingConfig', () => {
    // @ts-expect-error accessToken must be a string
    const c: TrackingConfig = { authorization: { accessToken: 5 } };
    expect(c).toBeDefined();
  });
});

describe('authorization event', () => {
  it('delivers a typed success payload', () => {
    const seen: AuthorizationEvent[] = [];
    BackgroundTracking.onAuthorization((e) => seen.push(e));
    emit({ success: true, status: 200, response: { access_token: '[REDACTED]' } });
    expect(seen).toEqual([
      { success: true, status: 200, response: { access_token: '[REDACTED]' } },
    ]);
    const first = seen[0];
    const status: number = first.status;
    const ok: boolean = first.success;
    expect([status, ok]).toEqual([200, true]);
  });

  it('allows a response that is not a JSON object (an array or a string)', () => {
    const asArray: AuthorizationEvent = { success: true, status: 200, response: ['[REDACTED]'] };
    const asString: AuthorizationEvent = { success: true, status: 200, response: 'ok' };
    expect([asArray.response, asString.response]).toEqual([['[REDACTED]'], 'ok']);
  });

  it('delivers a typed failure payload with an error code', () => {
    const codes: (string | undefined)[] = [];
    BackgroundTracking.onAuthorization((e) => {
      const code: AuthorizationErrorCode | string | undefined = e.error;
      codes.push(code);
    });
    emit({ success: false, status: 401, error: 'HTTP_401' });
    emit({ success: false, status: 0, error: 'NETWORK' });
    expect(codes).toEqual(['HTTP_401', 'NETWORK']);
  });

  it('error codes are the documented set', () => {
    const codes: AuthorizationErrorCode[] = ['NO_TOKEN', 'NETWORK', 'REDIRECT_REFUSED', 'HTTP_401'];
    expect(codes).toHaveLength(4);
    // @ts-expect-error not a documented code
    const bad: AuthorizationErrorCode = 'BOOM';
    expect(bad).toBeDefined();
  });
});
