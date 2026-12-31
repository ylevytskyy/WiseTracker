export type AccessLevel = 'whileUsing' | 'always';

/** What the system currently allows. */
export type AccessState = {
  level: 'always' | 'whileUsing' | 'approximate' | 'none';
  precise: boolean;
  /** Android only: false when notifications are refused, so the End action may be hidden. */
  notificationsAllowed?: boolean;
};

export type JourneyStatusName =
  'starting' | 'active' | 'paused' | 'needsResume' | 'ending' | 'ended';

/** Why a journey is paused, or why a gap started. */
export type PauseReason =
  | 'accessReduced'
  | 'locationServicesOff'
  | 'processEnded'
  /** An accepted location could not be saved; tracking went on. */
  | 'saveFailed'
  /** Android only: the system could not start or keep location updates; the journey needs Resume. */
  | 'trackingFailed';

export type GapInfo = {
  fromMs: number;
  toMs: number | null;
  reason: PauseReason;
};

export type JourneyStatus = {
  id: string;
  owner: string;
  status: JourneyStatusName;
  mode: 'full' | 'limited' | null;
  pauseReason: PauseReason | null;
  needsResume: boolean;
  /** What the host app may offer the user. */
  offers: ('end' | 'resume')[];
  startedAtMs: number;
  deadlineMs: number;
  lastLocationAtMs: number | null;
  gaps: GapInfo[];
  endReason: 'user' | 'timeLimit' | null;
  /** How many locations this journey has saved. Still readable after the journey ends. */
  savedCount: number;
  /** Android only: false when notifications are refused, so the End action may be hidden. */
  notificationsAllowed?: boolean;
};

export type StartJourneyOptions = {
  id: string;
  owner: string;
  /** Positive whole number of milliseconds. */
  timeLimitMs: number;
};

export type GetLocationsOptions = {
  journeyId: string;
  owner: string;
};

/** A saved location, read back for its owner. Never log it. */
export type SavedLocation = {
  /** Stable unique ID (a UUID string) returned when the location was saved. */
  id: string;
  journeyId: string;
  recordedAtMs: number;
  latitude: number;
  longitude: number;
  horizontalAccuracyM?: number;
};

/** Safe to log: counts and times only, never coordinates. */
export type LocationEvent = {
  journeyId: string;
  count: number;
  recordedAtMs: number;
  ageMs: number;
};

export type GapEvent = { journeyId: string } & GapInfo;

export type DelayedEvent = {
  journeyId: string;
  sinceMs: number;
};

/** Something went wrong without a command failing. Safe to log: a stable code only. */
export type ErrorEvent = {
  journeyId: string;
  /**
   * SAVE_FAILED: an accepted location could not be saved (a gap is reported too).
   * TRACKING_FAILED (Android only): the system could not start or keep location updates; the
   * journey pauses with a gap and needs Resume.
   */
  code: 'SAVE_FAILED' | 'TRACKING_FAILED';
};

export type WiseTrackerEvents = {
  status: JourneyStatus;
  location: LocationEvent;
  gap: GapEvent;
  delayed: DelayedEvent;
  error: ErrorEvent;
};

export type WiseTrackerEventName = keyof WiseTrackerEvents;

export type Subscription = { remove(): void };

// MARK: - Milestone 1 Runtime & Bridge Contract types (v5/v4 surface)

export type TrackingMode = 'location' | 'geofences';

/** The `authorization` config group: JWT or SAS access token and how to refresh it. Never log its values. */
export type AuthorizationConfig = {
  /** `JWT` (default) sends `Bearer <accessToken>`; `SAS` sends the token as is. */
  strategy?: 'JWT' | 'SAS';
  accessToken?: string;
  refreshToken?: string;
  refreshUrl?: string;
  /** Body of the refresh POST; `{refreshToken}` inside a value is replaced by the refresh token. */
  refreshPayload?: Record<string, string>;
  /** Headers of the refresh POST (`{}` = none); `{accessToken}` and `{refreshToken}` are replaced. */
  refreshHeaders?: Record<string, string>;
  /** Unix seconds when the access token expires; -1 = unknown. */
  expires?: number;
};

export type AuthorizationErrorCode = `HTTP_${number}` | 'NO_TOKEN' | 'NETWORK' | 'REDIRECT_REFUSED';

/** Payload of the `authorization` event: one per refresh attempt. Token values are never included. */
export type AuthorizationEvent = {
  /** The refresh endpoint answered 2xx. */
  success: boolean;
  /** HTTP status of the refresh endpoint; 0 when there was no response. */
  status: number;
  /** Parsed refresh response (any JSON value, usually an object) with every string under a token-like key replaced by "[REDACTED]". */
  response?: unknown;
  error?: AuthorizationErrorCode;
};

export type TrackingConfig = Record<string, unknown> & {
  reset?: boolean;
  authorization?: AuthorizationConfig;
  geolocation?: Record<string, unknown> & {
    /**
     * Android only: while `startGeofences()` mode runs, keep location updates and a foreground service on (default
     * false). iOS ignores this option.
     */
    geofenceModeHighAccuracy?: boolean;
  };
};

export type TrackingState = Record<string, unknown> & {
  enabled: boolean;
  isMoving: boolean;
  trackingMode: TrackingMode;
  ready: boolean;
  isFirstBoot: boolean;
};

export const DesiredAccuracy = {
  Navigation: -2,
  High: -1,
  Medium: 10,
  Low: 100,
  VeryLow: 1000,
  Lowest: 3000,
} as const;

export type DesiredAccuracyValue =
  (typeof DesiredAccuracy)[keyof typeof DesiredAccuracy] | number | string;

export type CurrentPositionOptions = Record<string, unknown> & {
  samples?: number;
  desiredAccuracy?: number;
  timeout?: number;
  maximumAge?: number;
  persist?: boolean;
  extras?: Record<string, unknown>;
};

export type WatchPositionOptions = Record<string, unknown> & {
  interval?: number;
  desiredAccuracy?: DesiredAccuracyValue;
  persist?: boolean;
  timeout?: number;
  extras?: Record<string, unknown>;
};

export type Geofence = {
  identifier: string;
  latitude: number;
  longitude: number;
  radius: number;
  notifyOnEntry?: boolean;
  notifyOnExit?: boolean;
  notifyOnDwell?: boolean;
  loiteringDelay?: number;
  extras?: Record<string, unknown>;
};

export type StoredGeofence = Geofence & {
  entryState: 0 | 1;
  hits: number;
  stateUpdatedAt: number | null;
};

export type NativeBridgeEvent = {
  name: string;
  payload: { value: unknown };
  watchId: string | null;
};

export type GeofenceAction = 'ENTER' | 'EXIT' | 'DWELL';

export type GeofenceEvent = {
  identifier: string;
  action: GeofenceAction;
  location: Record<string, unknown>;
  extras?: Record<string, unknown>;
  timestamp: string;
};

/** A rejected fix; geofence rejections add `identifier` and `action` and use `trackingAccuracyThreshold: -1`. */
export type LocationFilterEvent = {
  location: Record<string, unknown>;
  reason: string;
  accuracy: number;
  trackingAccuracyThreshold: number;
  identifier?: string;
  action?: GeofenceAction;
};

export type BackgroundTrackingEventMap = {
  location: Record<string, unknown>;
  locationerror: number;
  motionchange: { isMoving: boolean; location: Record<string, unknown> };
  activitychange: { activity: string; confidence: number };
  providerchange: Record<string, unknown>;
  http: { success: boolean; status: number; responseText: string };
  heartbeat: Record<string, unknown>;
  geofence: GeofenceEvent;
  geofenceschange: { on: Record<string, unknown>[]; off: string[] };
  schedule: TrackingState;
  connectivitychange: { connected: boolean };
  powersavechange: boolean;
  enabledchange: boolean;
  authorization: AuthorizationEvent;
  locationfilter: LocationFilterEvent;
  notificationaction: string;
};

export type BackgroundTrackingEventName = keyof BackgroundTrackingEventMap;
