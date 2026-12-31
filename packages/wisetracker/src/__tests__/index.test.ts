import { getLibraryVersion } from '../index';

jest.mock('../WiseTrackerModule', () => ({
  __esModule: true,
  default: { getLibraryVersion: () => '0.0.1-test' },
}));

describe('getLibraryVersion', () => {
  it('returns the native module value', () => {
    expect(getLibraryVersion()).toBe('0.0.1-test');
  });
});
