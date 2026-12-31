import { BackgroundTracking, WiseTrackerError } from '../index';
import native from '../WiseTrackerModule';

jest.mock('../WiseTrackerModule', () => ({
  __esModule: true,
  default: {
    sync: jest.fn(),
    addListener: jest.fn(() => ({ remove: jest.fn() })),
  },
}));

const mock = native as unknown as Record<string, jest.Mock>;

beforeEach(() => mock.sync.mockReset());

async function caught(p: Promise<unknown>): Promise<WiseTrackerError & { status?: number }> {
  try {
    await p;
  } catch (e) {
    return e as WiseTrackerError & { status?: number };
  }
  throw new Error('expected rejection');
}

describe('BackgroundTracking.sync', () => {
  it('resolves with the uploaded rows in upload order', async () => {
    const rows = [{ uuid: 'a' }, { uuid: 'b' }];
    mock.sync.mockResolvedValueOnce(rows);
    await expect(BackgroundTracking.sync()).resolves.toEqual(rows);
    expect(mock.sync).toHaveBeenCalledTimes(1);
  });

  it('rejects with NO_URL when the native side reports a blank URL', async () => {
    mock.sync.mockRejectedValueOnce({ code: 'NO_URL', message: 'secret detail' });
    const e = await caught(BackgroundTracking.sync());
    expect(e).toBeInstanceOf(WiseTrackerError);
    expect(e.code).toBe('NO_URL');
    expect(e.message).not.toContain('secret');
  });

  it.each([
    ['top-level status', { code: 'SYNC_FAILED', status: 500 }, 500],
    ['userInfo status (iOS)', { code: 'SYNC_FAILED', userInfo: { status: 401 } }, 401],
    ['extra status (Android)', { code: 'SYNC_FAILED', extra: { status: 302 } }, 302],
    ['numeric string status', { code: 'SYNC_FAILED', userInfo: { status: '503' } }, 503],
    ['zero for network failure', { code: 'SYNC_FAILED', status: 0 }, 0],
  ])('rejects with SYNC_FAILED carrying the status (%s)', async (_n, err, status) => {
    mock.sync.mockRejectedValueOnce(err);
    const e = await caught(BackgroundTracking.sync());
    expect(e.code).toBe('SYNC_FAILED');
    expect(e.status).toBe(status);
  });

  it.each([
    ['Android message', { code: 'SYNC_FAILED', message: 'status=503' }, 503],
    [
      'iOS message',
      { code: 'SYNC_FAILED', message: 'WiseTracker error SYNC_FAILED status=401.' },
      401,
    ],
    ['status 0 in the message', { code: 'SYNC_FAILED', message: 'status=0' }, 0],
    [
      'structured status wins over the message',
      { code: 'SYNC_FAILED', status: 500, message: 'status=401' },
      500,
    ],
  ])('reads the status from the message text (%s)', async (_n, err, status) => {
    mock.sync.mockRejectedValueOnce(err);
    expect((await caught(BackgroundTracking.sync())).status).toBe(status);
  });

  it('ignores a message without a status', async () => {
    mock.sync.mockRejectedValueOnce({ code: 'SYNC_FAILED', message: 'upload did not complete' });
    expect((await caught(BackgroundTracking.sync())).status).toBe(0);
  });

  it('defaults the SYNC_FAILED status to 0 when the native error carries none', async () => {
    mock.sync.mockRejectedValueOnce({ code: 'SYNC_FAILED' });
    expect((await caught(BackgroundTracking.sync())).status).toBe(0);
  });

  it('maps other native failures to UNKNOWN', async () => {
    mock.sync.mockRejectedValueOnce(new Error('boom'));
    expect((await caught(BackgroundTracking.sync())).code).toBe('UNKNOWN');
  });
});
