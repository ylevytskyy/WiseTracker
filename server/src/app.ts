import { NestFactory } from '@nestjs/core';
import { NestExpressApplication } from '@nestjs/platform-express';
import { json, type NextFunction, type Request, type Response } from 'express';
import { mkdirSync } from 'node:fs';
import { dirname, join } from 'node:path';

import { AppModule } from './app.module';
import { bearer } from './auth';
import type { AppConfig } from './config';
import { SafeErrorFilter } from './errors.filter';
import { FamilyStore } from './family.store';
import { securityHeaders } from './security';
import { hashToken, resolvePrincipal, type PrincipalRequest } from './tokens';

export type { AppConfig };

export interface CreateAppOptions {
  dataDir: string;
  token?: string;
  publicUrl?: string;
  now?: () => number;
}

const CLAIM_BODY_LIMIT = '4kb';
const claimBody = json({ limit: CLAIM_BODY_LIMIT });
const isUpload = (req: Request) => req.method === 'POST' && /^\/locations\/?$/i.test(req.path);
/** RPC commands for the tracking library: a child unpaired while its app is dead stops and drops its queue. */
const REVOKED_CHILD_BODY = { background_geolocation: [['stop'], ['destroyLocations']] };
const isClaim = (req: Request) => req.method === 'POST' && /^\/pairings\/claim\/?$/i.test(req.path);

export async function createApp(
  opts: CreateAppOptions & { token: string }
): Promise<NestExpressApplication> {
  mkdirSync(opts.dataDir, { recursive: true, mode: 0o700 });
  const app = await NestFactory.create<NestExpressApplication>(
    AppModule.register({
      dataDir: opts.dataDir,
      token: opts.token,
      publicUrl: opts.publicUrl?.trim().replace(/\/+$/, '') || undefined,
      now: opts.now,
    }),
    {
      bodyParser: false,
    }
  );
  app.getHttpAdapter().getInstance().disable('x-powered-by');
  // Only the local ngrok agent may set X-Forwarded-For; a LAN peer cannot spoof its IP.
  app.set('trust proxy', 'loopback');
  const family = app.get(FamilyStore);
  app.use(securityHeaders);
  // Authenticate /api before the body is read, so unauthenticated big or malformed bodies get 401.
  // The one exception is claiming a pairing code, which has no token and a small body limit.
  app.use('/api', (req: Request, res: Response, next: NextFunction) => {
    if (isClaim(req)) {
      claimBody(req, res, next);
      return;
    }
    const token = bearer(req.headers.authorization);
    const principal = resolvePrincipal(token, opts.token, family);
    if (principal) {
      (req as Request & PrincipalRequest).principal = principal;
      next();
    } else {
      // Discard the unread body and answer once it is consumed (or after 5 s), so the client
      // reads the 401 instead of a connection reset.
      // An upload with the token of an unpaired child also carries the stop commands the library runs.
      const revoked =
        token !== undefined && isUpload(req) && family.isRevokedChildToken(hashToken(token));
      const reply = () => {
        clearTimeout(timer);
        if (res.headersSent) return;
        res
          .status(401)
          .json(revoked ? REVOKED_CHILD_BODY : { statusCode: 401, message: 'Unauthorized' });
      };
      const timer = setTimeout(reply, 5000);
      req.once('end', reply);
      req.resume();
    }
  });
  app.useBodyParser('json', { limit: '5mb' });
  app.useGlobalFilters(new SafeErrorFilter());
  app.useStaticAssets(join(__dirname, '..', 'public'));
  app.useStaticAssets(join(dirname(require.resolve('leaflet/package.json')), 'dist'), {
    prefix: '/vendor/leaflet/',
  });
  app.enableShutdownHooks();
  return app;
}
