import { createHash, randomBytes, randomUUID, timingSafeEqual } from 'node:crypto';
import { chmodSync, closeSync, openSync } from 'node:fs';
import { DatabaseSync } from 'node:sqlite';

import { PRESET_APP, PRESET_GEOLOCATION, parsePreset, type PresetName } from './presets';
import type { Store } from './store';
import { hashToken, newToken, type Principal, type TokenDirectory } from './tokens';

export const PAIRING_TTL_MS = 10 * 60 * 1000;
const CROCKFORD = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
const CODE_LENGTH = 6;

/** A random pairing code: 6 Crockford base32 characters (30 bits). */
export function newPairingCode(): string {
  const bytes = randomBytes(CODE_LENGTH);
  let code = '';
  for (const b of bytes) code += CROCKFORD[b & 31]; // 32 symbols: no modulo bias
  return code;
}

/** Upper case, with Crockford's look-alikes folded (O to 0, I and L to 1); undefined if not a code. */
export function normalizeCode(raw: string): string | undefined {
  const code = raw.trim().toUpperCase().replace(/O/g, '0').replace(/[IL]/g, '1');
  return new RegExp(`^[${CROCKFORD}]{${CODE_LENGTH}}$`).test(code) ? code : undefined;
}

const hashCode = (code: string) => createHash('sha256').update(code).digest('hex');

export interface PresetChange {
  preset: PresetName;
  state: 'pending' | 'delivered' | 'applied';
  queuedAt: number;
  deliveredAt: number | null;
  appliedAt: number | null;
}

/** What an upload from a child does to its preset change. */
export interface UploadOutcome {
  /** The setConfig body to send back (the change is not Applied). */
  command?: {
    geolocation: Record<string, number | boolean>;
    app: Record<string, boolean>;
    preset: PresetName;
  };
  /** Set when this upload applied the change. */
  applied?: { presetChange: PresetChange; preset: PresetName };
  /** Set when this upload was the first to carry the change (now Delivered). */
  delivered?: { presetChange: PresetChange; preset: PresetName };
}

interface PresetRow {
  preset: string;
  change_preset: string | null;
  queued_at: number | null;
  delivered_at: number | null;
  applied_at: number | null;
}

export interface ClaimResult {
  childId: string;
  childToken: string;
  parentName: string;
}

/** Parents, pairing codes and children. Tokens and codes are stored only as SHA-256 hashes. */
export class FamilyStore implements TokenDirectory {
  private readonly db: DatabaseSync;

  /**
   * Shares the file of the point store (same process, short synchronous transactions); what it
   * needs from the point store's tables it asks of `points`.
   */
  constructor(
    path: string,
    private readonly now: () => number,
    private readonly points: Pick<Store, 'lastSeen' | 'journeyDevice'>
  ) {
    if (path !== ':memory:') {
      closeSync(openSync(path, 'a', 0o600));
      chmodSync(path, 0o600);
    }
    this.db = new DatabaseSync(path);
    this.db.exec(`
      PRAGMA busy_timeout = 5000;
      CREATE TABLE IF NOT EXISTS parents (
        id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        token_hash TEXT NOT NULL UNIQUE,
        created_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS pairings (
        code_hash TEXT PRIMARY KEY,
        parent_id TEXT NOT NULL,
        expires_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS children (
        id TEXT PRIMARY KEY,
        parent_id TEXT NOT NULL,
        name TEXT NOT NULL,
        token_hash TEXT NOT NULL UNIQUE,
        created_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS children_parent ON children (parent_id);
      CREATE TABLE IF NOT EXISTS child_presets (
        child_id TEXT PRIMARY KEY,
        preset TEXT NOT NULL,
        change_preset TEXT,
        queued_at INTEGER,
        delivered_at INTEGER,
        applied_at INTEGER
      );
      CREATE TABLE IF NOT EXISTS revoked_child_tokens (
        token_hash TEXT PRIMARY KEY,
        revoked_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS child_pause (
        child_id TEXT PRIMARY KEY,
        paused INTEGER NOT NULL,
        at INTEGER NOT NULL
      );
    `);
  }

  onModuleDestroy(): void {
    this.db.close();
  }

  createParent(name: string): { parentId: string; parentToken: string } {
    const parentId = randomUUID();
    const parentToken = newToken();
    this.db
      .prepare('INSERT INTO parents (id, name, token_hash, created_at) VALUES (?, ?, ?, ?)')
      .run(parentId, name, hashToken(parentToken), this.now());
    return { parentId, parentToken };
  }

  /** A single-use code for this parent, valid 10 minutes. Expired codes are dropped on the way. */
  createPairing(parentId: string): { code: string; expiresAt: number } {
    const now = this.now();
    this.db.prepare('DELETE FROM pairings WHERE expires_at <= ?').run(now);
    const expiresAt = now + PAIRING_TTL_MS;
    for (;;) {
      const code = newPairingCode();
      try {
        this.db
          .prepare('INSERT INTO pairings (code_hash, parent_id, expires_at) VALUES (?, ?, ?)')
          .run(hashCode(code), parentId, expiresAt);
        return { code, expiresAt };
      } catch (e) {
        // A live code with the same hash: draw another.
        if (!/UNIQUE|PRIMARY/i.test(String((e as Error).message))) throw e;
      }
    }
  }

  /** Spends the code and creates the child, or undefined for an unknown, used or expired code. */
  claim(code: string, childName: string): ClaimResult | undefined {
    const now = this.now();
    const hash = hashCode(code);
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const row = this.db
        .prepare(
          `SELECT p.parent_id AS parentId, a.name AS parentName
           FROM pairings p JOIN parents a ON a.id = p.parent_id
           WHERE p.code_hash = ? AND p.expires_at > ?`
        )
        .get(hash, now) as { parentId: string; parentName: string } | undefined;
      if (!row) {
        this.db.exec('ROLLBACK');
        return undefined;
      }
      this.db.prepare('DELETE FROM pairings WHERE code_hash = ?').run(hash);
      const childId = randomUUID();
      const childToken = newToken();
      this.db
        .prepare(
          'INSERT INTO children (id, parent_id, name, token_hash, created_at) VALUES (?, ?, ?, ?, ?)'
        )
        .run(childId, row.parentId, childName, hashToken(childToken), now);
      this.db.exec('COMMIT');
      return { childId, childToken, parentName: row.parentName };
    } catch (e) {
      this.db.exec('ROLLBACK');
      throw e;
    }
  }

  /** A parent's children, oldest first, with when each last uploaded (null: never) and the preset. */
  childrenOf(parentId: string): {
    id: string;
    name: string;
    lastSeenAt: number | null;
    preset: PresetName;
    presetChange: PresetChange | null;
    paused: boolean;
  }[] {
    const rows = this.db
      .prepare(
        `SELECT c.id, c.name, p.preset AS preset, q.paused AS paused,
                p.change_preset, p.queued_at, p.delivered_at, p.applied_at
         FROM children c
         LEFT JOIN child_presets p ON p.child_id = c.id
         LEFT JOIN child_pause q ON q.child_id = c.id
         WHERE c.parent_id = ? ORDER BY c.created_at, c.rowid`
      )
      .all(parentId) as unknown as ({
      id: string;
      name: string;
      paused: number | null;
    } & Partial<PresetRow>)[];
    const seen = this.points.lastSeen(rows.map((r) => r.id));
    return rows.map((r) => ({
      id: r.id,
      name: r.name,
      lastSeenAt: seen.get(r.id) ?? null,
      paused: r.paused === 1,
      preset: parsePreset(r.preset) ?? 'balanced',
      presetChange: r.preset === undefined || r.preset === null ? null : toChange(r as PresetRow),
    }));
  }

  /**
   * Queues a preset change for the child; it replaces a change that was not applied yet (and
   * starts over at Pending). The caller has checked that the parent owns the child.
   */
  queuePreset(
    childId: string,
    preset: PresetName
  ): { presetChange: PresetChange; preset: PresetName } {
    const queuedAt = this.now();
    this.db
      .prepare(
        `INSERT INTO child_presets (child_id, preset, change_preset, queued_at, delivered_at, applied_at)
         VALUES (?, 'balanced', ?, ?, NULL, NULL)
         ON CONFLICT (child_id) DO UPDATE SET
           change_preset = excluded.change_preset, queued_at = excluded.queued_at,
           delivered_at = NULL, applied_at = NULL`
      )
      .run(childId, preset, queuedAt);
    const row = this.db
      .prepare('SELECT preset FROM child_presets WHERE child_id = ?')
      .get(childId) as { preset: string };
    return {
      presetChange: { preset, state: 'pending', queuedAt, deliveredAt: null, appliedAt: null },
      preset: parsePreset(row.preset) ?? 'balanced',
    };
  }

  /**
   * Called for a successful (200) child upload. A change that is not Applied is Applied when the
   * upload's X-Preset equals it, otherwise it is sent again (and marked Delivered the first time).
   */
  onChildUpload(childId: string, xPreset: string | undefined): UploadOutcome {
    const row = this.db.prepare('SELECT * FROM child_presets WHERE child_id = ?').get(childId) as
      PresetRow | undefined;
    const wanted = parsePreset(row?.change_preset);
    if (!row || !wanted || row.applied_at !== null) return {};
    const now = this.now();
    if (parsePreset(xPreset) === wanted) {
      this.db
        .prepare('UPDATE child_presets SET preset = ?, applied_at = ? WHERE child_id = ?')
        .run(wanted, now, childId);
      const updated = this.db
        .prepare('SELECT * FROM child_presets WHERE child_id = ?')
        .get(childId) as unknown as PresetRow;
      return { applied: { presetChange: toChange(updated) as PresetChange, preset: wanted } };
    }
    const command = {
      geolocation: { ...PRESET_GEOLOCATION[wanted] },
      app: { ...PRESET_APP[wanted] },
      preset: wanted,
    };
    if (row.delivered_at !== null) return { command };
    this.db
      .prepare('UPDATE child_presets SET delivered_at = ? WHERE child_id = ?')
      .run(now, childId);
    const updated = this.db
      .prepare('SELECT * FROM child_presets WHERE child_id = ?')
      .get(childId) as unknown as PresetRow;
    return {
      command,
      delivered: {
        presetChange: toChange(updated) as PresetChange,
        preset: parsePreset(updated.preset) ?? 'balanced',
      },
    };
  }

  /** Records that the child paused or resumed tracking; returns the state and its time. */
  /** Sets the pause state; a call that changes nothing keeps the first time and reports changed false. */
  setPaused(childId: string, paused: boolean): { paused: boolean; at: number; changed: boolean } {
    const row = this.db
      .prepare('SELECT paused, at FROM child_pause WHERE child_id = ?')
      .get(childId) as { paused: number; at: number } | undefined;
    if ((row ? row.paused === 1 : false) === paused) {
      return { paused, at: row?.at ?? 0, changed: false };
    }
    const at = this.now();
    this.db
      .prepare(
        `INSERT INTO child_pause (child_id, paused, at) VALUES (?, ?, ?)
         ON CONFLICT (child_id) DO UPDATE SET paused = excluded.paused, at = excluded.at`
      )
      .run(childId, paused ? 1 : 0, at);
    return { paused, at, changed: true };
  }

  /**
   * Removes the child of this parent: its token stops working at once (and is remembered as revoked,
   * see isRevokedChildToken). Its points stay in the point store. False when the parent has no such child.
   */
  unpair(parentId: string, childId: string): boolean {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const child = this.db
        .prepare('SELECT token_hash AS tokenHash FROM children WHERE id = ? AND parent_id = ?')
        .get(childId, parentId) as { tokenHash: string } | undefined;
      const gone = this.db
        .prepare('DELETE FROM children WHERE id = ? AND parent_id = ?')
        .run(childId, parentId);
      if (Number(gone.changes) === 0) {
        this.db.exec('ROLLBACK');
        return false;
      }
      this.db.prepare('DELETE FROM child_presets WHERE child_id = ?').run(childId);
      this.db.prepare('DELETE FROM child_pause WHERE child_id = ?').run(childId);
      if (child) {
        this.db
          .prepare(
            'INSERT OR IGNORE INTO revoked_child_tokens (token_hash, revoked_at) VALUES (?, ?)'
          )
          .run(child.tokenHash, this.now());
      }
      this.db.exec('COMMIT');
      return true;
    } catch (e) {
      this.db.exec('ROLLBACK');
      throw e;
    }
  }

  /** True when this token hash belonged to a child that a parent unpaired (never for an unknown token). */
  isRevokedChildToken(hash: string): boolean {
    return !!this.db.prepare('SELECT 1 FROM revoked_child_tokens WHERE token_hash = ?').get(hash);
  }

  ownsChild(parentId: string, childId: string): boolean {
    return !!this.db
      .prepare('SELECT 1 FROM children WHERE id = ? AND parent_id = ?')
      .get(childId, parentId);
  }

  /** True when the journey belongs to one of this parent's children. */
  ownsJourney(parentId: string, journeyId: number): boolean {
    const deviceId = this.points.journeyDevice(journeyId);
    return deviceId !== undefined && this.ownsChild(parentId, deviceId);
  }

  principalForTokenHash(hash: string): Principal | undefined {
    const parent = this.db
      .prepare('SELECT id, token_hash AS stored FROM parents WHERE token_hash = ?')
      .get(hash) as { id: string; stored: string } | undefined;
    if (parent && sameHash(parent.stored, hash)) return { kind: 'parent', parentId: parent.id };
    const child = this.db
      .prepare(
        'SELECT id, parent_id AS parentId, token_hash AS stored FROM children WHERE token_hash = ?'
      )
      .get(hash) as { id: string; parentId: string; stored: string } | undefined;
    if (child && sameHash(child.stored, hash)) {
      return { kind: 'child', childId: child.id, parentId: child.parentId };
    }
    return undefined;
  }
}

function toChange(row: PresetRow): PresetChange | null {
  const preset = parsePreset(row.change_preset);
  if (!preset) return null;
  const state =
    row.applied_at !== null ? 'applied' : row.delivered_at !== null ? 'delivered' : 'pending';
  return {
    preset,
    state,
    queuedAt: row.queued_at as number,
    deliveredAt: row.delivered_at,
    appliedAt: row.applied_at,
  };
}

const sameHash = (a: string, b: string) =>
  a.length === b.length && timingSafeEqual(Buffer.from(a), Buffer.from(b));

const WINDOW_MS = 60_000;
const PER_IP_LIMIT = 10;

/**
 * Failed-claim throttle. One IP may fail 10 times per 60 s; after that every claim from it is
 * refused until its failures age out. There is no limit across addresses: it would let anyone
 * block pairing for everybody.
 */
export class ClaimLimiter {
  private readonly perIp = new Map<string, number[]>();

  constructor(private readonly now: () => number) {}

  allow(ip: string): boolean {
    const t = this.now();
    this.prune(t);
    return (this.perIp.get(ip)?.length ?? 0) < PER_IP_LIMIT;
  }

  fail(ip: string): void {
    const t = this.now();
    this.prune(t);
    const mine = this.perIp.get(ip) ?? [];
    mine.push(t);
    this.perIp.set(ip, mine);
  }

  private prune(t: number): void {
    const keep = (x: number) => x > t - WINDOW_MS;
    for (const [ip, times] of this.perIp) {
      const left = times.filter(keep);
      if (left.length) this.perIp.set(ip, left);
      else this.perIp.delete(ip);
    }
  }
}
