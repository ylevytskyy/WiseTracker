#!/usr/bin/env bash
# Builds the example app in Release, installs it on the emulator wt_probe_36_1 (port 5556), and checks
# with Maestro (example/e2e/android-release.yaml) that starting a journey fails with
# DEV_TIME_SOURCE_IN_RELEASE. Starts the emulator only if adb shows none on 5556, and kills only an
# emulator it started. Needs nothing from Metro: the Release build carries its own JavaScript.
# Logs go to logs/release-check-android.log, a screenshot to logs/shots/. Exits non-zero on any failure.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
export PATH="$ANDROID_HOME/platform-tools:$PATH" EXPO_NO_TELEMETRY=1 CI=1
SERIAL=emulator-5556
APP_ID=test.invalid.wisetracker.example
mkdir -p "$ROOT/logs/shots"
STARTED=0
LOG="$ROOT/logs/release-check-android.log"
: > "$LOG"
# Everything goes to the log; the summary goes to the terminal (fd 3) when the script ends.
exec 3>&1
exec >> "$LOG" 2>&1
cleanup() {
  rc=$?
  trap - EXIT
  if [ "$STARTED" = 1 ]; then adb -s "$SERIAL" emu kill >/dev/null 2>&1 || true; fi
  grep -E "Flow|COMPLETED|FAILED|Assertion|==" "$LOG" | tail -10 >&3 || true
  echo "exit $rc; log: $LOG" >&3
  exit $rc
}
trap cleanup EXIT
# Starts the emulator only if adb shows none on 5556; never touches other emulators.
start_emulator() {
  if ! adb devices | grep -q "^$SERIAL[[:space:]]*device"; then
    "$ANDROID_HOME/emulator/emulator" -avd wt_probe_36_1 -no-window -no-audio -no-boot-anim -no-snapshot-save -port 5556 >> "$LOG" 2>&1 &
    STARTED=1
    adb -s "$SERIAL" wait-for-device
    for _ in $(seq 1 100); do
      [ "$(adb -s "$SERIAL" shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && break
      sleep 3
    done
  fi
}
grant_all() {
  for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS; do
    adb -s "$SERIAL" shell pm grant "$APP_ID" "android.permission.$p"
  done
}

start_emulator
echo "== build (Release, $SERIAL)"
cd "$ROOT/example"
npx expo prebuild --platform android --no-install
(cd android && ./gradlew :app:assembleRelease -PreactNativeArchitectures=arm64-v8a)
echo "== install and check"
adb -s "$SERIAL" uninstall "$APP_ID" >/dev/null 2>&1 || true
adb -s "$SERIAL" install -r android/app/build/outputs/apk/release/app-release.apk
grant_all
cd "$ROOT"
maestro --udid "$SERIAL" test example/e2e/android-release.yaml
