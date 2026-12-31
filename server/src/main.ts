import 'reflect-metadata';
import { networkInterfaces } from 'node:os';
import QRCode from 'qrcode';

import { createApp } from './app';
import { defaultDataDir, resolveToken } from './config';
import { setupLink, startupLines } from './startup';

async function bootstrap(): Promise<void> {
  const port = Number(process.env.PORT ?? 8790);
  const host = process.env.HOST ?? '0.0.0.0';
  const dataDir = defaultDataDir(process.env);
  const token = resolveToken(dataDir, process.env);
  const app = await createApp({ dataDir, token, publicUrl: process.env.PUBLIC_URL });
  await app.listen(port, host);
  const info = {
    host,
    port,
    token,
    publicUrl: process.env.PUBLIC_URL,
    interfaces: networkInterfaces(),
  };
  // Printed to stdout only, like the token lines; never through the Nest Logger.
  const qr = await QRCode.toString(setupLink(info), { type: 'terminal', small: true });
  const lines = startupLines({ ...info, renderQr: () => qr.trimEnd() });
  for (const line of lines) console.log(line);
}

bootstrap().catch((e: unknown) => {
  console.error('startup failed:', e instanceof Error ? e.message : 'unknown error');
  process.exit(1);
});
