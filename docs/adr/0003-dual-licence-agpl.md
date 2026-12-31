# 0003: Dual licence, AGPL-3.0 plus a commercial licence

Status: accepted by the owner, 2026-12-31.

WiseTracker's own code is licensed under `AGPL-3.0-only` (`LICENSE`, and the `license` field of every own package), and offered under a separate commercial licence for closed-source use. This is the model WiseSip uses (its ADR 0006).

- An app that ships WiseTracker, or a service that runs a changed copy over a network, either publishes its source under the AGPL or needs the commercial licence. The commercial licence is agreed by email: hello@wiseland.dev.
- Contributions are accepted only with a contributor agreement that lets us relicense them; without it the commercial licence could not cover them.
- Dependencies must be permissive, except the closed Google libraries named in `ADDITIONAL-PERMISSION.md`. A GPL or AGPL dependency is refused, because it would block the commercial licence.
- The packages stay `"private": true`: this decision does not publish anything to npm.

Alternatives: MIT (allows closed copies, leaves nothing to license commercially); GPL-3.0 (someone running a changed server for others would not have to publish it).

## Google libraries

On Android the module links Google Play services, and the family demo also gets ML Kit through `expo-camera`. Both are proprietary, so people who redistribute an app under the AGPL could not publish all of its source. `ADDITIONAL-PERMISSION.md` grants an extra permission (AGPL section 7) for those libraries only, following the FSF's model text. It does not open closed-source use of WiseTracker: that still needs the commercial licence.
