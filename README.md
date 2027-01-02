# WiseTracker

**Reliable background location tracking for Expo and React Native.** WiseTracker keeps recording where a phone goes when the app is in the background, saves each point encrypted on the device, and delivers it to your server.

## Why I built it

I wanted to build an app that shows where my children are. I expected the hard part to be the app. It turned out to be the location engine underneath it.

I couldn't find a ready-to-use solution that fit:

- **Free libraries** looked fine in the simulator, then stopped reporting once the phone went into a pocket. iOS suspended the app, Android's battery saver killed the service, and after a reboot nothing came back.
- **Commercial SDKs** were closed binaries with per-app licence keys and a price aimed at companies, not at one parent with one app.
- **Writing it straight into my app** would have meant mixing years of platform workarounds into product code.

So I built the engine first, as a separate package any Expo or React Native app can use: a native Swift and Kotlin core that handles the operating system's rules, behind a small TypeScript API.

## What it does

|                                      |                                                                                                                                                                                                                     |
| ------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Keeps tracking in the background** | Android foreground service with an End button in the notification; iOS background location with Always or While-using access. Native state is the source of truth, so a JavaScript reload never stops tracking.     |
| **Saves battery**                    | A moving / stationary state machine turns GPS down when the phone stops and wakes it on motion or when the phone leaves a small geofence. Distance filtering widens with speed.                                     |
| **Clean tracks**                     | A location filter drops low-accuracy and impossible-speed points without changing the coordinates it keeps. A Kalman-smoothed odometer gives the same distance on iOS and Android.                                  |
| **Keeps points until delivered**     | Points go into an encrypted SQLite store first (AES-256-GCM, keys in Keychain or Android Keystore). A row is deleted once the server confirms it; unsent rows are kept for one day by default (`maxDaysToPersist`). |
| **Delivers to your server**          | HTTP sync one record at a time or in batches, JSON templates, JWT or SAS tokens with automatic refresh, safe redirect rules.                                                                                        |
| **Takes orders from your server**    | The server can put commands in an upload response: change settings, stop, add or remove geofences, clear data.                                                                                                      |
| **Geofences beyond the OS limit**    | Store any number of circular geofences. WiseTracker keeps the nearest ones registered with the OS (20 on iOS, 100 on Android), and checks every enter and exit before it reports it.                                |
| **Live map demo**                    | A small server and web map: live position with speed, accuracy and heading, journey history, replay at x1, x10 or x60, and a filter that hides noisy points.                                                        |

## Quick look at the API

```ts
import { BackgroundTracking } from 'wisetracker';

await BackgroundTracking.ready({
  geolocation: { desiredAccuracy: 10, distanceFilter: 10 },
  http: { url: 'https://api.example.com/locations', autoSync: true },
  authorization: { strategy: 'JWT', accessToken, refreshToken, refreshUrl },
});

BackgroundTracking.onLocation((location) => console.log(location.coords));
await BackgroundTracking.start();
```

## Built to be trusted

- **One design, two native cores.** The decision logic lives in plain Swift and Kotlin with no OS calls. The same JSON test cases run against both, so iOS and Android behave alike.
- **Test-first.** Every feature started as a failing test. The suite covers unit tests on both platforms, encrypted-store tests on a simulator and an emulator, Maestro end-to-end flows, and a matrix of HTTP replies (success, redirects, 401 with token refresh, timeouts, a dropped connection, the app killed mid-upload).
- **Tested on real phones.** Geofence exits are checked on an iPhone 11 Pro and a Samsung Galaxy S20+, not just in simulators.
- **Private by default.** Tokens are stored encrypted and never logged. Logs carry no coordinates. Android cloud backup is off for the tracking data.

## Platforms

Expo SDK 58, React Native 0.88 with the New Architecture, iOS 16.4+, Android 10+ with Google Play services. Development and release builds; Expo Go, web and tablets aren't supported.

## Status and roadmap

**Working now:** background journeys, motion state machine, filter and odometer, encrypted storage, HTTP sync with token refresh, server commands, circular geofences, and the live map demo.

**Next:** polygon geofences, scheduled tracking windows, Android headless JavaScript, an Expo config plugin, and field tests on more Android brands. Recovery after the app is closed or the phone restarts is built, but it isn't fully proven on real phones yet.

## Interested?

WiseTracker is not on npm yet: build it from this repository. If you're building a family-safety, fleet, delivery, fitness or field-service app and need background location that holds up, write to [hello@wiseland.dev](mailto:hello@wiseland.dev) about a commercial licence, a demo build or help integrating it.

> WiseTracker is a location engine, not a safety product. An app built on it to look after people still needs its own privacy, consent and legal review.

## For developers

- [Spec](docs/spec.md): architecture and behaviour
- [Glossary](docs/CONTEXT.md): terms used in the code and docs
- [Platform checks](docs/platform-checks.md): the Apple and Google sources behind the design
- [AGENTS.md](AGENTS.md): install, checks, build and live map commands

## Licence

WiseTracker is available under the [GNU Affero General Public License v3.0](LICENSE), or under a commercial licence. An app that ships WiseTracker without publishing its own source, or a service that runs a changed copy over a network without publishing its source, needs the commercial licence: write to [hello@wiseland.dev](mailto:hello@wiseland.dev). Outside contributions need a contributor agreement first, so write before you send one. An [additional permission](ADDITIONAL-PERMISSION.md) covers apps that combine it with the Google Play services and ML Kit libraries. See [ADR 0003](docs/adr/0003-dual-licence-agpl.md).
