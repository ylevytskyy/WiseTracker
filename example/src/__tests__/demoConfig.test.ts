import {
  baseFromPostUrl,
  buildDemoConfig,
  defaultDeviceId,
  extractPoint,
  initialDemoUrl,
  validateDemoInput,
  precisionConfig,
  modeFromState,
  applyKeepGps,
  keepGpsConfig,
  keepGpsFromState,
  preciseWarning,
  PRECISION_OPTIONS,
} from '../demoConfig';

describe('initialDemoUrl', () => {
  it('names no server when no env URL is set, so nobody uploads to someone else by default', () => {
    expect(initialDemoUrl('')).toBe('');
    expect(initialDemoUrl('   ')).toBe('');
  });

  it('prefers a non-blank env URL', () => {
    expect(initialDemoUrl('http://localhost:8790')).toBe('http://localhost:8790');
  });
});

describe('validateDemoInput', () => {
  const good = { url: 'http://192.168.1.10:8790', token: 'secret', deviceId: 'ios-demo' };

  it('accepts an http base URL, a token and a device id', () => {
    expect(validateDemoInput(good)).toEqual({
      ok: true,
      value: { baseUrl: 'http://192.168.1.10:8790', token: 'secret', deviceId: 'ios-demo' },
    });
  });

  it('accepts https and trims blanks and trailing slashes from the URL', () => {
    const r = validateDemoInput({ ...good, url: '  https://demo.local:8790//  ' });
    expect(r.ok && r.value.baseUrl).toBe('https://demo.local:8790');
  });

  it.each(['', 'ftp://host', 'host:8790', 'http://', 'javascript:alert(1)', 'http://a b'])(
    'rejects the URL %p',
    (url) => {
      const r = validateDemoInput({ ...good, url });
      expect(r.ok).toBe(false);
      expect(!r.ok && r.errors.url).toBeDefined();
    }
  );

  it('rejects a blank token', () => {
    const r = validateDemoInput({ ...good, token: '   ' });
    expect(!r.ok && r.errors.token).toBeDefined();
  });

  it('trims the token', () => {
    const r = validateDemoInput({ ...good, token: ' abc ' });
    expect(r.ok && r.value.token).toBe('abc');
  });

  it.each(['', 'a b', 'a/b', 'x'.repeat(65), 'é'])('rejects the device id %p', (deviceId) => {
    const r = validateDemoInput({ ...good, deviceId });
    expect(!r.ok && r.errors.deviceId).toBeDefined();
  });

  it.each(['a', 'x'.repeat(64), 'Pixel_7.a-1'])('accepts the device id %p', (deviceId) => {
    expect(validateDemoInput({ ...good, deviceId }).ok).toBe(true);
  });

  it('reports every bad field at once', () => {
    const r = validateDemoInput({ url: '', token: '', deviceId: '' });
    expect(!r.ok && Object.keys(r.errors).sort()).toEqual(['deviceId', 'token', 'url']);
  });
});

describe('buildDemoConfig', () => {
  it('posts batches to <base>/api/locations with the bearer token and device id headers', () => {
    expect(
      buildDemoConfig({ baseUrl: 'http://10.0.0.2:8790', token: 'tkn', deviceId: 'android-demo' })
    ).toEqual({
      geolocation: {
        ...precisionConfig('balanced').geolocation,
        pausesLocationUpdatesAutomatically: true,
      },
      activity: { disableStopDetection: false },
      http: {
        url: 'http://10.0.0.2:8790/api/locations',
        method: 'POST',
        autoSync: true,
        batchSync: true,
        maxBatchSize: 50,
        headers: { Authorization: 'Bearer tkn', 'X-Device-Id': 'android-demo' },
      },
    });
  });
});

describe('baseFromPostUrl', () => {
  it('strips the /api/locations suffix', () => {
    expect(baseFromPostUrl('http://10.0.0.2:8790/api/locations')).toBe('http://10.0.0.2:8790');
  });

  it('returns an unrelated URL unchanged and a missing one as empty', () => {
    expect(baseFromPostUrl('http://x/other')).toBe('http://x/other');
    expect(baseFromPostUrl(undefined)).toBe('');
    expect(baseFromPostUrl(5)).toBe('');
  });
});

describe('defaultDeviceId', () => {
  it('derives the id from the platform', () => {
    expect(defaultDeviceId('ios')).toBe('ios-demo');
    expect(defaultDeviceId('android')).toBe('android-demo');
    expect(defaultDeviceId('web')).toBe('web-demo');
  });
});

describe('extractPoint', () => {
  it('reads latitude and longitude from coords', () => {
    expect(extractPoint({ coords: { latitude: 50.45, longitude: 30.52 } })).toEqual({
      lat: 50.45,
      lng: 30.52,
    });
  });

  it('is null when coords are missing or not numbers', () => {
    expect(extractPoint({})).toBeNull();
    expect(extractPoint({ coords: { latitude: 'x', longitude: 1 } })).toBeNull();
    expect(extractPoint({ coords: { latitude: NaN, longitude: 1 } })).toBeNull();
  });
});

describe('precisionConfig', () => {
  it('Precise asks for navigation accuracy, 5 m filter, no elasticity and 1 s intervals', () => {
    expect(precisionConfig('precise')).toEqual({
      geolocation: {
        desiredAccuracy: -2,
        distanceFilter: 5,
        disableElasticity: true,
        locationUpdateInterval: 1000,
        fastestLocationUpdateInterval: 1000,
      },
    });
  });

  it('Balanced sends the library defaults explicitly so it undoes Precise', () => {
    expect(precisionConfig('balanced')).toEqual({
      geolocation: {
        desiredAccuracy: 10,
        distanceFilter: 10,
        disableElasticity: false,
        locationUpdateInterval: 1000,
        fastestLocationUpdateInterval: -1,
      },
    });
  });

  it('Power saving uses low accuracy and a 50 m filter with elasticity on', () => {
    expect(precisionConfig('powerSaving')).toEqual({
      geolocation: {
        desiredAccuracy: 100,
        distanceFilter: 50,
        disableElasticity: false,
        locationUpdateInterval: 1000,
        fastestLocationUpdateInterval: -1,
      },
    });
  });
});

describe('buildDemoConfig with a precision mode', () => {
  const value = { baseUrl: 'http://h', token: 't', deviceId: 'd' };

  it('adds the mode geolocation next to the http block', () => {
    const c = buildDemoConfig(value, 'precise');
    expect(c.geolocation).toEqual({
      ...precisionConfig('precise').geolocation,
      pausesLocationUpdatesAutomatically: true,
    });
    expect((c.http as { url: string }).url).toBe('http://h/api/locations');
  });

  it('defaults to Balanced', () => {
    expect(buildDemoConfig(value).geolocation).toEqual({
      ...precisionConfig('balanced').geolocation,
      pausesLocationUpdatesAutomatically: true,
    });
  });
});

describe('modeFromState', () => {
  it('maps a stored accuracy and distance filter back to a mode', () => {
    expect(modeFromState({ geolocation: { desiredAccuracy: -2, distanceFilter: 5 } })).toBe(
      'precise'
    );
    expect(modeFromState({ geolocation: { desiredAccuracy: 100, distanceFilter: 50 } })).toBe(
      'powerSaving'
    );
    expect(modeFromState({ geolocation: { desiredAccuracy: 10, distanceFilter: 10 } })).toBe(
      'balanced'
    );
  });

  it('falls back to Balanced for unknown, partial or missing values', () => {
    expect(modeFromState({ geolocation: { desiredAccuracy: -1, distanceFilter: 3 } })).toBe(
      'balanced'
    );
    expect(modeFromState({ geolocation: { desiredAccuracy: -2 } })).toBe('balanced');
    expect(modeFromState({})).toBe('balanced');
    expect(modeFromState({ geolocation: 'x' })).toBe('balanced');
  });
});

describe('preciseWarning', () => {
  it('warns only when precise is false', () => {
    expect(preciseWarning({ level: 'always', precise: false })).toBe(
      'Approximate location is on: turn on Precise Location in Settings'
    );
    expect(preciseWarning({ level: 'always', precise: true })).toBeNull();
    expect(preciseWarning(null)).toBeNull();
  });
});

describe('PRECISION_OPTIONS', () => {
  it('lists Precise, Balanced, Power saving with a trade-off line each', () => {
    expect(PRECISION_OPTIONS.map((o) => [o.mode, o.label])).toEqual([
      ['precise', 'Precise'],
      ['balanced', 'Balanced'],
      ['powerSaving', 'Power saving'],
    ]);
    expect(PRECISION_OPTIONS[0].tradeoff).toBe('Best accuracy, highest battery use');
    PRECISION_OPTIONS.forEach((o) => expect(o.tradeoff.length).toBeGreaterThan(5));
  });
});

describe('keepGpsConfig', () => {
  it('turns stop detection and Core Location auto-pause off when on', () => {
    expect(keepGpsConfig(true)).toEqual({
      geolocation: { pausesLocationUpdatesAutomatically: false },
      activity: { disableStopDetection: true },
    });
  });

  it('sends the library defaults back when off, so a stored keep-on is undone', () => {
    expect(keepGpsConfig(false)).toEqual({
      geolocation: { pausesLocationUpdatesAutomatically: true },
      activity: { disableStopDetection: false },
    });
  });
});

describe('buildDemoConfig with keep GPS on', () => {
  const value = { baseUrl: 'http://h', token: 't', deviceId: 'd' };

  it('keeps the precision mode settings and adds the keep-on keys', () => {
    const c = buildDemoConfig(value, 'precise', true);
    expect(c.geolocation).toEqual({
      ...precisionConfig('precise').geolocation,
      pausesLocationUpdatesAutomatically: false,
    });
    expect(c.activity).toEqual({ disableStopDetection: true });
  });

  it('sends keep GPS off by default', () => {
    const c = buildDemoConfig(value);
    expect(c.activity).toEqual({ disableStopDetection: false });
    expect((c.geolocation as Record<string, unknown>).pausesLocationUpdatesAutomatically).toBe(
      true
    );
  });
});

describe('keepGpsFromState', () => {
  it('is on only when the stored state has stop detection disabled', () => {
    expect(keepGpsFromState({ activity: { disableStopDetection: true } })).toBe(true);
    expect(keepGpsFromState({ activity: { disableStopDetection: false } })).toBe(false);
    expect(keepGpsFromState({ activity: 'x' })).toBe(false);
    expect(keepGpsFromState({})).toBe(false);
  });
});

describe('applyKeepGps', () => {
  function fakeApi() {
    const calls: string[] = [];
    return {
      calls,
      api: {
        setConfig: async (c: unknown) => {
          calls.push(`setConfig ${JSON.stringify(c)}`);
        },
        changePace: async (moving: boolean) => {
          calls.push(`changePace ${moving}`);
        },
      },
    };
  }

  it('turning on sends the config, then goes stationary and moving to drop a pending stop countdown', async () => {
    const { calls, api } = fakeApi();
    await applyKeepGps(api, true);
    expect(calls).toEqual([
      'setConfig {"geolocation":{"pausesLocationUpdatesAutomatically":false},"activity":{"disableStopDetection":true}}',
      'changePace false',
      'changePace true',
    ]);
  });

  it('turning off only sends the config', async () => {
    const { calls, api } = fakeApi();
    await applyKeepGps(api, false);
    expect(calls).toEqual([
      'setConfig {"geolocation":{"pausesLocationUpdatesAutomatically":true},"activity":{"disableStopDetection":false}}',
    ]);
  });
});
