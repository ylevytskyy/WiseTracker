import { Platform } from 'react-native';

import {
  addListener,
  endJourney,
  getLocations,
  getStatus,
  isIgnoringBatteryOptimizations,
  requestAccess,
  requestIgnoreBatteryOptimizations,
  resumeJourney,
  startJourney,
  WiseTrackerError,
} from '../index';
import native from '../WiseTrackerModule';
import type { SavedLocation } from '../types';

jest.mock('../WiseTrackerModule', () => ({
  __esModule: true,
  default: {
    getLibraryVersion: jest.fn(() => '0.0.1-test'),
    requestAccess: jest.fn(),
    isIgnoringBatteryOptimizations: jest.fn(),
    requestIgnoreBatteryOptimizations: jest.fn(),
    startJourney: jest.fn(),
    endJourney: jest.fn(),
    resumeJourney: jest.fn(),
    getStatus: jest.fn(),
    getLocations: jest.fn(),
    addListener: jest.fn(),
  },
}));

const mock = native as unknown as Record<string, jest.Mock>;

const status = {
  id: 'j1',
  owner: 'u1',
  status: 'active',
  mode: 'full',
  pauseReason: null,
  needsResume: false,
  offers: ['end'],
  startedAtMs: 1000,
  deadlineMs: 61000,
  lastLocationAtMs: null,
  gaps: [],
  savedCount: 0,
  endReason: null,
};

const LAT = 51.123456;
const LON = -0.987654;

const CODES = [
  'ALREADY_ACTIVE',
  'ID_CONFLICT',
  'INVALID_TIME_LIMIT',
  'NOT_FOUND',
  'NO_SPACE',
  'ACCESS_DENIED',
  'DEV_TIME_SOURCE_IN_RELEASE',
  'START_FAILED',
  'END_FAILED',
  'NOT_RESUMABLE',
  'STORE_UNREADABLE',
  'STORE_UNAVAILABLE',
] as const;

function nativeError(code: string, message = 'native failure') {
  return Object.assign(new Error(message), { code });
}

async function caught(p: Promise<unknown>): Promise<WiseTrackerError> {
  try {
    await p;
  } catch (e) {
    return e as WiseTrackerError;
  }
  throw new Error('expected rejection');
}

beforeEach(() => {
  Object.values(mock).forEach((f) => f.mockReset());
});

describe('successful calls', () => {
  it('requestAccess returns the access state', async () => {
    mock.requestAccess.mockResolvedValue({ level: 'always', precise: true });
    await expect(requestAccess('always')).resolves.toEqual({ level: 'always', precise: true });
    expect(mock.requestAccess).toHaveBeenCalledWith('always');
  });

  it('asks about battery limits on Android only', async () => {
    const os = jest.replaceProperty(Platform, 'OS', 'android');
    mock.isIgnoringBatteryOptimizations.mockResolvedValue(false);
    mock.requestIgnoreBatteryOptimizations.mockResolvedValue(true);
    await expect(isIgnoringBatteryOptimizations()).resolves.toBe(false);
    await expect(requestIgnoreBatteryOptimizations()).resolves.toBe(true);
    os.replaceValue('ios');
    await expect(isIgnoringBatteryOptimizations()).resolves.toBe(true);
    await expect(requestIgnoreBatteryOptimizations()).resolves.toBe(false);
    expect(mock.requestIgnoreBatteryOptimizations).toHaveBeenCalledTimes(1);
    os.restore();
  });

  it('startJourney passes id, owner and limit and returns the status', async () => {
    mock.startJourney.mockResolvedValue(status);
    await expect(startJourney({ id: 'j1', owner: 'u1', timeLimitMs: 60000 })).resolves.toEqual(
      status
    );
    expect(mock.startJourney).toHaveBeenCalledWith({ id: 'j1', owner: 'u1', timeLimitMs: 60000 });
  });

  it('endJourney returns the status', async () => {
    mock.endJourney.mockResolvedValue({ ...status, status: 'ended' });
    await expect(endJourney('j1')).resolves.toMatchObject({ status: 'ended' });
    expect(mock.endJourney).toHaveBeenCalledWith('j1');
  });

  it('resumeJourney returns the status', async () => {
    mock.resumeJourney.mockResolvedValue(status);
    await expect(resumeJourney('j1')).resolves.toEqual(status);
    expect(mock.resumeJourney).toHaveBeenCalledWith('j1');
  });

  it('getStatus returns the status, or null when there is no journey', async () => {
    mock.getStatus.mockResolvedValueOnce(status).mockResolvedValueOnce(null);
    await expect(getStatus()).resolves.toEqual(status);
    await expect(getStatus()).resolves.toBeNull();
  });

  it('getLocations returns the saved locations for the owner', async () => {
    const saved: SavedLocation[] = [
      { id: 'u-1', journeyId: 'j1', recordedAtMs: 2000, latitude: LAT, longitude: LON },
    ];
    mock.getLocations.mockResolvedValue(saved);
    await expect(getLocations({ journeyId: 'j1', owner: 'u1' })).resolves.toEqual(saved);
    expect(mock.getLocations).toHaveBeenCalledWith({ journeyId: 'j1', owner: 'u1' });
  });
});

describe('error mapping', () => {
  it.each(CODES)('maps native code %s to a WiseTrackerError with that code', async (code) => {
    mock.startJourney.mockRejectedValue(nativeError(code));
    const e = await caught(startJourney({ id: 'j1', owner: 'u1', timeLimitMs: 1000 }));
    expect(e).toBeInstanceOf(WiseTrackerError);
    expect(e).toBeInstanceOf(Error);
    expect(e.code).toBe(code);
  });

  it('maps an unknown native code to UNKNOWN', async () => {
    mock.endJourney.mockRejectedValue(nativeError('SOMETHING_NEW'));
    expect((await caught(endJourney('j1'))).code).toBe('UNKNOWN');
  });

  it('maps an error without a code to UNKNOWN', async () => {
    mock.getStatus.mockRejectedValue(new Error('boom'));
    expect((await caught(getStatus())).code).toBe('UNKNOWN');
  });

  it('maps a non-Error rejection to UNKNOWN', async () => {
    mock.resumeJourney.mockRejectedValue('weird');
    expect((await caught(resumeJourney('j1'))).code).toBe('UNKNOWN');
  });

  it('maps errors from every async call', async () => {
    mock.requestAccess.mockRejectedValue(nativeError('ACCESS_DENIED'));
    mock.getLocations.mockRejectedValue(nativeError('STORE_UNREADABLE'));
    expect((await caught(requestAccess('always'))).code).toBe('ACCESS_DENIED');
    expect((await caught(getLocations({ journeyId: 'j', owner: 'o' }))).code).toBe(
      'STORE_UNREADABLE'
    );
  });

  it('never copies a native message containing coordinates into the error', async () => {
    mock.startJourney.mockRejectedValue(
      nativeError('START_FAILED', `failed at ${LAT},${LON} lat=${LAT} lon=${LON}`)
    );
    const e = await caught(startJourney({ id: 'j1', owner: 'u1', timeLimitMs: 1000 }));
    const text = `${e.message} ${e.stack ?? ''} ${JSON.stringify(e)} ${String(e)}`;
    expect(text).not.toContain(String(LAT));
    expect(text).not.toContain(String(LON));
    expect(e.message.length).toBeGreaterThan(0);
  });
});

describe('input validation', () => {
  const bad: [string, () => Promise<unknown>][] = [
    ['empty id on start', () => startJourney({ id: '', owner: 'u', timeLimitMs: 1000 })],
    ['blank owner on start', () => startJourney({ id: 'j', owner: '  ', timeLimitMs: 1000 })],
    ['empty id on end', () => endJourney('')],
    ['empty id on resume', () => resumeJourney('')],
    ['empty journeyId on read', () => getLocations({ journeyId: '', owner: 'u' })],
    ['empty owner on read', () => getLocations({ journeyId: 'j', owner: '' })],
    ['bad access level', () => requestAccess('sometimes' as never)],
  ];

  it.each(bad)('rejects %s before calling native', async (_name, call) => {
    const e = await caught(call());
    expect(e).toBeInstanceOf(WiseTrackerError);
    expect(e.code).toBe('INVALID_ARGUMENT');
    Object.values(mock).forEach((f) => expect(f).not.toHaveBeenCalled());
  });

  it.each([0, -5, 1.5, NaN, Infinity])(
    'rejects time limit %p with INVALID_TIME_LIMIT before calling native',
    async (timeLimitMs) => {
      const e = await caught(startJourney({ id: 'j', owner: 'u', timeLimitMs }));
      expect(e).toBeInstanceOf(WiseTrackerError);
      expect(e.code).toBe('INVALID_TIME_LIMIT');
      Object.values(mock).forEach((fn) => expect(fn).not.toHaveBeenCalled());
    }
  );
});

describe('listeners', () => {
  it('subscribes to the native event and remove unsubscribes', () => {
    const remove = jest.fn();
    mock.addListener.mockReturnValue({ remove });
    const cb = jest.fn();
    const sub = addListener('status', cb);
    expect(mock.addListener).toHaveBeenCalledWith('status', expect.any(Function));
    sub.remove();
    expect(remove).toHaveBeenCalledTimes(1);
  });

  it.each(['status', 'gap', 'delayed', 'error'] as const)('delivers %s payloads', (event) => {
    mock.addListener.mockImplementation((_e: string, fn: (p: unknown) => void) => {
      fn({ journeyId: 'j1', n: 1 });
      return { remove: jest.fn() };
    });
    const cb = jest.fn();
    addListener(event, cb);
    expect(cb).toHaveBeenCalledWith({ journeyId: 'j1', n: 1 });
  });

  it('delivers only count, recorded time and age for location events', () => {
    mock.addListener.mockImplementation((_e: string, fn: (p: unknown) => void) => {
      fn({
        journeyId: 'j1',
        count: 3,
        recordedAtMs: 5000,
        ageMs: 120,
        latitude: LAT,
        longitude: LON,
      });
      return { remove: jest.fn() };
    });
    const cb = jest.fn();
    addListener('location', cb);
    expect(cb).toHaveBeenCalledWith({ journeyId: 'j1', count: 3, recordedAtMs: 5000, ageMs: 120 });
    expect(JSON.stringify(cb.mock.calls)).not.toContain(String(LAT));
  });

  it('rejects an unknown event name and a non-function callback', () => {
    expect(() => addListener('bogus' as never, jest.fn())).toThrow(WiseTrackerError);
    expect(() => addListener('status', 'x' as never)).toThrow(WiseTrackerError);
    expect(mock.addListener).not.toHaveBeenCalled();
  });
});

describe('no coordinates in console output', () => {
  it('writes nothing to the console across success and failure paths', async () => {
    const spies = (['log', 'info', 'warn', 'error', 'debug'] as const).map((m) =>
      jest.spyOn(console, m).mockImplementation(() => {})
    );
    mock.getLocations.mockResolvedValueOnce([
      { id: 'u-2', journeyId: 'j', recordedAtMs: 1, latitude: LAT, longitude: LON },
    ]);
    await getLocations({ journeyId: 'j', owner: 'o' });
    mock.startJourney.mockRejectedValue(nativeError('START_FAILED', `${LAT} ${LON}`));
    await caught(startJourney({ id: 'j', owner: 'o', timeLimitMs: 1000 }));
    const out = spies
      .flatMap((s) => s.mock.calls)
      .flat()
      .join(' ');
    expect(out).not.toContain(String(LAT));
    expect(out).not.toContain(String(LON));
    spies.forEach((s) => s.mockRestore());
  });
});
