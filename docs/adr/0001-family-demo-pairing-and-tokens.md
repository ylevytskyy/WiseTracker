# 0001: Family demo pairing and scoped tokens

Status: accepted by the owner, 2026-12-10.

## Context

The demo server can be made public through a tunnel. Today one shared demo token gates everything, so anyone holding it sees every device. The family demo adds parents and children who must not see each other's data.

## Decision

The demo token only creates parents (and keeps the owner's web map). A parent gets a parent token and asks for single-use pairing codes (6 characters, 10 minutes, rate-limited claims). A child that claims a code gets a child token that can only upload its own points and pause or resume. Parent tokens reach only their own children, over REST and Socket.IO. Tokens are random 256-bit values, stored hashed, compared in constant time, never logged.

## Consequences

- Children never hold the demo token.
- Losing the app loses the tokens; there is no recovery.
- More server routes and tests than the shared-token shape.

## Alternatives

- One shared demo token for all: simpler, but no isolation between families.
- Accounts with email and password: real identity, but hashing, reset and sessions for no demo value.
