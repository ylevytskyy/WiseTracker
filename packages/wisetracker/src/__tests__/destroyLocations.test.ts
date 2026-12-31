import { BackgroundTracking, WiseTrackerError } from '../index';
import native from '../WiseTrackerModule';

jest.mock('../WiseTrackerModule', () => ({
  __esModule: true,
  default: {
    destroyLocations: jest.fn(),
    addListener: jest.fn(() => ({ remove: jest.fn() })),
  },
}));

const mock = native as unknown as Record<string, jest.Mock>;

beforeEach(() => mock.destroyLocations.mockReset());

describe('BackgroundTracking.destroyLocations', () => {
  it('resolves with the number of queued locations the native side deleted', async () => {
    mock.destroyLocations.mockResolvedValueOnce(7);
    await expect(BackgroundTracking.destroyLocations()).resolves.toBe(7);
    expect(mock.destroyLocations).toHaveBeenCalledTimes(1);
    expect(mock.destroyLocations).toHaveBeenCalledWith();
  });

  it('resolves with 0 when nothing was queued', async () => {
    mock.destroyLocations.mockResolvedValueOnce(0);
    await expect(BackgroundTracking.destroyLocations()).resolves.toBe(0);
  });

  it('rejects with a WiseTrackerError when the native deletion fails', async () => {
    mock.destroyLocations.mockRejectedValueOnce({ code: 'UNKNOWN', message: 'disk detail' });
    const error = await BackgroundTracking.destroyLocations().catch((e: unknown) => e);
    expect(error).toBeInstanceOf(WiseTrackerError);
    expect((error as WiseTrackerError).code).toBe('UNKNOWN');
    expect((error as WiseTrackerError).message).not.toContain('disk detail');
  });
});
