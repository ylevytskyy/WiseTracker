# Shared test cases

Every `*.json` file in this folder (and its subfolders) is one test case. The Swift
core (`../ios/Core`, tested by `../ios/CoreTests`) and the Kotlin core (`../core/kotlin`) both load every file and
run it, so adding a case here runs it in both languages. Run them with `npm run check`.

## Case format

```json
{
  "name": "libraryVersion returns the core version",
  "input": { "function": "libraryVersion", "args": [] },
  "expected": "0.0.1"
}
```

- `name`: a plain sentence describing the behavior. Shown in failures.
- `input`: what to run. `function` names a core function, `args` are its JSON arguments.
  Later slices add more input fields as the core grows.
- `expected`: the JSON value the call must return. Write it from the contract, never by
  copying the output of the code under test.

A case with an unknown `function`, a missing field or a different result fails in both
languages. Each runner must find at least one case, so an empty or moved folder fails too.
Each language's runner has a dispatch table (`SharedCasesTests.swift`, `SharedCasesTest.kt`) that
maps `function` names to core functions; add a function there when you add a new one to the core.

## Payload cases (`templates/`, `payload/`)

Plain `input`/`expected` cases for the upload payload (slice 8.1). Each has one object in `args`. Both runners compare parsed JSON, so
object key order is ignored and numbers compare by value.

- `renderPayload` (`PayloadRenderer.render`): args `{source, record, extras, template, geofenceTemplate, timestampFormat}`; `source`
  is an `InsertSource` name (TRACKING, GEOFENCE, CURRENT_POSITION). `record` is the public record (`coords` nested). A value
  `{"$number": "NaN"}` (or `"Infinity"`, `"-Infinity"`) stands for a non-finite number. Expected `{payload: <parsed JSON>}` or `{error: true}`.
- `buildUploadBody` (`UploadBody.build`): args `{payloads: [JSON text], batch, rootProperty, params}`. Expected `{body: <parsed JSON>}` or `{errorCode}`
  (ROOT_ARRAY_WITH_PARAMS, INVALID_PAYLOAD, NO_RECORDS, SINGLE_REQUIRES_ONE_RECORD).
- `chunkSize` (`UploadBody.chunkSize`): args `[batchSync, maxBatchSize]`. Expected a number, or null for no limit.
- `mergeHeaders` (`UploadHeaders.merge`): args `{headers}`. Expected `{headers: {...}}`.
- Runners: `ios/CoreTests/PayloadCases.swift`, `core/kotlin/src/test/.../PayloadCases.kt`.

## Sync cases (`sync/`)

Plain `input`/`expected` cases for the pure parts of the sync coordinator (slice 8.2a). Each has one object in `args`. Runners:
`ios/CoreTests/SyncCases.swift`, `core/kotlin/src/test/.../SyncCases.kt`.

- `redirectPolicy` (`RedirectPolicy.next`): args `{currentUrl, status, location, hops}` (`location` may be null; `hops` is the number of
  redirects already followed). Expected `{follow: <url>}` or `{fail: true}`.
- `syncTriggerGate` (`SyncTriggerGate.allowed`): args `{trigger, config: {url, autoSync, autoSyncThreshold, disableAutoSyncOnCellular},
network: {connected, onWifi}, uploadableCount}`; `trigger` is a `SyncTrigger` name (NEW_RECORD, MOTION_CHANGE, APP_RESUME, APP_PAUSE, BOOT,
  HEARTBEAT, CONNECTIVITY_RESTORED, BACKGROUND_FETCH, FIRST_READY, MANUAL). Expected a boolean.

## Authorization cases (`authorization/`, `config/authorization.json`)

Plain `input`/`expected` cases for the pure authorization helpers (slice 8.3a). Each has one object in `args`. The tokens in them are made up.
A failing case reports only the case name and the differing top-level keys, never a value, so no token-like text reaches a test log.
Runners: `ios/CoreTests/AuthorizationCases.swift`, `core/kotlin/src/test/.../AuthorizationCases.kt`.

- `extractTokens` (`TokenExtractor`): args `{body, nowSeconds}` (`body` is the response text). Expected `{accessToken, refreshToken, expiresAt}`
  (strings or null; `expiresAt` is Unix seconds).
- `buildRefreshRequest` (`RefreshRequestBuilder.build`): args `{refreshUrl, refreshHeaders (object or null), refreshPayload, accessToken, refreshToken}`.
  Expected `{url, headers, body, json}`.
- `applyAuthHeader` (`AuthHeader.apply`): args `{headers, strategy, accessToken}`. Expected `{headers}`.
- `redactSecrets` (`SecretRedactor.redact`): args `{text, secrets}`. Expected the redacted string. A secret is masked whole in its plain, JSON-escaped and form or percent-encoded forms.
- `redactResponse` (`SecretRedactor.redactResponse`): args `{body, secrets}`. Expected the redacted JSON.
- `config/authorization.json` holds `configCases` (defaults, validation and flat aliases of the `authorization` group). Failures on token-bearing keys
  do not print values.

## Journey cases (`journey/`)

A case with a `steps` array (instead of `input`/`expected`) drives one `JourneyCore` through a
sequence of commands. Both languages build the core over in-memory fake ports (clock, store, key,
tracking, space check) that log every call and can be told to fail.

```json
{
  "name": "plain sentence",
  "setup": { "release": false },
  "steps": [
    {
      "command": "start",
      "args": {
        "id": "j1",
        "owner": "u1",
        "timeLimitMs": 3600000,
        "maxLimitMs": 43200000,
        "accessLevel": "always",
        "timeSource": "development"
      },
      "ports": { "clockMs": 1000 },
      "expect": {
        "result": { "ok": true, "state": { "status": "active", "mode": "full" } },
        "calls": ["save:starting", "createKey", "requestTracking", "save:active"],
        "tracking": "on",
        "key": "present",
        "stored": "active"
      }
    }
  ]
}
```

- `setup.release` (default false): the injected release-build flag.
- `command`: `start`, `end`, `resume`, `onLaunch` (`isNewProcess`; true builds a fresh core over the
  same fakes, like a new process), `onAccessChanged` (`level`: always, whileUsing, approximate,
  none), `onLocationServices` (`on`), `tick` (`nowMs`), `locationSaved` and `locationSaveFailed` (`atMs`: a
  location was saved or failed to save at that protected time), and the test-only `seedLastLocation`
  (`atMs`), which stands in for the location store.
- `ports` (optional, sticky until a later step changes it): `clockMs`, `spaceReserved` (default
  true), `saveFailsFor` (list of statuses whose save throws, e.g. `["active"]`),
  `keyCreateFails`, `trackingRequestFails`, `trackingStopFails`, `clearFails`, `loadFails`.
- `expect` (every key optional):
  - `result`: `{ok, error?, state?}`. Objects match as a subset (listed keys must equal); arrays
    must match exactly. `state` has `lastLocationAtMs`, `id`, `status` (starting, active, paused, needsResume, ending,
    ended), `mode`, `pauseReason`, `needsResume`, `offers`, `gaps` (`fromMs`, `toMs`, `reason`: accessReduced, locationServicesOff, processEnded, saveFailed),
    `endReason`, `stopPending` (a tracking stop failed and is retried on every later command).
  - `calls`: the port calls made during this step, in order (`save:<status>`, `createKey`,
    `requestTracking`, `stopTracking`, `destroyKey`, `clear`).
  - `tracking` (on/off), `trackingMode` (full, limited or null), `key` (present/absent), `stored`
    (status of the saved record, or null) after the step.
  - A `null` expected value means the field must be absent or null (e.g. `pauseReason` after Resume).
  - Strict runners: a case with no steps, or a step without `expect`, fails.
- Errors: ALREADY_ACTIVE, ID_CONFLICT, INVALID_TIME_LIMIT, NOT_FOUND, NO_SPACE, ACCESS_DENIED,
  DEV_TIME_SOURCE_IN_RELEASE, plus START_FAILED, END_FAILED, NOT_RESUMABLE, STORE_UNREADABLE.
- Runners: `ios/CoreTests/JourneyCases.swift`, `core/kotlin/src/test/.../JourneyCases.kt`.

## Location cases (`locations/`)

A case with a `locationSteps` array drives one `Sampler` (which uses `LocationGate`) through a
sequence of operations. `journey` gives `startedAtMs` and `limitAtMs` on the protected clock. Distances use
the mean earth radius 6371008.8 m. Coordinates in cases are made up. A numeric field may be the
string `"NaN"` or `"Infinity"`.

- `fix`: `{lat, lon, acc, wall, prot, recv, sim}` (accuracy m, recorded wall ms, recorded protected ms,
  received protected ms, simulated flag). `expect`: `decision` (save, skip, reject), `reason` (save: first,
  moved, stillInterval; reject: invalid, duplicate, tooOld, beforeStart, afterTimeLimit,
  receivedAfterEnd, recordedAfterEnd), optional `movement` (moving, still) checked after the fix.
- `endCalled` (`atMs`, no `expect`): the end was called at that protected time.
- `finish`: `expect.decision` save or none, `prot` (the kept location's recorded protected ms).
- `tick` (`nowMs`, `known`: recording state known): `expect.events` is the exact list of
  `{kind: delayed|gap, sinceMs}`.
- `distance` (`a`, `b` as [lat, lon]): `expect` `{meters, tol}`.
- Runners: `ios/CoreTests/LocationCases.swift`, `core/kotlin/src/test/.../LocationCases.kt`.

## Logger redaction cases (`logger-redaction/`)

Not input/expected function calls: the iOS generic runner skips this folder (the Kotlin one dispatches on the `redactionCases` key). Each file has `redactionCases`, a list of `{name, input, expected}`
where `input` is a log line and `expected` is what must be stored. The runner applies the redactor to `input`, compares it to `expected`
and applies it again to the result (it must not change). The tokens, coordinates and URLs in the cases are made up; a failure names the case
and never prints text. Runner: `ios/CoreTests/LogRedactionFixtureTests.swift` (`LogRedactor`); the Android runner is `core/kotlin/src/test/kotlin/wisetracker/core/RedactionCases.kt` (`LogRedactor`), called from `SharedCasesTest.kt`.

Rules (applied in this order; `[redacted]` is the marker, patterns are case-insensitive unless noted):

- A URL of any scheme (`http`, `https`, `ws`, `wss`, ...) loses its user info; the query string of an `http(s)` or `ws(s)` URL becomes `?[redacted]`.
- A `Cookie` or `Set-Cookie` value is masked to the end of the line.
- `Authorization`, `Proxy-Authorization`, `X-Api-Key`, `X-Auth-Token`, `X-Access-Token` followed by `:` or `=` (quotes allowed): the value, with an optional `Bearer`/`Basic`/`Digest`/`Token`/`SAS`/`JWT` word, is masked.
- `refreshPayload`, `refreshBody`, `refreshHeaders`, `refreshRequest` (also with an underscore): the rest of the line is masked.
- `Bearer <token>` anywhere (3 or more token characters): the token is masked.
- A key ending in `token`, `secret`, `password`, `passwd`, `pwd`, `apikey`/`api_key`/`api-key` or `credential`, followed by `:`, `=` or their percent-encoded forms `%3A`, `%3D`: the value (quoted, JSON-escaped `\"...\"` or not) is masked; an unquoted value stops at `,`, `;`, `&`, `}`, a quote, whitespace or `%26`. `tokens=3` is not a token key. `pass` and `passphrase` count only as a whole key (`bypass=1` stays), and a bare `sig=` or `signature=` value is masked (`design=2` stays).
- A JWT (three dot-separated base64url parts, the first starting `eyJ`) is masked (case-sensitive).
- A run of 32 or more of `A-Za-z0-9_+/=-` that has a letter and a digit and is not a UUID is masked.
- Coordinates are dropped, never rounded: a (signed, optionally quoted or JSON-escaped) value named `lat`, `latitude`, `lng`, `lon`, `long` or `longitude` after `:`, `=`, `%3A` or `%3D` is masked, and so is a number with at least 3 decimals after `lat`, `latitude`, `lng`, `lon` or `longitude` and a space. A pair `<lat>, <lng>` or `<lat>;<lng>` (each with 3 or more decimals) or `<lat> <lng>` separated by space only (4 or more decimals each) becomes `[coords]`. Distances, accuracies, counts and statuses stay.
