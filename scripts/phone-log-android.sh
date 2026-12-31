#!/usr/bin/env bash
# Dumps the WiseTracker diagnostics lines (logcat tag WiseTracker) of ONE named physical Android
# phone to logs/ (mode 600) and prints them. Only a debuggable build writes them, and they never
# contain a coordinate, an altitude or a distance. Reads the log only; changes nothing on the phone.
# Usage: scripts/phone-log-android.sh <adb-serial> ["MM-DD HH:MM:SS"]
#   The optional second argument keeps only lines from that phone-local time on.
# The serial is required; an emulator serial is refused, so the wrong device is never read.
set -euo pipefail
SERIAL="${1:?usage: $0 <adb-serial> [\"MM-DD HH:MM:SS\"]}"
SINCE="${2:-}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export PATH="$ANDROID_HOME/platform-tools:$PATH"
case "$SERIAL" in emulator-*) echo "refusing: $SERIAL is an emulator" >&2; exit 2;; esac
if [ -n "$SINCE" ] && ! [[ "$SINCE" =~ ^[0-9]{2}-[0-9]{2}\ [0-9]{2}:[0-9]{2}:[0-9]{2}$ ]]; then
  echo "bad time '$SINCE': use \"MM-DD HH:MM:SS\"" >&2
  exit 2
fi
adb devices | grep -qE "^$SERIAL[[:space:]]+device$" || { echo "phone $SERIAL is not connected and authorized" >&2; exit 2; }
umask 077
mkdir -p "$ROOT/logs"
OUT="$ROOT/logs/phone-wisetracker-$SERIAL-$(date +%Y%m%d-%H%M%S).log"
if [ -n "$SINCE" ]; then
  adb -s "$SERIAL" logcat -d -t "$SINCE.000" -s WiseTracker > "$OUT"
else
  adb -s "$SERIAL" logcat -d -s WiseTracker > "$OUT"
fi
chmod 600 "$OUT"
cat "$OUT"
echo "saved: $OUT ($(grep -c 'event=' "$OUT" || true) events)" >&2
