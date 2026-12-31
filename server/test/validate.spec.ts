import { haversineM } from '../src/geo';
import { InvalidRecordError, extractRecords, isValidDeviceId } from '../src/validate';

const rec = (over: object = {}) => ({
  uuid: 'u1',
  timestamp: '2026-12-07T10:00:00.000Z',
  coords: { latitude: 50.45, longitude: 30.52 },
  ...over,
});

describe('extractRecords', () => {
  it('accepts { location: record }', () => {
    const r = extractRecords({ location: rec() });
    expect(r).toHaveLength(1);
    expect(r[0]).toMatchObject({ uuid: 'u1', ts: 1796637600000, lat: 50.45, lng: 30.52 });
  });
  it('accepts { location: [records] }', () => {
    expect(extractRecords({ location: [rec(), rec({ uuid: 'u2' })] })).toHaveLength(2);
  });
  it('accepts a bare record and ignores extra top-level keys', () => {
    expect(extractRecords({ ...rec(), foo: 1 })).toHaveLength(1);
  });
  it('accepts a bare array', () => {
    expect(extractRecords([rec(), rec({ uuid: 'u2' })])).toHaveLength(2);
  });
  it('accepts epoch ms timestamps', () => {
    expect(extractRecords(rec({ timestamp: 1796637600000 }))[0].ts).toBe(1796637600000);
  });
  it.each([
    ['epoch 1e18', 1e18],
    ['epoch 1e300', 1e300],
    ['epoch before 2000', 946684799999],
    ['epoch far future', Date.now() + 3 * 86_400_000],
    ['digit string', '12'],
    ['free-form date', 'Tue Dec 1'],
    ['ISO without timezone', '2026-12-07T10:00:00'],
    ['date only', '2026-12-07'],
    ['impossible ISO date', '2026-13-45T10:00:00Z'],
    ['Feb 31', '2026-02-31T00:00:00Z'],
    ['Feb 29 in a non-leap year', '2027-02-29T00:00:00Z'],
    ['Apr 31', '2026-04-31T00:00:00Z'],
    ['hour 24', '2026-12-07T24:00:00Z'],
    ['minute 60', '2026-12-07T10:60:00Z'],
    ['second 60', '2026-12-07T10:00:60Z'],
    ['offset hour 24', '2026-12-07T10:00:00+24:00'],
    ['offset minute 60', '2026-12-07T10:00:00+02:60'],
  ])('rejects timestamp %s as an InvalidRecordError', (_n, timestamp) => {
    expect(() => extractRecords(rec({ timestamp }))).toThrow(InvalidRecordError);
  });
  it('accepts strict ISO-8601 with Z or an offset', () => {
    expect(extractRecords(rec({ timestamp: '2026-12-07T10:00:00Z' }))[0].ts).toBe(1796637600000);
    expect(extractRecords(rec({ timestamp: '2026-12-07T12:00:00.5+02:00' }))[0].ts).toBe(
      1796637600500
    );
  });
  it('accepts Feb 29 in a leap year', () => {
    expect(extractRecords(rec({ timestamp: '2024-02-29T12:00:00Z' }))[0].ts).toBe(1709208000000);
  });
  it('maps optional fields', () => {
    const r = extractRecords(
      rec({
        coords: { latitude: 1, longitude: 2, accuracy: 5, speed: 3, heading: 90 },
        is_moving: true,
        event: 'motionchange',
      })
    )[0];
    expect(r).toMatchObject({
      accuracy: 5,
      speed: 3,
      heading: 90,
      isMoving: true,
      event: 'motionchange',
    });
  });
  it.each([
    ['missing uuid', rec({ uuid: undefined })],
    ['empty uuid', rec({ uuid: '' })],
    ['bad timestamp', rec({ timestamp: 'nope' })],
    ['missing timestamp', rec({ timestamp: undefined })],
    ['latitude 91', rec({ coords: { latitude: 91, longitude: 0 } })],
    ['longitude -181', rec({ coords: { latitude: 0, longitude: -181 } })],
    ['string latitude', rec({ coords: { latitude: '1', longitude: 0 } })],
    ['no coords', rec({ coords: undefined })],
  ])('rejects %s', (_n, body) => {
    expect(() => extractRecords(body)).toThrow();
  });
  it('rejects a non-object body and an empty array', () => {
    expect(() => extractRecords(null)).toThrow();
    expect(() => extractRecords('x')).toThrow();
    expect(() => extractRecords([])).toThrow();
  });
  it('rejects the whole body when one record in a batch is invalid', () => {
    expect(() => extractRecords({ location: [rec(), rec({ uuid: 5 })] })).toThrow();
  });
});

describe('isValidDeviceId', () => {
  it.each(['a', 'phone-1', 'A.b_c-9', 'x'.repeat(64)])('accepts %s', (id) => {
    expect(isValidDeviceId(id)).toBe(true);
  });
  it.each(['', 'a b', 'a/b', 'x'.repeat(65), 'é'])('rejects %j', (id) => {
    expect(isValidDeviceId(id)).toBe(false);
  });
});

describe('haversineM', () => {
  it('is 0 for the same point', () => {
    expect(haversineM(50, 30, 50, 30)).toBe(0);
  });
  it('one degree of latitude is about 111.19 km', () => {
    expect(haversineM(0, 0, 1, 0)).toBeCloseTo(111195, -2);
  });
});
