import { DynamicModule, Module } from '@nestjs/common';
import { join } from 'node:path';

import { ApiController } from './api.controller';
import { AppConfig, CONFIG } from './config';
import { EventsGateway } from './events.gateway';
import { FamilyController } from './family.controller';
import { ClaimLimiter, FamilyStore } from './family.store';
import { Store } from './store';
import { TokensGuard } from './tokens';

@Module({})
export class AppModule {
  static register(config: AppConfig): DynamicModule {
    return {
      module: AppModule,
      controllers: [ApiController, FamilyController],
      providers: [
        { provide: CONFIG, useValue: config },
        { provide: Store, useFactory: () => new Store(join(config.dataDir, 'locations.sqlite')) },
        {
          provide: FamilyStore,
          inject: [Store],
          useFactory: (store: Store) =>
            new FamilyStore(
              join(config.dataDir, 'locations.sqlite'),
              config.now ?? Date.now,
              store
            ),
        },
        { provide: ClaimLimiter, useFactory: () => new ClaimLimiter(config.now ?? Date.now) },
        TokensGuard,
        EventsGateway,
      ],
    };
  }
}
