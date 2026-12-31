import { Inject } from '@nestjs/common';
import {
  ConnectedSocket,
  MessageBody,
  OnGatewayInit,
  SubscribeMessage,
  WebSocketGateway,
  WebSocketServer,
} from '@nestjs/websockets';
import type { Server, Socket } from 'socket.io';

import { CONFIG, type AppConfig } from './config';
import { FamilyStore, type PresetChange } from './family.store';
import type { PresetName } from './presets';
import { IngestResult, Store } from './store';
import { resolvePrincipal, type Principal } from './tokens';
import { isValidDeviceId } from './validate';

const room = (deviceId: string) => `device:${deviceId}`;
const ADMIN_ROOM = 'admin';

/** The principal the handshake resolved; only demo and parent sockets exist. */
const principalOf = (client: Socket) => (client.data as { principal?: Principal }).principal;

const leaveDeviceRooms = (client: Socket) => {
  for (const r of client.rooms) if (r.startsWith('device:')) client.leave(r);
};

@WebSocketGateway()
export class EventsGateway implements OnGatewayInit {
  @WebSocketServer() private server!: Server;

  constructor(
    @Inject(CONFIG) private readonly config: AppConfig,
    private readonly store: Store,
    private readonly family: FamilyStore
  ) {}

  afterInit(server: Server): void {
    server.use((socket, next) => {
      const token = (socket.handshake.auth as { token?: unknown } | undefined)?.token;
      const principal =
        typeof token === 'string'
          ? resolvePrincipal(token, this.config.token, this.family)
          : undefined;
      // A child token is for uploads only; it gets no live channel.
      if (principal && principal.kind !== 'child') {
        (socket.data as { principal?: Principal }).principal = principal;
        next();
      } else {
        next(new Error('unauthorized'));
      }
    });
    server.on('connection', (socket) => {
      if (principalOf(socket)?.kind === 'demo') socket.join(ADMIN_ROOM);
    });
  }

  @SubscribeMessage('subscribe')
  subscribe(@ConnectedSocket() client: Socket, @MessageBody() body: unknown): { ok: boolean } {
    if (principalOf(client)?.kind !== 'demo') return { ok: false };
    const id = (body as { deviceId?: unknown } | null)?.deviceId;
    if (typeof id !== 'string' || !isValidDeviceId(id)) return { ok: false };
    leaveDeviceRooms(client);
    client.join(room(id));
    return { ok: true };
  }

  /**
   * A parent follows one of its own children; anything else is ignored (and keeps the previous
   * watch). Answers { ok } to an acknowledgement callback: true once the room is joined.
   */
  @SubscribeMessage('watch')
  watch(@ConnectedSocket() client: Socket, @MessageBody() body: unknown): { ok: boolean } {
    const principal = principalOf(client);
    if (principal?.kind !== 'parent') return { ok: false };
    const id = (body as { deviceId?: unknown } | null)?.deviceId;
    if (typeof id !== 'string' || !this.family.ownsChild(principal.parentId, id)) {
      return { ok: false };
    }
    leaveDeviceRooms(client);
    client.join(room(id));
    return { ok: true };
  }

  /** A child's preset change was queued, delivered or applied: tell the parents watching it. */
  publishPreset(deviceId: string, presetChange: PresetChange, preset: PresetName): void {
    this.server?.to(room(deviceId)).emit('preset', { deviceId, presetChange, preset });
  }

  /** The child paused or resumed tracking. */
  publishPause(deviceId: string, paused: boolean, at: number): void {
    this.server?.to(room(deviceId)).emit('pause', { deviceId, paused, at });
  }

  /** The child was unpaired: tell the room, then empty it so nobody hears more of that id. */
  publishUnpaired(deviceId: string): void {
    if (!this.server) return;
    this.server.to(room(deviceId)).emit('unpaired', { deviceId });
    this.server.in(room(deviceId)).socketsLeave(room(deviceId));
  }

  publish(deviceId: string, result: IngestResult): void {
    if (!this.server) return;
    const target = this.server.to(room(deviceId));
    for (const j of result.newJourneys) target.emit('journey', { deviceId, journey: j });
    for (const p of result.points)
      target.emit('location', { deviceId, journeyId: p.journeyId, point: p.point });
    if (result.newDevice) this.server.to(ADMIN_ROOM).emit('devices', this.store.devices());
  }
}
