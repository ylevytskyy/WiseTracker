import {
  BadRequestException,
  Body,
  Controller,
  Delete,
  Get,
  HttpCode,
  HttpException,
  Logger,
  NotFoundException,
  Param,
  Post,
  Req,
  UseGuards,
  Inject,
} from '@nestjs/common';
import type { Request } from 'express';

import { CONFIG, type AppConfig } from './config';
import { EventsGateway } from './events.gateway';
import { ClaimLimiter, FamilyStore, normalizeCode } from './family.store';
import { parsePreset } from './presets';
import { Store } from './store';
import { Accepts, TokensGuard, type PrincipalRequest } from './tokens';

const MAX_NAME = 50;

/** A display name: 1 to 50 characters after trimming, no control characters. */
function parseName(v: unknown): string {
  if (typeof v !== 'string') throw new BadRequestException('invalid name');
  const name = v.trim();
  if (!name || name.length > MAX_NAME || /[\u0000-\u001f\u007f]/.test(name)) {
    throw new BadRequestException('invalid name');
  }
  return name;
}

const isObject = (v: unknown): v is Record<string, unknown> =>
  typeof v === 'object' && v !== null && !Array.isArray(v);

@Controller('api')
@UseGuards(TokensGuard)
export class FamilyController {
  private readonly log = new Logger('family');

  constructor(
    private readonly family: FamilyStore,
    private readonly limiter: ClaimLimiter,
    private readonly store: Store,
    private readonly gateway: EventsGateway,
    @Inject(CONFIG) private readonly config: AppConfig
  ) {}

  @Post('parents')
  @Accepts('demo')
  createParent(@Body() body: unknown) {
    const name = parseName(isObject(body) ? body.name : undefined);
    const parent = this.family.createParent(name);
    this.log.log(`parent created id=${parent.parentId}`);
    return parent;
  }

  @Post('pairings')
  @Accepts('parent')
  createPairing(@Req() req: Request & PrincipalRequest) {
    const principal = req.principal;
    if (principal?.kind !== 'parent') throw new BadRequestException();
    const { code, expiresAt } = this.family.createPairing(principal.parentId);
    this.log.log(`pairing created parent=${principal.parentId}`);
    const url = this.config.publicUrl ?? `${req.protocol}://${req.get('host')}`;
    const link = `wisetracker-family://pair?url=${encodeURIComponent(url)}&code=${code}`;
    return { code, expiresAt, link };
  }

  @Get('children')
  @Accepts('parent')
  children(@Req() req: Request & PrincipalRequest) {
    const principal = req.principal;
    if (principal?.kind !== 'parent') throw new BadRequestException();
    return this.family.childrenOf(principal.parentId);
  }

  @Get('children/:id/journeys')
  @Accepts('parent')
  childJourneys(@Req() req: Request & PrincipalRequest, @Param('id') id: string) {
    const principal = req.principal;
    if (principal?.kind !== 'parent') throw new BadRequestException();
    if (!this.family.ownsChild(principal.parentId, id)) throw new NotFoundException();
    return this.store.journeys(id);
  }

  @Post('children/:id/preset')
  @Accepts('parent')
  @HttpCode(202)
  queuePreset(
    @Req() req: Request & PrincipalRequest,
    @Param('id') id: string,
    @Body() body: unknown
  ) {
    const principal = req.principal;
    if (principal?.kind !== 'parent') throw new BadRequestException();
    if (!this.family.ownsChild(principal.parentId, id)) throw new NotFoundException();
    const preset = parsePreset(isObject(body) ? body.preset : undefined);
    if (!preset) throw new BadRequestException('invalid preset');
    const queued = this.family.queuePreset(id, preset);
    this.log.log(`preset queued child=${id} preset=${preset}`);
    this.gateway.publishPreset(id, queued.presetChange, queued.preset);
    return { presetChange: queued.presetChange };
  }

  @Delete('children/:id')
  @Accepts('parent')
  @HttpCode(204)
  unpair(@Req() req: Request & PrincipalRequest, @Param('id') id: string): void {
    const principal = req.principal;
    if (principal?.kind !== 'parent') throw new BadRequestException();
    if (!this.family.unpair(principal.parentId, id)) throw new NotFoundException();
    this.log.log(`unpaired child=${id}`);
    this.gateway.publishUnpaired(id);
  }

  @Post('children/me/pause')
  @Accepts('child')
  @HttpCode(204)
  pause(@Req() req: Request & PrincipalRequest): void {
    this.setPaused(req, true);
  }

  @Post('children/me/resume')
  @Accepts('child')
  @HttpCode(204)
  resume(@Req() req: Request & PrincipalRequest): void {
    this.setPaused(req, false);
  }

  private setPaused(req: Request & PrincipalRequest, paused: boolean): void {
    const principal = req.principal;
    if (principal?.kind !== 'child') throw new BadRequestException();
    const state = this.family.setPaused(principal.childId, paused);
    if (!state.changed) return;
    this.log.log(`${paused ? 'paused' : 'resumed'} child=${principal.childId}`);
    this.gateway.publishPause(principal.childId, state.paused, state.at);
  }

  @Post('pairings/claim')
  @Accepts('none')
  claim(@Req() req: Request, @Body() body: unknown) {
    const ip = req.ip ?? 'unknown';
    if (!this.limiter.allow(ip)) {
      this.log.warn('claim rejected status=429');
      throw new HttpException({ statusCode: 429, message: 'Too Many Requests' }, 429);
    }
    if (!isObject(body) || typeof body.code !== 'string') {
      throw new BadRequestException('invalid claim');
    }
    const name = parseName(body.name);
    const code = normalizeCode(body.code);
    const claimed = code ? this.family.claim(code, name) : undefined;
    if (!claimed) {
      this.limiter.fail(ip);
      this.log.warn('claim rejected status=404');
      throw new NotFoundException();
    }
    this.log.log(`claim ok child=${claimed.childId}`);
    return claimed;
  }
}
