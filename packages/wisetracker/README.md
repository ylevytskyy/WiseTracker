# wisetracker

## http (upload)

Recorded locations are queued on the device and uploaded to `http.url` (see `http.autoSync`,
`http.autoSyncThreshold`, `http.batchSync`, `http.maxBatchSize`). Call `BackgroundTracking.sync()`
to upload on demand; it resolves with the uploaded rows (parsed `record_json`, in upload order).

- **Delivery is at least once.** A row is deleted only after the server answers 200, 201 or 204. If the
  app dies or the response is lost after the server stored the data, the row is sent again. Servers
  must de-duplicate by `uuid`.
- **`NO_URL` deletes nothing.** With a blank `http.url`, `sync()` rejects with `NO_URL` and the
  queue is left untouched.
- A failed upload rejects `sync()` with `SYNC_FAILED`; `error.status` is the HTTP status, or 0 for a
  network error or timeout. Rows already uploaded in that drain stay deleted; the rest remain queued.
- Every attempt emits one `http` event: `{ success, status, responseText }`.
- Redirects 301, 302 and 303 are never followed. 307 and 308 are followed only to the same host
  (not HTTPS to HTTP), at most 20 times.

## Deleting the queue

`BackgroundTracking.destroyLocations()` deletes every location still queued for upload and resolves with
the number of rows deleted (0 for an empty queue). It works in Debug and Release builds on both platforms and is the
same deletion the server command `destroyLocations` runs.

- **Claimed rows go too.** Rows an upload has already claimed are deleted as well. A request already on the wire may
  still reach the server; after this call resolves nothing queued is sent. A later `sync()` finds the queue empty,
  and an upload that was waiting on a token refresh sends nothing for the deleted rows.
- Rejects with `UNKNOWN` when the queue cannot be opened or the delete fails (nothing is reported as deleted).
- Geofences, config and the odometer are untouched. Locations recorded after the call are queued as usual.

## authorization (token refresh)

Config group `authorization` (typed `AuthorizationConfig`; flat aliases of the keys are accepted too):

| key                           | meaning                                                                                                                        |
| ----------------------------- | ------------------------------------------------------------------------------------------------------------------------------ |
| `strategy`                    | `'JWT'` (default, header `Bearer <token>`) or `'SAS'` (header is the token)                                                    |
| `accessToken`, `refreshToken` | stored encrypted; never logged                                                                                                 |
| `refreshUrl`                  | POST target; redirects are never followed                                                                                      |
| `refreshPayload`              | object of strings; `{refreshToken}` inside a value is replaced                                                                 |
| `refreshHeaders`              | object of strings (`{}` = none); `{accessToken}` and `{refreshToken}` replaced; absent = `Authorization: Bearer {accessToken}` |
| `expires`                     | Unix seconds, `-1` = unknown; within 60 s of it the token is refreshed before uploading                                        |

A non-empty `accessToken` replaces any configured `Authorization` header. A 401 on upload triggers one
refresh and one retry; a second 401 halts the drain. If the app calls `setConfig` with new tokens during a
refresh, its tokens are kept.

`BackgroundTracking.onAuthorization(listener)` receives `AuthorizationEvent`, one per refresh attempt:
`{ success, status, response?, error? }`. `success` means the refresh endpoint answered 2xx. `response` is
the parsed body (any JSON value, typed `unknown`) with every string under a token-like key replaced by `"[REDACTED]"`. `error` is
`HTTP_<status>`, `NO_TOKEN` (2xx without a usable token; the upload then fails as a 401), `NETWORK` or
`REDIRECT_REFUSED`. Token values are never in events, errors or logs.

Local testing: `node example/server/mock-server.mjs [port]` (default 8787, 127.0.0.1 only).
