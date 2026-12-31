import {
  BadRequestException,
  Controller,
  Get,
  Headers,
  HttpCode,
  Logger,
  NotFoundException,
  Param,
  ParseIntPipe,
  Post,
  Body,
  Req,
  UseGuards,
} from '@nestjs/common';
import type { Request } from 'express';

import { EventsGateway } from './events.gateway';
import { FamilyStore } from './family.store';
import { Store } from './store';
import { Accepts, TokensGuard, type PrincipalRequest } from './tokens';
import { InvalidRecordError, extractRecords, isValidDeviceId } from './validate';

function deviceId(raw: string | undefined): string {
  if (raw === undefined) return 'default';
  if (!isValidDeviceId(raw)) throw new BadRequestException('invalid device id');
  return raw;
}

@Controller('api')
@UseGuards(TokensGuard)
@Accepts('demo')
export class ApiController {
  private readonly log = new Logger('ingest');

  constructor(
    private readonly store: Store,
    private readonly gateway: EventsGateway,
    private readonly family: FamilyStore
  ) {}

  @Post('locations')
  @HttpCode(200)
  @Accepts('demo', 'child')
  ingest(
    @Req() req: Request & PrincipalRequest,
    @Headers('x-device-id') header: string | undefined,
    @Headers('x-preset') xPreset: string | undefined,
    @Body() body: unknown
  ) {
    // A child token fixes the device id: X-Device-Id is not even looked at.
    const id = req.principal?.kind === 'child' ? req.principal.childId : deviceId(header);
    let records;
    try {
      records = extractRecords(body);
    } catch (e) {
      if (e instanceof InvalidRecordError) {
        this.log.warn(`rejected device=${id} reason="${e.message}"`);
        throw new BadRequestException(e.message);
      }
      throw e;
    }
    const result = this.store.ingest(id, records);
    this.log.log(`device=${id} stored=${result.stored} duplicates=${result.duplicates}`);
    this.gateway.publish(id, result);
    const response: Record<string, unknown> = {
      stored: result.stored,
      duplicates: result.duplicates,
    };
    if (req.principal?.kind === 'child') {
      // Only a 200 gets here. The command is never logged: it holds the token.
      const outcome = this.family.onChildUpload(id, xPreset);
      if (outcome.applied) {
        this.log.log(`preset applied child=${id} preset=${outcome.applied.preset}`);
        this.gateway.publishPreset(id, outcome.applied.presetChange, outcome.applied.preset);
      }
      if (outcome.command) {
        if (outcome.delivered) {
          this.log.log(`preset delivered child=${id} preset=${outcome.command.preset}`);
          this.gateway.publishPreset(id, outcome.delivered.presetChange, outcome.delivered.preset);
        }
        response.background_geolocation = [
          [
            'setConfig',
            {
              geolocation: outcome.command.geolocation,
              app: outcome.command.app,
              http: {
                headers: {
                  Authorization: req.headers.authorization,
                  'X-Preset': outcome.command.preset,
                },
              },
            },
          ],
        ];
      }
    }
    return response;
  }

  @Get('devices')
  devices() {
    return this.store.devices();
  }

  @Get('devices/:id/journeys')
  journeys(@Param('id') id: string) {
    if (!isValidDeviceId(id)) throw new BadRequestException('invalid device id');
    return this.store.journeys(id);
  }

  @Get('journeys/:id/points')
  @Accepts('demo', 'parent')
  points(@Req() req: PrincipalRequest, @Param('id', ParseIntPipe) id: number) {
    const principal = req.principal;
    // A parent reads only journeys of its own children; anything else looks like no journey.
    if (principal?.kind === 'parent' && !this.family.ownsJourney(principal.parentId, id)) {
      throw new NotFoundException();
    }
    return this.store.points(id);
  }
}
