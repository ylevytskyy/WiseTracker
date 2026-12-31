#!/usr/bin/env bash
# Runs the Android encrypted-store instrumented tests on emulator-5556 (wt_probe_36_1), then checks
# the example app's merged manifest and backup rules (scripts/check-example-manifest.sh). Starts the emulator only if adb shows none on 5556, and kills
# only an emulator it started. Never touches other emulators.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
export PATH="$ANDROID_HOME/platform-tools:$PATH" EXPO_NO_TELEMETRY=1
SERIAL=emulator-5556
mkdir -p "$ROOT/logs"
LOG="$ROOT/logs/test-android-store.log"
: > "$LOG"
STARTED=0
cleanup() { if [ "$STARTED" = 1 ]; then adb -s "$SERIAL" emu kill >/dev/null 2>&1 || true; fi; }
trap cleanup EXIT

if ! adb devices | grep -q "^$SERIAL[[:space:]]*device"; then
  "$ANDROID_HOME/emulator/emulator" -avd wt_probe_36_1 -no-window -no-audio -no-boot-anim -no-snapshot-save -port 5556 >> "$LOG" 2>&1 &
  STARTED=1
  adb -s "$SERIAL" wait-for-device
  for _ in $(seq 1 100); do
    [ "$(adb -s "$SERIAL" shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && break
    sleep 3
  done
fi

rc=0
# Steps are chained with && because set -e is ignored inside a group tested by ||.
(
  cd "$ROOT/example" &&
    # Re-applies app.json and the plugin, so the manifest, rules and minSdk are current.
    npx expo prebuild --platform android --no-install &&
    cd android &&
    ANDROID_SERIAL="$SERIAL" ./gradlew :wisetracker:connectedDebugAndroidTest &&
    # Merged manifest (allowBackup, minSdk 29) and the backup rules file content.
    "$ROOT/scripts/check-example-manifest.sh"
) >> "$LOG" 2>&1 || rc=$?
grep -E "tests completed|FAILED|BUILD|manifest ok" "$LOG" | tail -6 || true
echo "exit $rc; log: $LOG"
exit $rc
