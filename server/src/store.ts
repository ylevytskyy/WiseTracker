import { chmodSync, closeSync, openSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';

import { haversineM } from './geo';
import { PointRecord } from './validate';

export interface ApiPoint {
  uuid: string;
  ts: number;
  lat: number;
  lng: number;
  accuracy: number | null;
  speed: number | null;
  heading: number | null;
  isMoving: boolean | null;
  event: string | null;
}
export interface ApiJourney {
  id: number;
  deviceId: string;
  startedAt: number;
  endedAt: number;
  pointCount: number;
  distanceM: number;
}
export interface ApiDevice {
  id: string;
  lastSeenAt: number;
  pointCount: number;
}
export interface IngestResult {
  stored: number;
  duplicates: number;
  newDevice: boolean;
  newJourneys: ApiJourney[];
  points: { journeyId: number; point: ApiPoint }[];
}

export const JOURNEY_GAP_MS = 10 * 60 * 1000;

interface PointRow {
  uuid: string;
  ts: number;
  lat: number;
  lng: number;
  accuracy: number | null;
  speed: number | null;
  heading: number | null;
  is_moving: number | null;
  event: string | null;
}

interface JourneyRow {
  id: number;
  device_id: string;
  started_at: number;
  ended_at: number;
  point_count: number;
  distance_m: number;
}

const toApiJourney = (j: JourneyRow): ApiJourney => ({
  id: j.id,
  deviceId: j.device_id,
  startedAt: j.started_at,
  endedAt: j.ended_at,
  pointCount: j.point_count,
  distanceM: j.distance_m,
});

const toApiPoint = (r: PointRow): ApiPoint => ({
  uuid: r.uuid,
  ts: r.ts,
  lat: r.lat,
  lng: r.lng,
  accuracy: r.accuracy,
  speed: r.speed,
  heading: r.heading,
  isMoving: r.is_moving === null ? null : r.is_moving === 1,
  event: r.event,
});

export class Store {
  private readonly db: DatabaseSync;

  constructor(path: string) {
    if (path !== ':memory:') {
      closeSync(openSync(path, 'a', 0o600)); // create owner-only before sqlite does
      chmodSync(path, 0o600);
    }
    this.db = new DatabaseSync(path);
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      CREATE TABLE IF NOT EXISTS devices (
        id TEXT PRIMARY KEY,
        last_seen_at INTEGER NOT NULL,
        seen_seq INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS journeys (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        device_id TEXT NOT NULL,
        started_at INTEGER NOT NULL,
        ended_at INTEGER NOT NULL,
        point_count INTEGER NOT NULL,
        distance_m REAL NOT NULL DEFAULT 0
      );
      CREATE INDEX IF NOT EXISTS journeys_device ON journeys (device_id, started_at);
      CREATE TABLE IF NOT EXISTS points (
        seq INTEGER PRIMARY KEY AUTOINCREMENT,
        device_id TEXT NOT NULL,
        uuid TEXT NOT NULL,
        journey_id INTEGER NOT NULL,
        ts INTEGER NOT NULL,
        lat REAL NOT NULL,
        lng REAL NOT NULL,
        accuracy REAL,
        speed REAL,
        heading REAL,
        altitude REAL,
        is_moving INTEGER,
        event TEXT,
        odometer REAL,
        UNIQUE (device_id, uuid)
      );
      CREATE INDEX IF NOT EXISTS points_device_seq ON points (device_id, seq);
      CREATE INDEX IF NOT EXISTS points_journey ON points (journey_id, ts);
    `);
    const cols = this.db.prepare('PRAGMA table_info(journeys)').all() as { name: string }[];
    if (!cols.some((c) => c.name === 'distance_m')) {
      this.db.exec('ALTER TABLE journeys ADD COLUMN distance_m REAL NOT NULL DEFAULT 0');
      const ids = this.db.prepare('SELECT id FROM journeys').all() as { id: number }[];
      for (const { id } of ids) this.recomputeDistance(id);
    }
  }

  onModuleDestroy(): void {
    this.close();
  }

  close(): void {
    this.db.close();
  }

  /** Stores all records in one transaction; throws (stores nothing) on error. */
  ingest(deviceId: string, records: PointRecord[]): IngestResult {
    const result: IngestResult = {
      stored: 0,
      duplicates: 0,
      newDevice: false,
      newJourneys: [],
      points: [],
    };
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const known = this.db.prepare('SELECT 1 FROM devices WHERE id = ?').get(deviceId);
      result.newDevice = !known;
      const insertPoint = this.db.prepare(
        `INSERT INTO points (device_id, uuid, journey_id, ts, lat, lng, accuracy, speed, heading, altitude, is_moving, event, odometer)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`
      );
      const latest = this.db.prepare(
        'SELECT journey_id, ts, is_moving FROM points WHERE device_id = ? ORDER BY seq DESC LIMIT 1'
      );
      const touchJourney = this.db.prepare(
        'UPDATE journeys SET point_count = point_count + 1, started_at = MIN(started_at, ?), ended_at = MAX(ended_at, ?) WHERE id = ?'
      );
      const newJourney = this.db.prepare(
        'INSERT INTO journeys (device_id, started_at, ended_at, point_count) VALUES (?, ?, ?, 1)'
      );
      const lastOther = this.db.prepare(
        'SELECT ts, lat, lng FROM points WHERE journey_id = ? AND seq != ? ORDER BY ts DESC, seq DESC LIMIT 1'
      );
      const addDistance = this.db.prepare(
        'UPDATE journeys SET distance_m = distance_m + ? WHERE id = ?'
      );
      const exists = this.db.prepare('SELECT 1 FROM points WHERE device_id = ? AND uuid = ?');
      for (const r of records) {
        if (exists.get(deviceId, r.uuid)) {
          result.duplicates++;
          continue;
        }
        const prev = latest.get(deviceId) as
          { journey_id: number; ts: number; is_moving: number | null } | undefined;
        const startNew =
          !prev ||
          Math.abs(r.ts - prev.ts) > JOURNEY_GAP_MS ||
          (r.event === 'motionchange' && r.isMoving === true && prev.is_moving === 0);
        let journeyId: number;
        if (startNew) {
          journeyId = Number(newJourney.run(deviceId, r.ts, r.ts).lastInsertRowid);
        } else {
          journeyId = prev.journey_id;
          touchJourney.run(r.ts, r.ts, journeyId);
        }
        const seq = Number(
          insertPoint.run(
            deviceId,
            r.uuid,
            journeyId,
            r.ts,
            r.lat,
            r.lng,
            r.accuracy,
            r.speed,
            r.heading,
            r.altitude,
            r.isMoving === null ? null : r.isMoving ? 1 : 0,
            r.event,
            r.odometer
          ).lastInsertRowid
        );
        if (!startNew) {
          const before = lastOther.get(journeyId, seq) as
            { ts: number; lat: number; lng: number } | undefined;
          if (!before) this.recomputeDistance(journeyId);
          else if (before.ts <= r.ts) {
            addDistance.run(haversineM(before.lat, before.lng, r.lat, r.lng), journeyId);
          } else this.recomputeDistance(journeyId); // out of ts order: rare, redo this journey
        }
        if (startNew) result.newJourneys.push(this.journeyById(journeyId));
        result.points.push({
          journeyId,
          point: {
            uuid: r.uuid,
            ts: r.ts,
            lat: r.lat,
            lng: r.lng,
            accuracy: r.accuracy,
            speed: r.speed,
            heading: r.heading,
            isMoving: r.isMoving,
            event: r.event,
          },
        });
        result.stored++;
      }
      this.db
        .prepare(
          `INSERT INTO devices (id, last_seen_at, seen_seq) VALUES (?, ?, (SELECT COALESCE(MAX(seen_seq), 0) + 1 FROM devices))
           ON CONFLICT(id) DO UPDATE SET last_seen_at = excluded.last_seen_at, seen_seq = excluded.seen_seq`
        )
        .run(deviceId, Date.now());
      this.db.exec('COMMIT');
    } catch (e) {
      this.db.exec('ROLLBACK');
      throw e;
    }
    // Journey rows created mid-batch may have grown; report their final state.
    result.newJourneys = result.newJourneys.map((j) => this.journeyById(j.id));
    return result;
  }

  devices(): ApiDevice[] {
    const rows = this.db
      .prepare(
        `SELECT d.id, d.last_seen_at AS lastSeenAt,
           (SELECT COUNT(*) FROM points p WHERE p.device_id = d.id) AS pointCount
         FROM devices d ORDER BY d.last_seen_at DESC, d.seen_seq DESC`
      )
      .all() as unknown as ApiDevice[];
    return rows.map((r) => ({ id: r.id, lastSeenAt: r.lastSeenAt, pointCount: r.pointCount }));
  }

  /** When each of these devices was last seen (ms); devices never seen are left out. */
  lastSeen(ids: string[]): Map<string, number> {
    const seen = new Map<string, number>();
    const stmt = this.db.prepare('SELECT last_seen_at AS at FROM devices WHERE id = ?');
    for (const id of ids) {
      const row = stmt.get(id) as { at: number } | undefined;
      if (row) seen.set(id, row.at);
    }
    return seen;
  }

  /** The device a journey belongs to, or undefined for an unknown journey. */
  journeyDevice(journeyId: number): string | undefined {
    const row = this.db
      .prepare('SELECT device_id AS id FROM journeys WHERE id = ?')
      .get(journeyId) as { id: string } | undefined;
    return row?.id;
  }

  journeys(deviceId: string): ApiJourney[] {
    const rows = this.db
      .prepare(
        `SELECT id, device_id, started_at, ended_at, point_count, distance_m
         FROM journeys WHERE device_id = ? ORDER BY started_at DESC, id DESC`
      )
      .all(deviceId) as unknown as JourneyRow[];
    return rows.map(toApiJourney);
  }

  points(journeyId: number): ApiPoint[] {
    const rows = this.db
      .prepare(
        `SELECT uuid, ts, lat, lng, accuracy, speed, heading, is_moving, event
         FROM points WHERE journey_id = ? ORDER BY ts, seq`
      )
      .all(journeyId) as unknown as PointRow[];
    return rows.map(toApiPoint);
  }

  private journeyById(id: number): ApiJourney {
    const j = this.db
      .prepare(
        'SELECT id, device_id, started_at, ended_at, point_count, distance_m FROM journeys WHERE id = ?'
      )
      .get(id) as unknown as JourneyRow;
    return toApiJourney(j);
  }

  private recomputeDistance(id: number): void {
    const pts = this.db
      .prepare('SELECT lat, lng FROM points WHERE journey_id = ? ORDER BY ts, seq')
      .all(id) as { lat: number; lng: number }[];
    let distanceM = 0;
    for (let i = 1; i < pts.length; i++) {
      distanceM += haversineM(pts[i - 1].lat, pts[i - 1].lng, pts[i].lat, pts[i].lng);
    }
    this.db.prepare('UPDATE journeys SET distance_m = ? WHERE id = ?').run(distanceM, id);
  }
}
