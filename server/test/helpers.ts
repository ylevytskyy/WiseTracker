import { INestApplication } from '@nestjs/common';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import 'reflect-metadata';
import { createApp } from '../src/app';

export const TOKEN = 'test-token-0123456789';

export interface Running {
  app: INestApplication;
  url: string;
  dataDir: string;
  close: () => Promise<void>;
}

export async function startApp(
  opts: {
    dataDir?: string;
    token?: string | null;
    publicUrl?: string;
    now?: () => number;
    /** Interface to listen on (default 127.0.0.1); the URL still points at loopback. */
    host?: string;
  } = {}
): Promise<Running> {
  const dataDir = opts.dataDir ?? mkdtempSync(join(tmpdir(), 'wt-demo-'));
  const app = await createApp({
    dataDir,
    token: opts.token ?? TOKEN,
    publicUrl: opts.publicUrl,
    now: opts.now,
  });
  await app.listen(0, opts.host ?? '127.0.0.1');
  const url = (await app.getUrl()).replace('[::1]', '127.0.0.1');
  return {
    app,
    url,
    dataDir,
    close: async () => {
      await app.close();
      if (!opts.dataDir) rmSync(dataDir, { recursive: true, force: true });
    },
  };
}

let n = 0;
export const rec = (over: Record<string, unknown> = {}) => ({
  uuid: `uuid-${++n}-${Math.random().toString(36).slice(2)}`,
  timestamp: '2026-12-07T10:00:00.000Z',
  coords: { latitude: 50.4501, longitude: 30.5234, accuracy: 5, speed: 1.5, heading: 90 },
  is_moving: true,
  event: null,
  odometer: 10,
  ...over,
});
