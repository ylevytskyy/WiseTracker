#!/usr/bin/env bash
# One check command: formatting, lint, TypeScript, Jest, Swift core tests, Kotlin core tests.
# Stops at the first failing step and exits non-zero. Run from anywhere: npm run check
set -euo pipefail
cd "$(dirname "$0")/.."

export CI=1
export EXPO_NO_TELEMETRY=1
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"

step() {
  printf '\n== %s ==\n' "$1"
  shift
  "$@"
}

step "prettier" npx prettier --check "**/*.{ts,tsx,js,cjs,json,md}"
step "eslint" npm run lint
step "typescript" npm run typecheck
step "jest" npm test
step "server tests" npm test --workspace wisetracker-demo-server
step "family demo tests" npm test --workspace wisetracker-family-demo
step "swift test" bash -c 'cd packages/wisetracker/ios && swift test'
step "kotlin tests" bash -c 'cd packages/wisetracker/core/kotlin && ./gradlew test'

printf '\nAll checks passed.\n'
