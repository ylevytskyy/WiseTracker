import { toGeofenceError, toWiseTrackerError } from './errors';
import WiseTrackerModule from './WiseTrackerModule';
import type {
  BackgroundTrackingEventMap,
  BackgroundTrackingEventName,
  CurrentPositionOptions,
  Geofence,
  NativeBridgeEvent,
  StoredGeofence,
  Subscription,
  TrackingConfig,
  TrackingState,
  WatchPositionOptions,
} from './types';

type Listener = (value: unknown) => void;

type WatchEntry = {
  success: (location: Record<string, unknown>) => void;
  failure?: (code: number) => void;
};

const listeners = new Map<string, Set<Listener>>();
const watches = new Map<string, WatchEntry>();

let nativeSubscription: Subscription | null = null;
let watchCounter = 0;

let errorReporter: (error: unknown) => void = (error) => {
  setTimeout(() => {
    throw error;
  }, 0);
};

function ensureNativeSubscription(): void {
  if (nativeSubscription) return;
  nativeSubscription = WiseTrackerModule.addListener('nativeEvent', handleNativeEvent);
}

function handleNativeEvent(event: NativeBridgeEvent): void {
  const value = event?.payload?.value;

  if (event.watchId) {
    const watch = watches.get(event.watchId);
    if (!watch) return;
    try {
      if (event.name === 'watchposition') {
        watch.success(value as Record<string, unknown>);
      } else if (event.name === 'watchpositionerror') {
        watch.failure?.(value as number);
      }
    } catch (error) {
      errorReporter(error);
    }
    return;
  }

  const bucket = listeners.get(event.name);
  if (!bucket || bucket.size === 0) return;
  for (const listener of [...bucket]) {
    try {
      listener(value);
    } catch (error) {
      errorReporter(error);
    }
  }
}

function newWatchId(): string {
  watchCounter += 1;
  const rand = Math.random().toString(36).slice(2, 10);
  return `wt-watch-${watchCounter}-${rand}`;
}

function addInternal(name: string, listener: Listener): Subscription {
  ensureNativeSubscription();
  const entry: Listener = (value) => listener(value);
  let set = listeners.get(name);
  if (!set) {
    set = new Set<Listener>();
    listeners.set(name, set);
  }
  set.add(entry);
  let active = true;
  return {
    remove() {
      if (!active) return;
      active = false;
      set?.delete(entry);
    },
  };
}

async function callNative<T>(fn: () => Promise<T>): Promise<T> {
  try {
    return await fn();
  } catch (e) {
    throw toWiseTrackerError(e);
  }
}

async function callGeofence<T>(fn: () => Promise<T>): Promise<T> {
  try {
    return await fn();
  } catch (e) {
    throw toGeofenceError(e);
  }
}

export class BackgroundTracking {
  static ready(config: TrackingConfig = {}): Promise<TrackingState> {
    ensureNativeSubscription();
    return callNative(() => WiseTrackerModule.ready(config));
  }

  static setConfig(config: TrackingConfig): Promise<TrackingState> {
    return callNative(() => WiseTrackerModule.setConfig(config));
  }

  static reset(config: TrackingConfig = {}): Promise<TrackingState> {
    return callNative(() => WiseTrackerModule.reset(config));
  }

  static getState(): Promise<TrackingState> {
    return callNative(() => WiseTrackerModule.getState());
  }

  static start(): Promise<TrackingState> {
    return callNative(() => WiseTrackerModule.start());
  }

  static stop(): Promise<TrackingState> {
    return callNative(() => WiseTrackerModule.stop());
  }

  static startGeofences(): Promise<TrackingState> {
    return callNative(() => WiseTrackerModule.startGeofences());
  }

  static changePace(isMoving: boolean): Promise<TrackingState> {
    return callNative(() => WiseTrackerModule.changePace(Boolean(isMoving)));
  }

  static getCurrentPosition(
    options: CurrentPositionOptions = {}
  ): Promise<Record<string, unknown>> {
    ensureNativeSubscription();
    return callNative(() => WiseTrackerModule.getCurrentPosition(options));
  }

  static getOdometer(): Promise<number> {
    return callNative(() => WiseTrackerModule.getOdometer());
  }

  static setOdometer(value: number): Promise<Record<string, unknown>> {
    return callNative(() => WiseTrackerModule.setOdometer(value));
  }

  static resetOdometer(): Promise<Record<string, unknown>> {
    return callNative(() => WiseTrackerModule.resetOdometer());
  }

  /**
   * Uploads the queued locations now and resolves with the uploaded rows, in upload order.
   * Rejects with `NO_URL` (nothing deleted) or `SYNC_FAILED` (with `status`; 0 = network/timeout).
   */
  static sync(): Promise<Record<string, unknown>[]> {
    return callNative(() => WiseTrackerModule.sync());
  }

  /**
   * Deletes every location still queued for upload and resolves with how many rows were deleted (0 when the
   * queue was empty). Works in Debug and Release builds. Rows an upload has already claimed are deleted too:
   * a request already on the wire may still reach the server, but nothing queued is sent after this resolves
   * and a later `sync()` finds the queue empty. Geofences, config and the odometer are untouched.
   */
  static destroyLocations(): Promise<number> {
    return callNative(() => WiseTrackerModule.destroyLocations());
  }

  static addGeofence(geofence: Geofence): Promise<boolean> {
    return callGeofence(() => WiseTrackerModule.addGeofence(geofence));
  }

  static addGeofences(geofences: Geofence[]): Promise<boolean> {
    return callGeofence(() => WiseTrackerModule.addGeofences(geofences));
  }

  static removeGeofence(identifier: string): Promise<boolean> {
    return callGeofence(() => WiseTrackerModule.removeGeofence(identifier));
  }

  /** No argument (or `null`) removes every geofence; an array removes just those, so `[]` removes nothing. */
  static removeGeofences(identifiers?: string[] | null): Promise<boolean> {
    if (identifiers == null) {
      return callGeofence(() => WiseTrackerModule.removeAllGeofences());
    }
    const copy = [...identifiers];
    return callGeofence(() => WiseTrackerModule.removeGeofences(copy));
  }

  static getGeofences(): Promise<StoredGeofence[]> {
    return callGeofence(() => WiseTrackerModule.getGeofences());
  }

  static getGeofence(identifier: string): Promise<StoredGeofence> {
    return callGeofence(() => WiseTrackerModule.getGeofence(identifier));
  }

  static geofenceExists(identifier: string): Promise<boolean> {
    return callGeofence(() => WiseTrackerModule.geofenceExists(identifier));
  }

  static async watchPosition(
    success: (location: Record<string, unknown>) => void,
    failure?: (code: number) => void,
    options: WatchPositionOptions = {}
  ): Promise<Subscription> {
    ensureNativeSubscription();
    const watchId = newWatchId();
    watches.set(watchId, { success, failure });
    try {
      await callNative(() => WiseTrackerModule.watchPosition(watchId, options));
    } catch (error) {
      watches.delete(watchId);
      throw error;
    }

    let active = true;
    return {
      remove() {
        if (!active) return;
        active = false;
        watches.delete(watchId);
        void WiseTrackerModule.stopWatchPosition(watchId).catch(() => {});
      },
    };
  }

  static addEventListener<K extends BackgroundTrackingEventName>(
    name: K,
    listener: (event: BackgroundTrackingEventMap[K]) => void
  ): Subscription {
    return addInternal(name, listener as Listener);
  }

  static onLocation(
    success: (location: Record<string, unknown>) => void,
    failure?: (code: number) => void
  ): Subscription {
    const locSub = addInternal('location', success as Listener);
    const errSub = failure ? addInternal('locationerror', failure as Listener) : undefined;
    return {
      remove() {
        locSub.remove();
        errSub?.remove();
      },
    };
  }

  static onMotionChange(
    listener: (event: BackgroundTrackingEventMap['motionchange']) => void
  ): Subscription {
    return addInternal('motionchange', listener as Listener);
  }

  static onActivityChange(
    listener: (event: BackgroundTrackingEventMap['activitychange']) => void
  ): Subscription {
    return addInternal('activitychange', listener as Listener);
  }

  static onProviderChange(
    listener: (event: BackgroundTrackingEventMap['providerchange']) => void
  ): Subscription {
    return addInternal('providerchange', listener as Listener);
  }

  static onHttp(listener: (event: BackgroundTrackingEventMap['http']) => void): Subscription {
    return addInternal('http', listener as Listener);
  }

  static onHeartbeat(
    listener: (event: BackgroundTrackingEventMap['heartbeat']) => void
  ): Subscription {
    return addInternal('heartbeat', listener as Listener);
  }

  static onGeofence(
    listener: (event: BackgroundTrackingEventMap['geofence']) => void
  ): Subscription {
    return addInternal('geofence', listener as Listener);
  }

  static onGeofencesChange(
    listener: (event: BackgroundTrackingEventMap['geofenceschange']) => void
  ): Subscription {
    return addInternal('geofenceschange', listener as Listener);
  }

  static onSchedule(
    listener: (event: BackgroundTrackingEventMap['schedule']) => void
  ): Subscription {
    return addInternal('schedule', listener as Listener);
  }

  static onConnectivityChange(
    listener: (event: BackgroundTrackingEventMap['connectivitychange']) => void
  ): Subscription {
    return addInternal('connectivitychange', listener as Listener);
  }

  static onPowerSaveChange(
    listener: (event: BackgroundTrackingEventMap['powersavechange']) => void
  ): Subscription {
    return addInternal('powersavechange', listener as Listener);
  }

  static onEnabledChange(
    listener: (event: BackgroundTrackingEventMap['enabledchange']) => void
  ): Subscription {
    return addInternal('enabledchange', listener as Listener);
  }

  static onAuthorization(
    listener: (event: BackgroundTrackingEventMap['authorization']) => void
  ): Subscription {
    return addInternal('authorization', listener as Listener);
  }

  static onLocationFilter(
    listener: (event: BackgroundTrackingEventMap['locationfilter']) => void
  ): Subscription {
    return addInternal('locationfilter', listener as Listener);
  }

  static onNotificationAction(
    listener: (event: BackgroundTrackingEventMap['notificationaction']) => void
  ): Subscription {
    return addInternal('notificationaction', listener as Listener);
  }

  static removeListeners(): void {
    listeners.clear();
    for (const watchId of [...watches.keys()]) {
      watches.delete(watchId);
      void WiseTrackerModule.stopWatchPosition(watchId).catch(() => {});
    }
  }

  /** @internal Test hook to capture isolated listener exceptions without unhandled timer throws. */
  static _setErrorReporter(reporter: (error: unknown) => void): () => void {
    const previous = errorReporter;
    errorReporter = reporter;
    return () => {
      errorReporter = previous;
    };
  }
}
