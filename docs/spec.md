# WiseTracker: Architecture & Feature Specification

**Status:** revised on 2026-12-03 to adhere faithfully to the full 8-phase behavioral architecture reconstructed from Transistor Software's `react-native-background-geolocation` (v5.9.1) from public documentation, changelogs and the open-source bridge; no vendor binaries were used.

Terms are defined in [CONTEXT.md](CONTEXT.md).
---

## 1. Goal & Scope

Build **WiseTracker**, a production-grade, independent background location library for Expo / React Native (New Architecture, iOS 16.4+, Android 10+) with a diagnostic example app and local test server.

WiseTracker implements the full behavioral surface of a mature background geolocation engine:
- Native-first architecture with serialized state management and crash-safe recovery
- Two-state motion state machine (moving / stationary) with battery-saving stop detection
- Multiplexed location acquisition, speed-based distance elasticity, multi-policy filtering, and cross-platform Kalman odometer
- Crash-safe SQLite persistence, claim-based serial HTTP sync, templating, JWT/SAS token refresh, and server-to-device RPC
- Infinite circular and polygon geofencing with spatial proximity, transition verification, dwell, and missed-visit recovery
- OS survival across backgrounding, suspension, termination, Doze, Android 12–15 FGS limits, reboots, and Android Headless JS
- Scheduled tracking windows, SQLite diagnostic logging, permissions coordination, and provider/connectivity/power monitoring

### Independent Implementation Rules
- **No vendor binaries or decompilation:** All native Swift, Kotlin, and TypeScript code is written independently from public behavior, OS documentation, and the 8-phase behavioral reconstruction. No `.xcframework`, Maven AAR, or JNI binary is decompiled or reused.
- **No licence check:** Licence validation is out of scope.
- **Deliberate safety improvements over vendor quirks** (from Phase 8 §8.1):
  1. Unique JS-generated string `watchId`s for `watchPosition` (fixing Android's `-1` and shared watch events).
  2. Separate `removeAllGeofences()` from `removeGeofences(ids)` so an empty array removes nothing.
  3. Same-origin HTTPS credential guard on `uploadLog` unless explicitly approved.
  4. Size-limited `getLog()` and full redaction of auth headers, tokens, refresh bodies, and production coordinates in logs.
  5. Temporary-geofence Android 14+ FGS workaround disabled by default (Play policy risk).
  6. Never ship `debug: true` or iOS `audio` background mode in production builds.

---

## 2. System Architecture & Boundaries (Phase 1)

### 2.1 Layers
1. **JavaScript / TypeScript API (`packages/wisetracker/src/`):** Thin typed wrapper over the native module. Normalizes v5 compound config (`geolocation`, `activity`, `http`, `persistence`, `app`, `logger`, `geolocation.filter`) and legacy v4 flat keys (v5 takes precedence with a warning), manages listener subscriptions with error isolation, and generates watch IDs. Owns **no** tracking state or decisions.
2. **Native Bridge (Expo Module / TurboModule):** Type conversion (`NSDictionary` / `ReadableMap` copied synchronously before leaving the caller thread), readiness flag, event emission, and Android `HeadlessTask` dispatch. Contains **no** tracking logic.
3. **Native Core (Swift on iOS, Kotlin on Android):** Sole source of truth for tracking, motion state, filtering, odometer, geofencing, storage, HTTP sync, RPC, scheduling, and recovery. Pure domain logic is mirrored in Swift and Kotlin and kept in parity via shared JSON fixtures (`packages/wisetracker/shared-tests/`).
4. **OS Services:**
   - **iOS:** Core Location, Core Motion, BackgroundTasks (`BGAppRefreshTask`), UIKit (`UIApplication` notifications), Network (`NWPathMonitor`), Keychain, SQLite.
   - **Android:** Fused Location Provider, GeofencingClient, Activity Recognition Transition API, `AlarmManager`, WorkManager, Foreground Services, `ConnectivityManager`, `PowerManager`, Android Keystore, SQLite.

### 2.2 Core Invariants
1. **Native state is authoritative.** JS reloads or bridge shutdowns must never stop tracking or count as app termination.
2. **Single serialized command queue** (`TrackingCommandQueue` / `CommandQueue`) owns all state transitions. Each command runs to completion (including `await`s on Swift) before the next starts; slow fix requests return asynchronously as new commands.
3. **Separate ordered queues** for location processing, SQLite writes, HTTP sync, RPC execution, geofence reconciliation, and logging.
4. **Idempotent `restore(entryReason)` at every entry point.** OS registrations outlive process memory; never trust in-memory "running" flags. Persist intent before changing OS registrations and reconcile on every launch/wake-up.
5. **Atomic config commit:** `ready(params)` (`reset = params.reset ?? true`) resets to defaults and applies `params` in one atomic commit with diffed change notifications. Persisted config is encrypted with AES-256-GCM (Keychain / Keystore, after-first-unlock); minimal runtime flags (`enabled`, `isMoving`, `trackingMode`) stay readable. If decryption fails (e.g., before first unlock), leave stored data (the runtime flags too: an event never saves over flags that were not read, only start and stop do), geofences, alarms, and jobs untouched, start stopped on defaults with `isFirstBoot: true`, and resume on the next `ready()`.
6. **Pre-`ready` event buffering:** Events occurring while UI is present before `ready()` are held in a bounded buffer (up to **100 events per event type**, dropping oldest of that type while preserving cross-type order). Event buffer overflow must **never** drop persisted SQLite location records.
7. **Event ordering:** Every state transition emits `location` (after updating odometer and persisting) before `motionchange`.

---

## 3. Motion State Machine (Phase 2)

### 3.1 States & Internal Phases
- **Persisted state:** `enabled`, `trackingMode` (`location` | `geofences`), `isMoving` (+ Android stop deadlines, transition tokens, `bootId`).
- **Internal phases (9):** `Disabled`, `Settling`, `Stationary`, `TriggerPending` (Android), `Starting`, `Tracking`, `StopDelay` (iOS), `StopPending`, `GeofencesOnly` (forces `isMoving: false`).
- **Transition ID:** Every transition increments/generates a `transitionId`. Stale fix callbacks, alarms, and region-arm completions from older IDs are ignored.

### 3.2 Core Transitions & Options
- **Moving → Stationary:** First `still` activity starts (iOS: `stopDetectionDelay`, default 0 min, then) `stopTimeout` (default **5 min**). Moving activity or displacement beyond the stop anchor cancels the timer and returns to `Tracking` with no `motionchange`. On expiry → `Settling` (acquire fresh transition fix) → arm stationary region → stop continuous updates → `Stationary` (`motionchange(isMoving: false)`).
- **Stationary → Moving:** Triggered by motion activity matching `triggerActivities` (default: `in_vehicle,on_bicycle,on_foot,running,walking`; Android may delay via cancellable one-shot alarm `motionTriggerDelay` ms) or stationary geofence exit verified by `distance - accuracy > radius` (unclear exits request a fresh fix). If exit activity is excluded by `triggerActivities`, take a fresh fix, re-anchor the stationary region, emit `motionchange(false)`, and stay stationary. `still` or missing motion permission never denies a geofence exit.
- **Manual & automatic overrides:**
  - `changePace(true|false)` forces a transition (Android refuses background `changePace(true)` under `WhenInUse`).
  - `isMoving: true` enters `Moving` immediately on `start()`; stop detection still applies afterwards.
  - `stopOnStationary: true` calls `stop()` only when `stopTimeout` expires (tied to `transitionId`; never on manual `changePace(false)`).
  - `stopAfterElapsedMinutes` auto-stops after the configured duration from `start()`.
  - `disableStopDetection: true` delegates to iOS `pausesLocationUpdatesAutomatically` (~15 min); `pausesLocationUpdatesAutomatically: false` auto-sets `disableStopDetection: true` and disables `preventSuspend`.
  - `useSignificantChangesOnly: true`: iOS uses `startMonitoringSignificantLocationChanges()` (~500–1000 m); Android uses `SlcLocationProvider` with no FGS, no motion subscription, stationary/moving geofences, and a 20-min `stopTimeout` floor (`0` opts out). Runtime mode switches swap only the location mechanism without `stop()`/`start()`.
- **Never strand tracking:** If a transition fix fails, keep a wake source active or fall back to the last valid anchor + retry until the stationary region is armed. On Android `Starting`, keep the stationary geofence until the foreground service is ready.

### 3.3 Platform Specifics
- **iOS:** Live `@MainActor` serialized controller. Stationary wake-ups via `CLCircularRegion` (`max(25, stationaryRadius)` m) + `CMMotionActivityManager` (while awake) + optional significant changes / background fetch. Keep low-precision location updates **on** during `stopTimeout` so `WhenInUse` apps aren't suspended mid-trip. Read `monitoredRegions` **off the main thread** (can block up to 16 s at launch).
- **Android:** Persisted state reloaded on a single `SingleThreadExecutor` across short entry points. Stationary state runs **no foreground service** by default (only with `notification.sticky: true`); uses Activity Recognition Transition API (re-registered ~hourly by WorkManager stationary watchdog) + **150 m** stationary geofence. Play services can miss a whole trip, so the phone's own sensors start it too. 40 steps within 2 min, or since the last reading, count as walking (step counter, collected by an alarm every 2 min; needs the motion permission). The significant-motion sensor asks for a fresh fix, checked against the anchor at once and with the alarms of the next 5 min; after a process restart the first fix of 100 m or better becomes the anchor. A trip with no walking (20 steps) and no change of place (50 m beyond the fix's accuracy) for 3 min counts as still, checked at most 3 min later, except on a ride or with `disableStopDetection`. Android 9+ gives an app in the background no events from these sensors unless it runs a foreground service, and registering still succeeds, so an app that must notice every departure sets `notification.sticky: true`; a service lost to a kill, an update or a boot is brought back at launch and by the 2 min alarm. When the step counter stays silent after the alarm asked it for its total, a position every 4 min takes its place. On Android 12+ these sensors start a trip only while the app is visible, or has location access all the time and is exempt from battery limits, and some phones freeze an app that is not exempt, so the app should call `requestIgnoreBatteryOptimizations()`. Moving state runs `TrackingService` (`START_STICKY`) + moving watchdog alarm (`1 min + gap between last two fixes`). A process restored mid-trip (app update, kill) asks for the service again.

---

## 4. Location Acquisition, Filtering & Odometer (Phase 3)

### 4.1 Acquisition & Client Multiplexing
- Multiple concurrent clients (continuous tracking, transition fix, `getCurrentPosition`, `watchPosition`, dwell, polygon hit-testing) share one native provider via independent leases, always requesting the finest active accuracy and smallest `distanceFilter`, applying per-client rules downstream.
- **Typed accuracy enum:** Convert `desiredAccuracy` immediately at the native boundary (avoiding the plugin `100` Low vs Android `PRIORITY_HIGH_ACCURACY = 100` collision).
- **iOS:** `startUpdatingLocation()` (distance-based only); transition fix targets 20 m accuracy.
- **Android:** `FusedLocationProviderClient` with `setMinUpdateDistanceMeters` (distance-based when `distanceFilter > 0`, ignoring `locationUpdateInterval`) or `locationUpdateInterval` (time-based when `distanceFilter == 0`), `fastestLocationUpdateInterval`, `deferTime`. `desiredAccuracy` up to 10 m asks for high accuracy (GPS); balanced power drops GPS after seconds. The stream arrives as **broadcasts** (a PendingIntent), never a callback: Samsung freezes the app with the screen off even while the foreground service runs, and only a broadcast thaws it. Process **every** location in `LocationResult.locations` in order. Transition fixes use `CurrentLocationRequest(maxUpdateAgeMillis = 0)` via WorkManager `SingleLocationWorker`.
- **`getCurrentPosition`:** `samples` (default 3, emits intermediate `sample: true` without persisting, returns best), `desiredAccuracy` (metres early-stop, defaults to `stationaryRadius`), `timeout` (default 60 s, 1 s floor), `maximumAge` (default 0 ms), `persist`, `extras`. Use monotonic clock for freshness; return 408 on timeout with no eligible cache.
- **`watchPosition`:** Foreground continuous stream keyed by unique JS-generated `watchId`; per-fix timeout must not kill the stream.

### 4.2 Distance-Filter Elasticity
- Formula: `effective = (rounded_speed / 5) * distanceFilter * elasticityMultiplier` (pluggable rounding strategy; default rounds up to 5 m/s bucket to match published examples).
- Disabled when `disableElasticity: true` or `elasticityMultiplier == 0`. Ignore NaN/negative speed; gate on `trackingAccuracyThreshold` (100 m fallback); floor at base `distanceFilter`; only re-issue native Android requests when the effective value changes.

### 4.3 Multi-Policy Location Filter
- **Core invariant:** Never mutate delivered coordinates. Raw locations reach the motion controller **before** filtering. Rejected fixes never mutate filter reference, burst state, or odometer, and emit `locationfilter`.
- **Defaults:** `policy: Conservative` at High/Navigation accuracy (auto-relaxes to `PassThrough` below High if unconfigured), `trackingAccuracyThreshold: 100 m`, `maxImpliedSpeed: 60 m/s`, `burstWindow: 10 s`, `maxBurstDistance: 300 m`, `rollingWindow: 5`.
- **Policies:** All policies reject `accuracy > trackingAccuracyThreshold` (`low-accuracy`) and apply the final step-speed clamp (`maxImpliedSpeed * dt`). `PassThrough` accepts jumps/outliers; `Adjust` caps internal step; `Conservative` rejects `implied-speed` / `outlier-capped`.

### 4.4 Cross-Platform Odometer
- Pure Swift/Kotlin state machine (`OdometerState`) producing identical results on both platforms from identical fixes, verified by shared JSON fixtures.
- Active only in continuous location tracking (paused in geofences-only and significant-changes modes) on filter-accepted fixes.
- `odometerAccuracyThreshold: 20 m`, `odometerUseKalmanFilter: true` (speed-dependent gain, profiles `Aggressive`/`Default`/`Conservative`), `odometerPolicy: Adjust` (`PassThrough`/`Adjust`/`Conservative`).
- Handles stationary wander holds, straight-line gap recovery across restarts, sleep-continuous monotonic clock + `bootId` check. Persist full `OdometerState` atomically with location records. Update before `motionchange`. Never feed geofence trigger fixes or synthetic `0,0` `setOdometer` results into odometer or anchor.

---

## 5. Persistence, Serial HTTP Sync & RPC (Phase 4)

### 5.1 Two-Database SQLite Architecture
- Separate `tracking.db` (`location`, `geofence`, `monitored_geofence`, `odometer_state`) and `logs.db` (`log`) with WAL mode, busy timeout, and `completeUntilFirstUserAuthentication` file protection (iOS) / `allowBackup="false"` (Android).
- Dual JSON storage on `location`: `record_json` (canonical public API record) + `payload_json` (pre-rendered upload JSON at insert time) + `render_error`.
- Gated by `persistMode` (`All`, `Location`, `Geofence`, `None`) and `maxRecordsToPersist` (`0` disables persistence; `> 0` evicts oldest by `id ASC`). `maxDaysToPersist` (default 1) prunes by `inserted_at`.

### 5.2 Claim-Based Locking & Serial Sync
- `BEGIN IMMEDIATE` stamps `claim_id`, `claim_session`, and `claimed_at` on unlocked rows and commits **before** network I/O. Startup clears stale `claim_session` locks.
- Serial `syncMutex` + conflated trigger channel (new record respecting `autoSync`/`autoSyncThreshold`, `motionchange` bypassing threshold, pause/resume/boot, heartbeat, connectivity restored, iOS background fetch, manual `sync()`).
- On failure/error: unlock rows in `NonCancellable` `finally` and halt until next trigger (no tight spin loop).
- `batchSync` sends an array (chunked by `maxBatchSize`) until empty; default sends one record per request.
- **HTTP semantics:** Only `200`, `201`, `204` delete claimed rows (deleted *before* firing `http` events or queueing RPC). Never follow `301`/`302`/`303`; allow `307`/`308` only to same host without HTTPS→HTTP downgrade (max 20 hops).
- **Templating:** Safe ERB-style `<%= tag %>` substitution (no eval) with JSON string escaping; `httpRootProperty` (`"."` for root), `params`, `headers`, `extras`.
- **Authorization (`JWT` / `SAS`):** Proactive and 401 refresh via `refreshUrl` (`refreshPayload` with `{refreshToken}`/`{accessToken}`), recursive token/expiry extraction, atomic CAS write comparing **full tokens**, emit `authorization`, retry upload once under the same claim. Never follow refresh redirects; redact all secrets.

### 5.3 Server-to-Device RPC
- Parses `background_geolocation` command array (or single `[cmd, arg]`) from both success and failure responses (including 401s).
- Public API twin: `BackgroundTracking.destroyLocations(): Promise<number>` runs the same deletion as the `destroyLocations` command (every location row, including rows claimed by an in-flight upload; resolves the deleted count; available in Release builds). A request already sent may still arrive; an upload awaiting a 401 refresh reloads its claim and sends nothing for deleted rows.
- Executes 16 commands (`start`, `stop`, `startGeofences`, `startSchedule`, `stopSchedule`, `changePace`, `setConfig`, `setOdometer`, `resetOdometer`, `addGeofence`, `addGeofences`, `removeGeofence`, `removeGeofences`, `uploadLog`, `destroyLog`, `destroyLocations`) sequentially in an **independent worker outside `syncMutex`**. Invalid/failed commands are logged and skipped.

---

## 6. Infinite Circular & Polygon Geofencing (Phase 5)

- **Infinite geofencing:** Store unlimited geofences in SQLite; map nearest active set onto OS caps (**20** app-wide on iOS reserving ≥1 for stationary; **100** on Android reserving internal slots).
- **Proximity query:** Search radius = `max(1000, geofenceProximityRadius) + accuracy` (default 2000 m iOS, 1000 m Android). Bounding-box SQL query includes `maxGeofenceRadius()` and handles poles/antimeridian, unioned with all `entry_state != 0` rows. Ranks by inside/pending-exit → edge distance `max(0, haversine - radius)` → center distance → `id`. Re-runs every 60 s or after moving `proximityRadius / 2`, on stationary transition, add/remove, launch, and Android reboot.
- **Crash-safe reconciliation:** Stable request IDs `geofence:<autoincrement_id>`; Android tracks `monitored_geofence` with `boot_id` and `adding`/`active`/`removing` states; emits `geofenceschange` (`on`/`off`) only for confirmed deltas. Bulk single-SQL reset of `entry_state` on `stop()`.
- **Transition verification:** Per-geofence states `OUTSIDE`, `INSIDE`, `PENDING_EXIT`. Clear checks (`distance + accuracy < radius` / `distance - accuracy > radius`); rejects duplicate ENTER and spurious EXIT (`locationfilter` with `trackingAccuracyThreshold: -1`); unclear EXIT enters `PENDING_EXIT` with fresh-fix confirmation.
- **Missed-visit recovery:** Bounded path-evidence journal recovers missed ENTER+EXIT when EXIT arrives while `OUTSIDE` and recent fixes prove a valid crossing.
- **Dwell & modes:** `geofenceInitialTriggerEntry` (first registration only), native Android `GEOFENCE_TRANSITION_DWELL` / custom iOS dwell timer, `startGeofences()` geofences-only mode (Android `geofenceModeHighAccuracy` uses FGS).
- **Polygon geofences:** Validate ≥3 non-crossing vertices → local-meter projection → Welzl minimum enclosing circle (≥200 m native circle) → inside circle, run ref-counted high-frequency updates with ray-casting + 3-point hysteresis for ENTER/EXIT + ~20–21 min stationary pause (`TSStationarySentinel` equivalent).

---

## 7. Surviving the OS (Phase 6)

### 7.1 iOS Survival
- **Early launch hook:** `ExpoAppDelegateSubscriber` creates `CLLocationManager`s + delegates on main thread and registers `BGTaskScheduler` (`BGAppRefreshTask`) **before `didFinishLaunching` returns**, restoring native tracking immediately without waiting for JS.
- **UIScene compatibility:** Subscribe to `UIApplication` lifecycle notifications and restore without requiring a `window`.
- **Cached fixes:** at a relaunch iOS can deliver a cached fix, hours old. In location mode a significant-change fix, or the first fix of a track, that is more than 5 min old is ignored: no motion input, no record. With `useSignificantChangesOnly` the first point then comes with the next significant change. An old significant-change fix still feeds the geofences, in every mode: it can be the only position that picks the nearest ones.
- **Wake-up sources (`stopOnTerminate: false`):** Stationary `CLCircularRegion`, significant location changes (kept active while moving to survive kills), and `BGAppRefreshTask` (~15 min). Confirm new monitoring before removing old stationary regions.
- **`preventSuspend: true`:** Renews 30 s background tasks at **10 s remaining** via a transient low-precision location lease, ignoring brief "unlimited" readings, with `heartbeatInterval` (default 60 s) and stationary-region fallback.

### 7.2 Android Survival
- **Foreground service (`TrackingService`):** `FOREGROUND_SERVICE_TYPE_LOCATION`, `START_STICKY` (`intent == null` triggers `Restore(SERVICE_RESTART)`). Call `ServiceCompat.startForeground(...)` on **every** `onStartCommand`. Never use `START_REDELIVER_INTENT`.
- **`FgsLaunchGate` (Android 12–15):** Serializes FGS starts, persists pending launches across restarts, handles cold-start delay, pauses headless JS queue until `startForeground()` succeeds (with watchdog), retries refused launches on permitted events, and automatically degrades to significant-changes mode if FGS permissions are absent from manifest.
- **Receivers & Boot/Update:** `SavedCommandReceiver` (`goAsync()` + durable inbox) for `BootReceiver` (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`), motion, geofence, stationary geofence, SLC, tracking alarm, schedule alarm, and time change. Track `Settings.Global.BOOT_COUNT` and `ApplicationStartInfo.wasForceStopped()` (Android 15+). Load encrypted config off main thread.
- **Alarms & WorkManager:** `AlarmManager` (`setAndAllowWhileIdle` by default; `setExactAndAllowWhileIdle` only when permitted — never declare `USE_EXACT_ALARM`). Unique WorkManager jobs for stationary watchdog, uploads, `SingleLocationWorker`, and `beginBackgroundTask` (3-min cap). Explicit `PendingIntent`s (`FLAG_IMMUTABLE` for alarms/notifications; `FLAG_MUTABLE` only for Play Services callbacks).
- **Headless JS (`enableHeadless: true` + `stopOnTerminate: false`):** `HeadlessJsTaskContext` runner (120 s timeout) synchronized behind `FgsLaunchGate`, supporting all 15 public events + `boot`, `terminate`, `locationerror`.

---

## 8. Scheduler, Logging & Monitoring (Phase 7)

- **Scheduler:** Grammar supports recurring (`days HH:mm-HH:mm [location|geofence]`), one-day (`yyyy-MM-dd HH:mm-HH:mm [mode]`), and date-range (`yyyy-MM-dd-HH:mm yyyy-MM-dd-HH:mm [mode]`). Deterministic DST/overnight math, overlap precedence, manual-override preservation (acts only on window changes), and per-fix window timestamp validation before persisting. iOS evaluates while awake + ref-counted SLC outside windows; Android uses JobScheduler by default (or `AlarmManager` with `scheduleUseAlarmManager`).
- **SQLite Logger:** Non-blocking `BoundedLogQueue` writing to `logs.db`, `logLevel` (default `Off`), `logMaxDays` (default 3), drops Verbose/Debug first when full, paginated gzip `getLog()` / `emailLog()` / `uploadLog()` (same-origin credential guard, no redirects, secret redaction).
- **Permissions & Monitoring:** Serialized `PermissionCoordinator` deduplicating concurrent requests (iOS Always upgrade status check + timeout; Android 11+ main-thread rationale dialog). `providerchange` (forced after `ready()`, then deduplicated), `connectivitychange` (`NWPathMonitor` / validated `NetworkCallback`), `powersavechange` (`ProcessInfo.isLowPowerModeEnabled` / `PowerManager.isPowerSaveMode`), `isIgnoringBatteryOptimizations`, whitelisted `requestSettings`/`showSettings`.
- **Expo Config Plugin:** Idempotently merges required `Info.plist` keys, `BGTaskSchedulerPermittedIdentifiers`, and `AndroidManifest.xml` permissions/services/receivers.

---

## 9. Platforms & Verification

- **Targets:** Expo SDK 58, React Native 0.88 (New Architecture), iOS 16.4+, Android 10+ (API 29) with Google Play Services, targeting Android 16. Development and release builds only (no Expo Go, web, or tablets).
- **Automated Verification (`npm run check` + device tests):**
  1. Shared JSON fixtures (`packages/wisetracker/shared-tests/`) passing identically in Swift (`swift test`) and Kotlin (JVM Gradle) for motion transitions, elasticity, filter, odometer, templates, geofence proximity/polygons, and scheduler DST rules.
  2. Crash-injection storage tests, HTTP status/redirect/401 matrix tests, bridge reload & 100-event buffer tests.
  3. Simulator XCTest, Android instrumented tests, and Maestro E2E flows.
- **Real-Device Field Verification:** Release builds on physical iOS and Android devices (detached debugger, multiple OEMs) covering the 4 early risk spikes (iOS background relaunch without JS, Android background FGS start & Stop/force-stop handling, failed transition fixes, elasticity rounding) and end-to-end driving/walking/stop/termination/reboot scenarios.
