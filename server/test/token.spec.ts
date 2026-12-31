import { spawn } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, statSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { resolveToken } from '../src/config';

describe('resolveToken', () => {
  let dir: string;
  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), 'wt-tok-'));
  });
  afterEach(() => rmSync(dir, { recursive: true, force: true }));

  it('generates a token on first start, stores it with mode 0600 and reuses it', () => {
    const t1 = resolveToken(dir, {});
    expect(t1).toMatch(/^[A-Za-z0-9_-]{32,}$/);
    expect(readFileSync(join(dir, 'token'), 'utf8').trim()).toBe(t1);
    expect(statSync(join(dir, 'token')).mode & 0o777).toBe(0o600);
    expect(resolveToken(dir, {})).toBe(t1);
  });

  it('tightens an existing token file to 0600 and reuses its content', () => {
    writeFileSync(join(dir, 'token'), 'old-token\n', { mode: 0o644 });
    expect(resolveToken(dir, {})).toBe('old-token');
    expect(statSync(join(dir, 'token')).mode & 0o777).toBe(0o600);
  });

  it('keeps an existing token file untouched', () => {
    const data = join(dir, 'data');
    mkdirSync(data);
    writeFileSync(join(data, 'token'), 'winner\n');
    expect(resolveToken(data, {})).toBe('winner');
    expect(readFileSync(join(data, 'token'), 'utf8').trim()).toBe('winner');
  });

  it('waits for a token another process is still writing instead of overwriting it', () => {
    const file = join(dir, 'token');
    writeFileSync(file, '');
    const script = `setTimeout(() => require('fs').writeFileSync(process.argv[1], 'from-peer\\n'), 150)`;
    spawn(process.execPath, ['-e', script, file], { stdio: 'ignore' }).unref();
    expect(resolveToken(dir, {})).toBe('from-peer');
    expect(readFileSync(file, 'utf8').trim()).toBe('from-peer');
  });

  it('fails with a clear error and leaves the file alone when the token file stays empty', () => {
    const file = join(dir, 'token');
    writeFileSync(file, '');
    expect(() => resolveToken(dir, {})).toThrow(/token file .* empty/);
    expect(readFileSync(file, 'utf8')).toBe('');
  });

  it('creates the data dir with mode 0700', () => {
    const data = join(dir, 'new', 'data');
    resolveToken(data, {});
    expect(statSync(data).mode & 0o777).toBe(0o700);
  });

  it('lets DEMO_TOKEN override the stored token without rewriting it', () => {
    const t1 = resolveToken(dir, {});
    expect(resolveToken(dir, { DEMO_TOKEN: 'custom' })).toBe('custom');
    expect(readFileSync(join(dir, 'token'), 'utf8').trim()).toBe(t1);
  });
});
