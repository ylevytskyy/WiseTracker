import { NativeModule, requireNativeModule } from 'expo';

import type {
  AccessLevel,
  AccessState,
  CurrentPositionOptions,
  Geofence,
  GetLocationsOptions,
  JourneyStatus,
  NativeBridgeEvent,
  SavedLocation,
  StartJourneyOptions,
  StoredGeofence,
  TrackingConfig,
  TrackingState,
  WatchPositionOptions,
  WiseTrackerEvents,
} from './types';

type NativeModuleEvents = {
  [K in keyof WiseTrackerEvents]: (payload: WiseTrackerEvents[K]) => void;
} & {
  nativeEvent: (event: NativeBridgeEvent) => void;
};

declare class WiseTrackerModule extends NativeModule<NativeModuleEvents> {
  getLibraryVersion(): string;
  requestAccess(level: AccessLevel): Promise<AccessState>;
  /** Android only. */
  isIgnoringBatteryOptimizations(): Promise<boolean>;
  /** Android only. */
  requestIgnoreBatteryOptimizations(): Promise<boolean>;
  startJourney(options: StartJourneyOptions): Promise<JourneyStatus>;
  endJourney(id: string): Promise<JourneyStatus>;
  resumeJourney(id: string): Promise<JourneyStatus>;
  getStatus(): Promise<JourneyStatus | null>;
  getLocations(options: GetLocationsOptions): Promise<SavedLocation[]>;

  ready(config: TrackingConfig): Promise<TrackingState>;
  setConfig(config: TrackingConfig): Promise<TrackingState>;
  reset(config: TrackingConfig): Promise<TrackingState>;
  getState(): Promise<TrackingState>;
  start(): Promise<TrackingState>;
  stop(): Promise<TrackingState>;
  startGeofences(): Promise<TrackingState>;
  changePace(isMoving: boolean): Promise<TrackingState>;
  getCurrentPosition(options: CurrentPositionOptions): Promise<Record<string, unknown>>;
  watchPosition(watchId: string, options: WatchPositionOptions): Promise<void>;
  stopWatchPosition(watchId: string): Promise<boolean>;
  getOdometer(): Promise<number>;
  setOdometer(value: number): Promise<Record<string, unknown>>;
  resetOdometer(): Promise<Record<string, unknown>>;
  sync(): Promise<Record<string, unknown>[]>;
  destroyLocations(): Promise<number>;
  addGeofence(geofence: Geofence): Promise<boolean>;
  addGeofences(geofences: Geofence[]): Promise<boolean>;
  removeGeofence(identifier: string): Promise<boolean>;
  removeGeofences(identifiers: string[]): Promise<boolean>;
  removeAllGeofences(): Promise<boolean>;
  getGeofences(): Promise<StoredGeofence[]>;
  getGeofence(identifier: string): Promise<StoredGeofence>;
  geofenceExists(identifier: string): Promise<boolean>;
}

export default requireNativeModule<WiseTrackerModule>('WiseTracker');
