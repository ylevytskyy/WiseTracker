#!/usr/bin/env bash
# Runs the Android background flows (Maestro) on the emulator wt_probe_36_1, port 5556:
#   run 1: example/e2e/android-background.yaml  (3 min journey, app in the background past the limit)
#   run 2: example/e2e/android-notification-end.yaml (End tapped in the notification)
#   run 3: android-process-end-1/2.yaml (the process ends mid-journey: tracking stays off, only End)
#   run 4: android-location-services.yaml (Location Services off and on: pause, then continue)
#   run 5: android-while-using.yaml (background location revoked: limited mode keeps saving)
#   run 6: android-notifications-refused.yaml (notifications revoked: status says so, tracking goes on)
#   run 7: journey.yaml (the tracking screen: access, time limit, Start, End)
# Starts the emulator only if adb shows none on 5556, and kills only an emulator it started. Never
# touches other emulators. Builds the Debug example app, grants permissions with adb pm grant,
# starts Metro on port 8083 (the Debug app is pointed at it), plays a made-up route with adb emu geo fix (the script never prints or
# logs the coordinates), saves the tag WiseTracker log lines to logs/e2e-android-wisetracker.log, and checks the foreground service from outside. Logs go to logs/e2e-android.log,
# screenshots to logs/shots/. Exits non-zero on any failure.
# Options (environment): SKIP_BUILD=1 reuses the built APK; RUN=1..7 runs only that run.
# Emulator results prove only the code path, not real background behaviour.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
export PATH="$ANDROID_HOME/platform-tools:$PATH" EXPO_NO_TELEMETRY=1 CI=1
SERIAL=emulator-5556
APP_ID=test.invalid.wisetracker.example
mkdir -p "$ROOT/logs/shots"
STARTED=0
LOG="$ROOT/logs/e2e-android.log"
: > "$LOG"
# Everything goes to the log; the summary goes to the terminal (fd 3) when the script ends.
exec 3>&1
exec >> "$LOG" 2>&1
METRO=""
ROUTE=""
PREFS=$(mktemp)
cleanup() {
  rc=$?
  trap - EXIT
  [ -n "$ROUTE" ] && kill "$ROUTE" 2>/dev/null || true
  rm -f "$PREFS"
  # npx starts Metro as its child: stop what listens on our port (only ours, checked free before), then npx.
  if [ -n "$METRO" ]; then
    kill $(lsof -ti tcp:8083 -sTCP:LISTEN 2>/dev/null) 2>/dev/null || true
    kill "$METRO" 2>/dev/null || true
  fi
  # The WiseTracker diagnostics lines of this run (they carry no coordinates).
  adb -s "$SERIAL" logcat -d -s WiseTracker > "$ROOT/logs/e2e-android-wisetracker.log" 2>&1 || true
  if [ "$STARTED" = 1 ]; then adb -s "$SERIAL" emu kill >/dev/null 2>&1 || true; fi
  grep -E "Flow|COMPLETED|FAILED|Assertion|==|E2E|service=" "$LOG" | tail -30 >&3 || true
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
  for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS ACTIVITY_RECOGNITION; do
    adb -s "$SERIAL" shell pm grant "$APP_ID" "android.permission.$p"
  done
}

# A made-up route over open sea (South Atlantic), far from any person, road or place, at a fixed
# speed: one fix per second, 10 m south each time. Output goes to /dev/null, never to a log.
play_route() {
  local seconds=$1
  awk -v n="$seconds" 'BEGIN { for (i = 0; i < n; i++) printf "%.6f %.6f\n", -20.0, -30.0 - i * 0.0000899 }' |
    while read -r lon lat; do
      adb -s "$SERIAL" emu geo fix "$lon" "$lat" >/dev/null 2>&1 || true
      sleep 1
    done
}
# 1 when the tracking service of the example app is running.
service_running() {
  adb -s "$SERIAL" shell dumpsys activity services "$APP_ID" | grep -q "TrackingService" && echo 1 || echo 0
}
# 1 when the journey's own notification is posted: this app, notification ID 7301, channel
# wisetracker_tracking (not just any notification of the app or the system).
notification_posted() {
  adb -s "$SERIAL" shell dumpsys notification --noredact |
    grep -A15 "NotificationRecord.*pkg=$APP_ID.*id=7301" | grep -q "wisetracker_tracking" && echo 1 || echo 0
}
fail() { echo "E2E FAILED: $1"; exit 1; }

start_emulator
adb -s "$SERIAL" logcat -c || true
cd "$ROOT/example"
if [ "${SKIP_BUILD:-0}" != 1 ]; then
  echo "== build (Debug, $SERIAL)"
  npx expo prebuild --platform android --no-install
  (cd android && ./gradlew :app:assembleDebug -PreactNativeArchitectures=arm64-v8a)
fi
APK="$ROOT/example/android/app/build/outputs/apk/debug/app-debug.apk"
echo "== install, grant, Metro"
# Installs the app fresh (no journey state), grants the permissions and points it at our Metro.
install_app() {
  adb -s "$SERIAL" uninstall "$APP_ID" >/dev/null 2>&1 || true
  adb -s "$SERIAL" install -r "$APK"
  grant_all
  # A Debug app on an emulator asks 10.0.2.2:8081 for its JavaScript; point it at our Metro instead.
  printf "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n  <string name=\"debug_http_host\">10.0.2.2:8083</string>\n</map>\n" > "$PREFS"
  adb -s "$SERIAL" push "$PREFS" /data/local/tmp/wt_prefs.xml >/dev/null
  adb -s "$SERIAL" shell run-as "$APP_ID" mkdir -p shared_prefs
  adb -s "$SERIAL" shell run-as "$APP_ID" cp /data/local/tmp/wt_prefs.xml "shared_prefs/${APP_ID}_preferences.xml"
}
install_app
! lsof -nP -iTCP:8083 -sTCP:LISTEN >/dev/null 2>&1 || fail "port 8083 is already in use"
npx expo start --port 8083 --localhost > "$ROOT/logs/e2e-android-metro.log" 2>&1 &
METRO=$!
for _ in $(seq 1 60); do curl -s localhost:8083/status | grep -q running && break; sleep 1; done
open_app() {
  # A notification shade left open by an earlier flow would cover the app.
  adb -s "$SERIAL" shell cmd statusbar collapse || true
  adb -s "$SERIAL" shell am force-stop "$APP_ID"
  adb -s "$SERIAL" shell am start -n "$APP_ID/.MainActivity" >/dev/null
}
cd "$ROOT"

if [ "${RUN:-both}" = both ] || [ "${RUN:-both}" = 1 ]; then
echo "== run 1: time limit in the background"
open_app
play_route 400 & ROUTE=$!
( for i in $(seq 1 22); do sleep 10; echo "t+$((i*10))s service=$(service_running) notification=$(notification_posted)"; done ) > "$ROOT/logs/e2e-android-watch.log" 2>&1 &
WATCH=$!
maestro --udid "$SERIAL" test example/e2e/android-background.yaml
kill $ROUTE 2>/dev/null || true; ROUTE=""
wait $WATCH 2>/dev/null || true
echo "watch log:"; cat "$ROOT/logs/e2e-android-watch.log"
# The app is in the background from about 40 s to 170 s: the service and the journey's notification
# must be there at every sample in that period.
awk '/^t\+/ { n = substr($1, 3) + 0; if (n >= 40 && n <= 170) { total++; if ($2 != "service=1" || $3 != "notification=1") bad++ } }
     END { exit (total >= 10 && bad == 0) ? 0 : 1 }' "$ROOT/logs/e2e-android-watch.log" ||
  fail "the service and the journey's notification were not present at every sample while in the background"
[ "$(service_running)" = 0 ] || fail "the service is still running after the time limit"

fi
if [ "${RUN:-both}" = both ] || [ "${RUN:-both}" = 2 ]; then
echo "== run 2: End in the notification"
open_app
play_route 120 & ROUTE=$!
maestro --udid "$SERIAL" test example/e2e/android-notification-end.yaml
kill $ROUTE 2>/dev/null || true; ROUTE=""
[ "$(service_running)" = 0 ] || fail "the service is still running after End"
[ "$(notification_posted)" = 0 ] || fail "the notification is still posted after End"
fi
if [ "${RUN:-both}" = both ] || [ "${RUN:-both}" = 3 ]; then
echo "== run 3: the app process ends during a journey"
open_app
play_route 100 & ROUTE=$!
maestro --udid "$SERIAL" test example/e2e/android-process-end-1.yaml
adb -s "$SERIAL" shell am force-stop "$APP_ID"
sleep 5
[ "$(service_running)" = 0 ] || fail "the service is running after the process ended"
open_app
sleep 10
[ "$(service_running)" = 0 ] || fail "the service was restarted by a new process"
maestro --udid "$SERIAL" test example/e2e/android-process-end-2.yaml
kill $ROUTE 2>/dev/null || true; ROUTE=""
fi
if [ "${RUN:-both}" = both ] || [ "${RUN:-both}" = 4 ]; then
echo "== run 4: Location Services off and on"
open_app
play_route 150 & ROUTE=$!
( sleep 50; adb -s "$SERIAL" shell cmd location set-location-enabled false
  sleep 25; adb -s "$SERIAL" shell cmd location set-location-enabled true ) &
SWITCH=$!
maestro --udid "$SERIAL" test example/e2e/android-location-services.yaml
wait $SWITCH 2>/dev/null || true
kill $ROUTE 2>/dev/null || true; ROUTE=""
fi
if [ "${RUN:-both}" = both ] || [ "${RUN:-both}" = 5 ]; then
echo "== run 5: While Using access (limited mode)"
adb -s "$SERIAL" shell pm revoke "$APP_ID" android.permission.ACCESS_BACKGROUND_LOCATION
open_app
play_route 100 & ROUTE=$!
maestro --udid "$SERIAL" test example/e2e/android-while-using.yaml
kill $ROUTE 2>/dev/null || true; ROUTE=""
[ "$(service_running)" = 0 ] || fail "the service is still running after End (While Using)"
grant_all
fi
if [ "${RUN:-both}" = both ] || [ "${RUN:-both}" = 6 ]; then
echo "== run 6: notifications refused"
adb -s "$SERIAL" shell pm revoke "$APP_ID" android.permission.POST_NOTIFICATIONS
open_app
play_route 30 & ROUTE=$!
maestro --udid "$SERIAL" test example/e2e/android-notifications-refused.yaml
kill $ROUTE 2>/dev/null || true; ROUTE=""
grant_all
fi
if [ "${RUN:-both}" = both ] || [ "${RUN:-both}" = 7 ]; then
echo "== run 7: the tracking screen (journey.yaml)"
install_app  # earlier runs left an ended journey; this flow starts from "status: none"
open_app
play_route 100 & ROUTE=$!
maestro --udid "$SERIAL" test -e PLATFORM=android example/e2e/journey.yaml
kill $ROUTE 2>/dev/null || true; ROUTE=""
[ "$(service_running)" = 0 ] || fail "the service is still running after End (journey flow)"
fi
