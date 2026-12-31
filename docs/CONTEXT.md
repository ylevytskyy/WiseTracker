# WiseTracker

An independent, production-grade background location library for Expo / React Native (New Architecture, iOS 16.4+, Android 10+) adhering to the full 8-phase behavioral architecture in [docs/spec.md](spec.md).

## Glossary

- **Library**: the reusable Expo/RN native package (`packages/wisetracker`).
- **Host app**: an app that installs WiseTracker.
- **Example app**: this repo's diagnostic host app (`example/`), plus a local mock HTTP server for testing.
- **Native core**: the authoritative Swift (iOS) and Kotlin (Android) tracking engine. JS is a thin, transient UI observer.
- **Command queue**: the single serialized queue (`TrackingCommandQueue` / `CommandQueue`) that executes all state transitions to completion in order.
- **Restore**: the idempotent `restore(entryReason)` reconciliation run at every process start or OS wake-up to align OS registrations with persisted state.
- **Motion state machine**: the two-state (`moving` / `stationary`) controller with 9 internal phases (`Disabled`, `Settling`, `Stationary`, `TriggerPending`, `Starting`, `Tracking`, `StopDelay`, `StopPending`, `GeofencesOnly`).
- **Transition ID**: a unique token stamped onto each motion state transition so stale async fix callbacks, alarms, and region-arm completions are discarded.
- **Stop timeout (`stopTimeout`)**: duration of `still` activity (default 5 min) before transitioning from moving to stationary and turning continuous GPS off.
- **Stationary region / geofence**: an internal circular region around the last known position (`max(25, stationaryRadius)` m on iOS, `150 m` on Android) that wakes the app on departure.
- **Location hub / multiplexer**: the native coordinator sharing one OS location provider across continuous tracking, transition fixes, `getCurrentPosition`, `watchPosition`, dwell, and polygon checks using independent client leases.
- **Distance-filter elasticity**: dynamic scaling of `distanceFilter` with speed (`(rounded_speed / 5) * distanceFilter * elasticityMultiplier`).
- **Location filter**: multi-policy (`Conservative`, `Adjust`, `PassThrough`) accuracy, burst, and implied-speed evaluator that never mutates delivered coordinates and never gates raw motion detection.
- **Odometer**: cross-platform Swift/Kotlin distance accumulator with accuracy gating, speed-adaptive Kalman filtering, wander holds, gap recovery, and persisted `OdometerState`.
- **Claim-based locking**: `BEGIN IMMEDIATE` stamping of `claim_id` and `claim_session` onto unlocked SQLite rows before network I/O, deleted only on `200`/`201`/`204` confirmation and unlocked on failure or process restart.
- **RPC channel**: sequential execution of server-returned `background_geolocation` commands in an independent worker outside `syncMutex`.
- **Infinite geofencing**: unlimited geofences stored in SQLite and mapped onto OS registration caps (20 iOS / 100 Android) via spatial bounding-box + haversine edge-distance proximity queries.
- **Path-evidence journal**: a bounded location history used to recover missed geofence ENTER+EXIT visits when an EXIT arrives while `OUTSIDE`.
- **Polygon geofence**: a polygon backed by a ≥200 m minimum enclosing circle (Welzl's algorithm) that activates ref-counted high-frequency updates and 3-point-hysteresis ray-casting while inside.
- **`FgsLaunchGate` (Android)**: the serialized foreground-service launch queue that handles Android 12–15 background-start restrictions, pauses Headless JS until `startForeground()` succeeds, and retries refused launches on permitted events.
- **`preventSuspend` (iOS)**: background keep-alive mode renewing 30 s iOS background tasks at 10 s remaining with `heartbeatInterval` and stationary-region fallback.
- **Headless JS (Android)**: `HeadlessJsTaskContext` runner (120 s timeout) delivering native events to top-level JS when `enableHeadless: true` and `stopOnTerminate: false` after app termination.
- **Schedule window**: a recurring, one-day, or date-range time window (`location` or `geofence` mode) evaluated with deterministic DST/overnight rules and manual-override preservation.
- **Shared fixtures**: JSON test cases in `packages/wisetracker/shared-tests/` executed identically by Swift (`swift test`) and Kotlin (Gradle JVM tests) via `npm run check`.
