# WiseTracker

Expo native module (Swift + Kotlin) for background location tracking, a diagnostic example app, a parent/child demo app and a demo server. Expo SDK 58, React Native 0.88, New Architecture, iOS 16.4+, Android 10+; no Expo Go, web or tablets. Spec: docs/spec.md.

Layout: npm workspaces. `packages/wisetracker` is the module, `example/` and `family-demo/` are apps (their `ios/` and `android/` folders are generated), `server/` is the demo server. App IDs starting with `test.invalid` are placeholders.

## Install and check

```bash
npm ci
npm run check   # prettier, ESLint, TypeScript, Jest, swift test, Kotlin JVM tests (JDK 21 in JAVA_HOME)
```

## Run an app

```bash
cd example
npx expo run:ios
npx expo run:android
```

## Live map demo

```bash
npm run start --workspace wisetracker-demo-server   # PORT 8790, HOST 0.0.0.0, DATA_DIR server/data, DEMO_TOKEN optional
```

It prints the map address with its token. In the example app open Demo and enter the server address, token and device id. Debug builds can preset them with `EXPO_PUBLIC_DEMO_URL` and `EXPO_PUBLIC_DEMO_TOKEN`. The family demo reads `EXPO_PUBLIC_WT_SERVER_URL` and `EXPO_PUBLIC_WT_DEMO_TOKEN` at build time. The token ends up in the app bundle: use it for local demos only. Release builds accept https addresses only.

## Not included

Some comments name simulator scripts (`http-matrix.sh`, `geofence-matrix.sh`, `e2e-ios.sh`, `play-route.sh`, `release-check-ios.sh`) and milestone slices. Those scripts depend on the maintainer's own simulator tool, and the slices are internal plans; neither is in this repository.

## Rules

- Never log coordinates or tokens.
- Dependencies must be permissive (see docs/adr/0003-dual-licence-agpl.md).
- Simulators and emulators prove code paths, not real background behaviour: that needs a phone.
