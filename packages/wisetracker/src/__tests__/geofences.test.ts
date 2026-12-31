import { BackgroundTracking, WiseTrackerError } from '../index';
import type { Geofence, GeofenceEvent, LocationFilterEvent, StoredGeofence } from '../index';
import native from '../WiseTrackerModule';

jest.mock('../WiseTrackerModule', () => ({
  __esModule: true,
  default: {
    addListener: jest.fn(() => ({ remove: jest.fn() })),
    addGeofence: jest.fn(),
    addGeofences: jest.fn(),
    removeGeofence: jest.fn(),
    removeGeofences: jest.fn(),
    removeAllGeofences: jest.fn(),
    getGeofences: jest.fn(),
    getGeofence: jest.fn(),
    geofenceExists: jest.fn(),
  },
}));

const mock = native as unknown as Record<string, jest.Mock>;

const fence: Geofence = {
  identifier: 'home',
  latitude: 50.45,
  longitude: 30.52,
  radius: 200,
  notifyOnEntry: true,
  extras: { a: 1 },
};
const stored: StoredGeofence = { ...fence, entryState: 0, hits: 0, stateUpdatedAt: null };

beforeEach(() => {
  Object.values(mock).forEach((fn) => fn.mockReset());
});

describe('geofence methods', () => {
  it('addGeofence calls native and resolves its value', async () => {
    mock.addGeofence.mockResolvedValue(true);
    await expect(BackgroundTracking.addGeofence(fence)).resolves.toBe(true);
    expect(mock.addGeofence).toHaveBeenCalledWith(fence);
  });

  it('addGeofences calls native and resolves its value', async () => {
    mock.addGeofences.mockResolvedValue(true);
    await expect(BackgroundTracking.addGeofences([fence])).resolves.toBe(true);
    expect(mock.addGeofences).toHaveBeenCalledWith([fence]);
  });

  it('removeGeofence calls native and resolves its value', async () => {
    mock.removeGeofence.mockResolvedValue(true);
    await expect(BackgroundTracking.removeGeofence('home')).resolves.toBe(true);
    expect(mock.removeGeofence).toHaveBeenCalledWith('home');
  });

  it('getGeofences returns the stored list', async () => {
    mock.getGeofences.mockResolvedValue([stored]);
    await expect(BackgroundTracking.getGeofences()).resolves.toEqual([stored]);
    expect(mock.getGeofences).toHaveBeenCalledWith();
  });

  it('getGeofence returns the stored geofence', async () => {
    mock.getGeofence.mockResolvedValue(stored);
    await expect(BackgroundTracking.getGeofence('home')).resolves.toEqual(stored);
    expect(mock.getGeofence).toHaveBeenCalledWith('home');
  });

  it('geofenceExists returns the boolean', async () => {
    mock.geofenceExists.mockResolvedValue(false);
    await expect(BackgroundTracking.geofenceExists('x')).resolves.toBe(false);
    expect(mock.geofenceExists).toHaveBeenCalledWith('x');
  });
});

describe('removeGeofences semantics', () => {
  it.each([[undefined], [null]])('%p removes all via removeAllGeofences', async (arg) => {
    mock.removeAllGeofences.mockResolvedValue(true);
    await expect(BackgroundTracking.removeGeofences(arg)).resolves.toBe(true);
    expect(mock.removeAllGeofences).toHaveBeenCalledTimes(1);
    expect(mock.removeGeofences).not.toHaveBeenCalled();
  });

  it('no argument removes all', async () => {
    mock.removeAllGeofences.mockResolvedValue(true);
    await BackgroundTracking.removeGeofences();
    expect(mock.removeAllGeofences).toHaveBeenCalledTimes(1);
    expect(mock.removeGeofences).not.toHaveBeenCalled();
  });

  it('[] calls native removeGeofences with [] and never removeAllGeofences', async () => {
    mock.removeGeofences.mockResolvedValue(true);
    await BackgroundTracking.removeGeofences([]);
    expect(mock.removeGeofences).toHaveBeenCalledWith([]);
    expect(mock.removeAllGeofences).not.toHaveBeenCalled();
  });

  it('passes a copy of the array', async () => {
    mock.removeGeofences.mockResolvedValue(true);
    const ids = ['a', 'b'];
    const promise = BackgroundTracking.removeGeofences(ids);
    ids.push('c');
    await promise;
    const sent = mock.removeGeofences.mock.calls[0][0] as string[];
    expect(sent).toEqual(['a', 'b']);
    expect(sent).not.toBe(ids);
  });
});

describe('geofence error propagation', () => {
  const calls: [string, () => Promise<unknown>][] = [
    ['addGeofence', () => BackgroundTracking.addGeofence(fence)],
    ['addGeofences', () => BackgroundTracking.addGeofences([fence])],
    ['removeGeofence', () => BackgroundTracking.removeGeofence('x')],
    ['removeGeofences', () => BackgroundTracking.removeGeofences(['x'])],
    ['removeAllGeofences', () => BackgroundTracking.removeGeofences()],
    ['getGeofences', () => BackgroundTracking.getGeofences()],
    ['getGeofence', () => BackgroundTracking.getGeofence('x')],
    ['geofenceExists', () => BackgroundTracking.geofenceExists('x')],
  ];

  it.each(calls)('%s maps INVALID_ARGUMENT and NOT_FOUND', async (name, call) => {
    for (const code of ['INVALID_ARGUMENT', 'NOT_FOUND']) {
      mock[name].mockRejectedValueOnce({ code, message: 'native detail' });
      const error = await call().catch((e: unknown) => e);
      expect(error).toBeInstanceOf(WiseTrackerError);
      expect((error as WiseTrackerError).code).toBe(code);
    }
  });

  it('keeps the field name of an invalid geofence (decision 2)', async () => {
    mock.addGeofences.mockRejectedValueOnce({
      code: 'INVALID_ARGUMENT',
      message: 'geofences[2].radius: must be a number above 0',
    });
    const error = await BackgroundTracking.addGeofences([fence]).catch((e: unknown) => e);
    expect((error as WiseTrackerError).message).toBe(
      'An argument is invalid. geofences[2].radius: must be a number above 0'
    );
  });

  it('keeps the deleted count of a partial remove (decision 3)', async () => {
    mock.removeGeofences.mockRejectedValueOnce({
      code: 'NOT_FOUND',
      message: 'deleted 1 of 2 geofences',
    });
    const error = await BackgroundTracking.removeGeofences(['a', 'b']).catch((e: unknown) => e);
    expect((error as WiseTrackerError).code).toBe('NOT_FOUND');
    expect((error as WiseTrackerError).message).toBe('No such geofence. deleted 1 of 2 geofences');
  });

  it('says geofence, not journey, for an unknown identifier', async () => {
    mock.getGeofence.mockRejectedValueOnce({ code: 'NOT_FOUND', message: 'geofence not found' });
    const error = await BackgroundTracking.getGeofence('x').catch((e: unknown) => e);
    expect((error as WiseTrackerError).message).toBe('No such geofence.');
  });

  it('never copies a native message outside the known geofence forms', async () => {
    mock.removeGeofence.mockRejectedValueOnce({
      code: 'NOT_FOUND',
      message: 'home-secret not found',
    });
    mock.addGeofence.mockRejectedValueOnce({
      code: 'INVALID_ARGUMENT',
      message: 'home-secret: bad',
    });
    const a = await BackgroundTracking.removeGeofence('home-secret').catch((e: unknown) => e);
    const b = await BackgroundTracking.addGeofence(fence).catch((e: unknown) => e);
    expect((a as WiseTrackerError).message).toBe('No such geofence.');
    expect((b as WiseTrackerError).message).toBe('An argument is invalid.');
  });

  it('maps an unknown native failure to UNKNOWN', async () => {
    mock.addGeofence.mockRejectedValueOnce(new Error('boom'));
    const error = await BackgroundTracking.addGeofence(fence).catch((e: unknown) => e);
    expect((error as WiseTrackerError).code).toBe('UNKNOWN');
  });
});

describe('geofence events', () => {
  let handler:
    | ((event: { name: string; payload: { value: unknown }; watchId: string | null }) => void)
    | null = null;

  beforeEach(() => {
    // The module subscribes to 'nativeEvent' once; keep the handler it captured.
    mock.addListener.mockImplementation((event: string, fn: never) => {
      if (event === 'nativeEvent') handler = fn;
      return { remove: jest.fn() };
    });
  });

  const emit = (name: string, value: unknown) =>
    handler?.({ name, payload: { value }, watchId: null });

  it('delivers a typed geofence event', () => {
    const got: GeofenceEvent[] = [];
    const sub = BackgroundTracking.onGeofence((ev) => {
      const typed: GeofenceEvent = ev;
      got.push(typed);
    });
    const payload: GeofenceEvent = {
      identifier: 'home',
      action: 'ENTER',
      location: { uuid: 'u1' },
      extras: { a: 1 },
      timestamp: '2026-12-05T06:00:00.000Z',
    };
    emit('geofence', payload);
    expect(got).toEqual([payload]);
    sub.remove();
  });

  it('passes geofence fields through onLocationFilter', () => {
    const got: LocationFilterEvent[] = [];
    const sub = BackgroundTracking.onLocationFilter((ev) => {
      const typed: LocationFilterEvent = ev;
      got.push(typed);
    });
    const payload: LocationFilterEvent = {
      location: { uuid: 'u2' },
      reason: 'geofence-duplicate-enter',
      accuracy: 12,
      trackingAccuracyThreshold: -1,
      identifier: 'home',
      action: 'ENTER',
    };
    emit('locationfilter', payload);
    expect(got).toEqual([payload]);
    expect(got[0]?.trackingAccuracyThreshold).toBe(-1);
    sub.remove();
  });

  it('rejects an unknown action at type level', () => {
    const bad: GeofenceEvent = {
      identifier: 'home',
      // @ts-expect-error only ENTER, EXIT and DWELL are actions
      action: 'LEAVE',
      location: {},
      timestamp: '2026-12-05T06:00:00.000Z',
    };
    expect(bad.identifier).toBe('home');
  });
});
