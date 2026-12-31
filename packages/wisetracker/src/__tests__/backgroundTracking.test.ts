import { BackgroundTracking, DesiredAccuracy } from '../index';
import native from '../WiseTrackerModule';

type NativeEventPayload = {
  name: string;
  payload: { value: unknown };
  watchId: string | null;
};

let nativeEventHandler: ((event: NativeEventPayload) => void) | null = null;

jest.mock('../WiseTrackerModule', () => ({
  __esModule: true,
  default: {
    getLibraryVersion: jest.fn(() => '0.0.1-test'),
    requestAccess: jest.fn(),
    startJourney: jest.fn(),
    endJourney: jest.fn(),
    resumeJourney: jest.fn(),
    getStatus: jest.fn(),
    getLocations: jest.fn(),
    ready: jest.fn(),
    setConfig: jest.fn(),
    reset: jest.fn(),
    getState: jest.fn(),
    start: jest.fn(),
    stop: jest.fn(),
    startGeofences: jest.fn(),
    changePace: jest.fn(),
    getCurrentPosition: jest.fn(),
    watchPosition: jest.fn(),
    stopWatchPosition: jest.fn(),
    getOdometer: jest.fn(),
    setOdometer: jest.fn(),
    resetOdometer: jest.fn(),
    addListener: jest.fn((event: string, fn: (p: unknown) => void) => {
      if (event === 'nativeEvent') {
        nativeEventHandler = fn as (event: NativeEventPayload) => void;
      }
      return { remove: jest.fn() };
    }),
  },
}));

const mock = native as unknown as Record<string, jest.Mock>;

beforeEach(() => {
  BackgroundTracking.removeListeners();
  Object.values(mock).forEach((fn) => fn.mockClear());
});

describe('BackgroundTracking lifecycle methods', () => {
  it('delegates ready, setConfig, reset, getState, start, stop, startGeofences, and changePace', async () => {
    const baseState = {
      enabled: false,
      isMoving: false,
      trackingMode: 'location',
      ready: true,
      isFirstBoot: true,
    };
    mock.ready.mockResolvedValue(baseState);
    mock.setConfig.mockResolvedValue(baseState);
    mock.reset.mockResolvedValue(baseState);
    mock.getState.mockResolvedValue(baseState);
    mock.start.mockResolvedValue({ ...baseState, enabled: true });
    mock.stop.mockResolvedValue(baseState);
    mock.startGeofences.mockResolvedValue({
      ...baseState,
      enabled: true,
      trackingMode: 'geofences',
    });
    mock.changePace.mockResolvedValue({ ...baseState, enabled: true, isMoving: true });

    await expect(BackgroundTracking.ready({ distanceFilter: 25 })).resolves.toEqual(baseState);
    expect(mock.ready).toHaveBeenCalledWith({ distanceFilter: 25 });

    await expect(BackgroundTracking.setConfig({ distanceFilter: 50 })).resolves.toEqual(baseState);
    await expect(BackgroundTracking.reset({ distanceFilter: 10 })).resolves.toEqual(baseState);
    await expect(BackgroundTracking.getState()).resolves.toEqual(baseState);
    await expect(BackgroundTracking.start()).resolves.toMatchObject({ enabled: true });
    await expect(BackgroundTracking.changePace(true)).resolves.toMatchObject({ isMoving: true });
    await expect(BackgroundTracking.startGeofences()).resolves.toMatchObject({
      trackingMode: 'geofences',
    });
    await expect(BackgroundTracking.stop()).resolves.toMatchObject({ enabled: false });
  });
});

describe('BackgroundTracking event routing & error isolation', () => {
  it('isolates listener errors so subsequent listeners still receive the event', () => {
    const reported: unknown[] = [];
    const restore = BackgroundTracking._setErrorReporter((err) => reported.push(err));
    try {
      const second = jest.fn();
      BackgroundTracking.onHeartbeat(() => {
        throw new Error('listener boom');
      });
      BackgroundTracking.onHeartbeat(second);

      expect(nativeEventHandler).not.toBeNull();
      nativeEventHandler!({
        name: 'heartbeat',
        payload: { value: { location: { uuid: 'u1' } } },
        watchId: null,
      });

      expect(second).toHaveBeenCalledWith({ location: { uuid: 'u1' } });
      expect(reported).toHaveLength(1);
    } finally {
      restore();
    }
  });

  it('supports duplicate listener registrations with independent removal', () => {
    const cb = jest.fn();
    const s1 = BackgroundTracking.onMotionChange(cb);
    const s2 = BackgroundTracking.onMotionChange(cb);

    s1.remove();
    nativeEventHandler!({
      name: 'motionchange',
      payload: { value: { isMoving: true } },
      watchId: null,
    });

    expect(cb).toHaveBeenCalledTimes(1);
    s2.remove();
  });

  it('routes location and locationerror via onLocation and unsubscribes both', () => {
    const onSuccess = jest.fn();
    const onFailure = jest.fn();
    const sub = BackgroundTracking.onLocation(onSuccess, onFailure);

    nativeEventHandler!({ name: 'location', payload: { value: { uuid: 'l1' } }, watchId: null });
    nativeEventHandler!({ name: 'locationerror', payload: { value: 408 }, watchId: null });

    expect(onSuccess).toHaveBeenCalledWith({ uuid: 'l1' });
    expect(onFailure).toHaveBeenCalledWith(408);

    sub.remove();
    nativeEventHandler!({ name: 'location', payload: { value: { uuid: 'l2' } }, watchId: null });
    nativeEventHandler!({ name: 'locationerror', payload: { value: 1 }, watchId: null });
    expect(onSuccess).toHaveBeenCalledTimes(1);
    expect(onFailure).toHaveBeenCalledTimes(1);
  });
});

describe('BackgroundTracking watchPosition unique watchIds', () => {
  it('assigns unique watchIds and routes updates strictly to the matching watch', async () => {
    mock.watchPosition.mockResolvedValue(undefined);
    mock.stopWatchPosition.mockResolvedValue(true);

    const w1Success = jest.fn();
    const w1Failure = jest.fn();
    const w2Success = jest.fn();

    const sub1 = await BackgroundTracking.watchPosition(w1Success, w1Failure, { interval: 1000 });
    const sub2 = await BackgroundTracking.watchPosition(w2Success, undefined, { interval: 5000 });

    const id1 = mock.watchPosition.mock.calls[0][0] as string;
    const id2 = mock.watchPosition.mock.calls[1][0] as string;
    expect(typeof id1).toBe('string');
    expect(id1.length).toBeGreaterThan(0);
    expect(id1).not.toBe(id2);

    nativeEventHandler!({
      name: 'watchposition',
      payload: { value: { uuid: 'for-1' } },
      watchId: id1,
    });
    nativeEventHandler!({
      name: 'watchpositionerror',
      payload: { value: 408 },
      watchId: id1,
    });
    nativeEventHandler!({
      name: 'watchposition',
      payload: { value: { uuid: 'for-2' } },
      watchId: id2,
    });

    expect(w1Success).toHaveBeenCalledWith({ uuid: 'for-1' });
    expect(w1Failure).toHaveBeenCalledWith(408);
    expect(w2Success).toHaveBeenCalledWith({ uuid: 'for-2' });
    expect(w2Success).not.toHaveBeenCalledWith({ uuid: 'for-1' });

    sub1.remove();
    sub1.remove(); // idempotent
    expect(mock.stopWatchPosition).toHaveBeenCalledTimes(1);
    expect(mock.stopWatchPosition).toHaveBeenCalledWith(id1);

    sub2.remove();
    expect(mock.stopWatchPosition).toHaveBeenCalledWith(id2);
  });
});

describe('BackgroundTracking getCurrentPosition and DesiredAccuracy', () => {
  it('delegates getCurrentPosition with options and exports typed DesiredAccuracy constants', async () => {
    const fix = { uuid: 'pos-1', coords: { latitude: 50.45, longitude: 30.52, accuracy: 8 } };
    mock.getCurrentPosition.mockResolvedValue(fix);

    await expect(
      BackgroundTracking.getCurrentPosition({ samples: 2, desiredAccuracy: 15, maximumAge: 5000 })
    ).resolves.toEqual(fix);
    expect(mock.getCurrentPosition).toHaveBeenCalledWith({
      samples: 2,
      desiredAccuracy: 15,
      maximumAge: 5000,
    });

    await expect(BackgroundTracking.getCurrentPosition()).resolves.toEqual(fix);
    expect(mock.getCurrentPosition).toHaveBeenLastCalledWith({});

    expect(DesiredAccuracy.Navigation).toBe(-2);
    expect(DesiredAccuracy.High).toBe(-1);
    expect(DesiredAccuracy.Medium).toBe(10);
    expect(DesiredAccuracy.Low).toBe(100);
    expect(DesiredAccuracy.VeryLow).toBe(1000);
    expect(DesiredAccuracy.Lowest).toBe(3000);
  });

  it('preserves numeric location error codes (408 timeout, 1 permission denied) on getCurrentPosition rejection', async () => {
    mock.getCurrentPosition.mockRejectedValueOnce({ code: '408', message: 'Location error 408' });
    await expect(BackgroundTracking.getCurrentPosition()).rejects.toMatchObject({
      code: '408',
      numericCode: 408,
    });

    mock.getCurrentPosition.mockRejectedValueOnce({ code: '1', message: 'Location error 1' });
    await expect(BackgroundTracking.getCurrentPosition()).rejects.toMatchObject({
      code: '1',
      numericCode: 1,
    });
  });

  it('delegates getOdometer, setOdometer, and resetOdometer and surfaces locationfilter events', async () => {
    mock.getOdometer.mockResolvedValueOnce(123.45);
    await expect(BackgroundTracking.getOdometer()).resolves.toBe(123.45);

    const synthetic = {
      odometer: 500,
      odometer_error: 0,
      coords: { latitude: 0, longitude: 0, accuracy: 0 },
    };
    mock.setOdometer.mockResolvedValueOnce(synthetic);
    await expect(BackgroundTracking.setOdometer(500)).resolves.toEqual(synthetic);
    expect(mock.setOdometer).toHaveBeenCalledWith(500);

    const resetLoc = {
      odometer: 0,
      odometer_error: 0,
      coords: { latitude: 0, longitude: 0, accuracy: 0 },
    };
    mock.resetOdometer.mockResolvedValueOnce(resetLoc);
    await expect(BackgroundTracking.resetOdometer()).resolves.toEqual(resetLoc);

    const rejections: Record<string, unknown>[] = [];
    const sub = BackgroundTracking.onLocationFilter((ev) => rejections.push(ev));
    nativeEventHandler?.({
      name: 'locationfilter',
      payload: { value: { reason: 'low-accuracy', accuracy: 150, trackingAccuracyThreshold: 100 } },
      watchId: null,
    });
    expect(rejections).toEqual([
      { reason: 'low-accuracy', accuracy: 150, trackingAccuracyThreshold: 100 },
    ]);
    sub.remove();
  });
});
