import { randomBytes } from 'node:crypto';
import { chmodSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { isAbsolute, join, resolve } from 'node:path';

export interface AppConfig {
  dataDir: string;
  token: string;
  /** Public origin of this server (PUBLIC_URL); put in pairing links. */
  publicUrl?: string;
  /** Clock in epoch ms; tests inject one. */
  now?: () => number;
}

export const CONFIG = Symbol('CONFIG');

const EMPTY_WAIT_MS = 500;

/** DEMO_TOKEN wins; else the stored token; else a new one saved with mode 0600. */
export function resolveToken(dataDir: string, env: { DEMO_TOKEN?: string }): string {
  if (env.DEMO_TOKEN) return env.DEMO_TOKEN;
  mkdirSync(dataDir, { recursive: true, mode: 0o700 });
  const file = join(dataDir, 'token');
  const token = randomBytes(32).toString('base64url');
  try {
    // 'wx': never clobber a token another process (or an earlier run) already wrote.
    writeFileSync(file, token + '\n', { flag: 'wx', mode: 0o600 });
    chmodSync(file, 0o600);
    return token;
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code !== 'EEXIST') throw e;
  }
  chmodSync(file, 0o600);
  // The file exists but may be empty while another process is mid-write: wait, never overwrite.
  const deadline = Date.now() + EMPTY_WAIT_MS;
  for (;;) {
    const stored = readFileSync(file, 'utf8').trim();
    if (stored) return stored;
    if (Date.now() >= deadline) {
      throw new Error(`token file ${file} is empty; remove it or set DEMO_TOKEN`);
    }
    Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 25);
  }
}

export function defaultDataDir(env: { DATA_DIR?: string }): string {
  if (!env.DATA_DIR) return resolve(__dirname, '..', 'data');
  return isAbsolute(env.DATA_DIR) ? env.DATA_DIR : resolve(env.DATA_DIR);
}
