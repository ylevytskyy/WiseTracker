import {
  CanActivate,
  ExecutionContext,
  Injectable,
  SetMetadata,
  UnauthorizedException,
} from '@nestjs/common';
import { Reflector } from '@nestjs/core';
import { createHash, randomBytes } from 'node:crypto';

import { tokensMatch } from './auth';

export type Principal =
  | { kind: 'demo' }
  | { kind: 'parent'; parentId: string }
  | { kind: 'child'; childId: string; parentId: string };

export type Accepted = Principal['kind'] | 'none';

/** Looks up parent and child tokens by their SHA-256 hash. */
export interface TokenDirectory {
  principalForTokenHash(hash: string): Principal | undefined;
}

export interface PrincipalRequest {
  principal?: Principal;
}

/** A new random 256-bit token, base64url. */
export const newToken = (): string => randomBytes(32).toString('base64url');

/** What is stored instead of a token. */
export const hashToken = (token: string): string =>
  createHash('sha256').update(token).digest('hex');

/** The demo token, else a parent or child token; undefined when none matches. */
export function resolvePrincipal(
  token: string | undefined,
  demoToken: string,
  directory: TokenDirectory
): Principal | undefined {
  if (token === undefined) return undefined;
  if (tokensMatch(token, demoToken)) return { kind: 'demo' };
  return directory.principalForTokenHash(hashToken(token));
}

const ACCEPTS = 'tokens:accepts';

/** The token kinds a route (or controller) accepts; `'none'` means no token is needed. */
export const Accepts = (...kinds: Accepted[]) => SetMetadata(ACCEPTS, kinds);

/** The /api middleware in app.ts resolves the token; this checks the kind per route. */
@Injectable()
export class TokensGuard implements CanActivate {
  constructor(private readonly reflector: Reflector) {}

  canActivate(context: ExecutionContext): boolean {
    const accepted = this.reflector.getAllAndOverride<Accepted[] | undefined>(ACCEPTS, [
      context.getHandler(),
      context.getClass(),
    ]);
    if (accepted?.includes('none')) return true;
    const principal = context.switchToHttp().getRequest<PrincipalRequest>().principal;
    if (!principal || !accepted?.includes(principal.kind)) throw new UnauthorizedException();
    return true;
  }
}
