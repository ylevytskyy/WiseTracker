import { BackgroundTracking } from 'wisetracker';

import { childPorts } from '../childPorts';
import type { Session } from '../setup';

const mockDebugQueue = jest.fn();
jest.mock('expo', () => ({
  requireNativeModule: jest.fn(() => ({ debugQueue: mockDebugQueue })),
}));
jest.mock('wisetracker', () => ({
  BackgroundTracking: { destroyLocations: jest.fn() },
  requestAccess: jest.fn(),
}));
jest.mock('../childFlags', () => ({ flagStore: jest.fn(() => ({})) }));
jest.mock('../access', () => ({ readAccess: jest.fn() }));
jest.mock('../api', () => ({ pauseSharing: jest.fn(), resumeSharing: jest.fn() }));

const destroyLocations = BackgroundTracking.destroyLocations as jest.Mock;
const session: Extract<Session, { role: 'child' }> = {
  role: 'child',
  url: 'http://localhost:8791',
  childToken: 'ct',
  childId: 'c1',
  parentName: 'Alex',
};

beforeEach(() => {
  destroyLocations.mockReset();
  mockDebugQueue.mockReset();
});

describe('childPorts clearQueue', () => {
  it('deletes the queued locations through the public engine call, which works in a Release build', async () => {
    destroyLocations.mockResolvedValueOnce(3);
    await expect(childPorts(session).clearQueue()).resolves.toBeUndefined();
    expect(destroyLocations).toHaveBeenCalledTimes(1);
    expect(mockDebugQueue).not.toHaveBeenCalled();
  });

  it('rejects when the engine cannot delete, so Reset keeps the pairing', async () => {
    destroyLocations.mockRejectedValueOnce(new Error('disk'));
    await expect(childPorts(session).clearQueue()).rejects.toThrow('disk');
  });
});
