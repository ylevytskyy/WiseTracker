export interface PointRecord {
  uuid: string;
  ts: number;
  lat: number;
  lng: number;
  accuracy: number | null;
  speed: number | null;
  heading: number | null;
  altitude: number | null;
  isMoving: boolean | null;
  event: string | null;
  odometer: number | null;
}

/** Thrown for any invalid body. The message never contains request values. */
export class InvalidRecordError extends Error {}

const DEVICE_ID = /^[A-Za-z0-9._-]{1,64}$/;

export function isValidDeviceId(id: string): boolean {
  return DEVICE_ID.test(id);
}

const isObject = (v: unknown): v is Record<string, unknown> =>
  typeof v === 'object' && v !== null && !Array.isArray(v);

function optNumber(v: unknown, field: string): number | null {
  if (v === undefined || v === null) return null;
  if (typeof v !== 'number' || !Number.isFinite(v))
    throw new InvalidRecordError(`invalid ${field}`);
  return v;
}

const MIN_TS = Date.UTC(2000, 0, 1);
const MAX_AHEAD_MS = 24 * 60 * 60 * 1000;
const ISO_8601 =
  /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.\d{1,9})?(?:Z|[+-](\d{2}):(\d{2}))$/;

/** True when the calendar and clock fields are real (rejects 2026-02-31, hour 24, second 60). */
function isoPartsValid(m: RegExpExecArray): boolean {
  const [y, mo, d, h, mi, s] = m.slice(1, 7).map(Number);
  const offH = m[7] === undefined ? 0 : Number(m[7]);
  const offM = m[8] === undefined ? 0 : Number(m[8]);
  if (mo < 1 || mo > 12 || h > 23 || mi > 59 || s > 59 || offH > 23 || offM > 59) return false;
  const probe = new Date(Date.UTC(y, mo - 1, d, h, mi, s));
  return probe.getUTCFullYear() === y && probe.getUTCMonth() === mo - 1 && probe.getUTCDate() === d;
}

/** Epoch ms in 2000-01-01..now+1 day, or strict ISO-8601 with a Z / +-hh:mm zone. */
function parseTimestamp(v: unknown): number {
  let ms = NaN;
  if (typeof v === 'number' && Number.isFinite(v)) ms = Math.trunc(v);
  else if (typeof v === 'string') {
    const m = ISO_8601.exec(v);
    if (m && isoPartsValid(m)) ms = Date.parse(v);
  }
  if (Number.isFinite(ms) && ms >= MIN_TS && ms <= Date.now() + MAX_AHEAD_MS) return ms;
  throw new InvalidRecordError('invalid timestamp');
}

function parseRecord(raw: unknown): PointRecord {
  if (!isObject(raw)) throw new InvalidRecordError('record is not an object');
  if (typeof raw.uuid !== 'string' || raw.uuid.length === 0 || raw.uuid.length > 128) {
    throw new InvalidRecordError('invalid uuid');
  }
  const ts = parseTimestamp(raw.timestamp);
  const coords = raw.coords;
  if (!isObject(coords)) throw new InvalidRecordError('invalid coords');
  const { latitude, longitude } = coords;
  if (typeof latitude !== 'number' || !(latitude >= -90 && latitude <= 90)) {
    throw new InvalidRecordError('invalid latitude');
  }
  if (typeof longitude !== 'number' || !(longitude >= -180 && longitude <= 180)) {
    throw new InvalidRecordError('invalid longitude');
  }
  if (raw.is_moving !== undefined && raw.is_moving !== null && typeof raw.is_moving !== 'boolean') {
    throw new InvalidRecordError('invalid is_moving');
  }
  if (raw.event !== undefined && raw.event !== null && typeof raw.event !== 'string') {
    throw new InvalidRecordError('invalid event');
  }
  return {
    uuid: raw.uuid,
    ts,
    lat: latitude,
    lng: longitude,
    accuracy: optNumber(coords.accuracy, 'accuracy'),
    speed: optNumber(coords.speed, 'speed'),
    heading: optNumber(coords.heading, 'heading'),
    altitude: optNumber(coords.altitude, 'altitude'),
    isMoving: typeof raw.is_moving === 'boolean' ? raw.is_moving : null,
    event: typeof raw.event === 'string' ? raw.event : null,
    odometer: optNumber(raw.odometer, 'odometer'),
  };
}

/** Accepts { location: record|[records] }, a bare record or a bare array. */
export function extractRecords(body: unknown): PointRecord[] {
  let items: unknown[];
  if (Array.isArray(body)) items = body;
  else if (isObject(body)) {
    const loc = body.location;
    if (Array.isArray(loc)) items = loc;
    else if (isObject(loc)) items = [loc];
    else items = [body];
  } else throw new InvalidRecordError('body is not an object or array');
  if (items.length === 0) throw new InvalidRecordError('no records');
  return items.map(parseRecord);
}
