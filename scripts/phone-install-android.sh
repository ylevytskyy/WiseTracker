#!/usr/bin/env bash
# Installs the Debug example app on ONE named physical Android phone, with the JS bundle embedded
# so it runs away from the Mac (no Metro). Debug is required: release builds refuse every start
# until milestone 2 (development time source).
# Usage: scripts/phone-install-android.sh <adb-serial> <expected-model-prefix>
#   e.g. scripts/phone-install-android.sh f16c992 SM-G986
# Refuses to run unless the serial is a connected physical device whose model starts with the prefix.
# Grants nothing: access and notifications are granted on the phone through the app, as a user would.
set -euo pipefail
SERIAL="${1:?usage: $0 <adb-serial> <expected-model-prefix>}"
WANT="${2:?usage: $0 <adb-serial> <expected-model-prefix>}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
export PATH="$ANDROID_HOME/platform-tools:$PATH" EXPO_NO_TELEMETRY=1 CI=1
case "$SERIAL" in emulator-*) echo "refusing: $SERIAL is an emulator" >&2; exit 2;; esac
adb devices | grep -qE "^$SERIAL[[:space:]]+device$" || { echo "phone $SERIAL is not connected and authorized" >&2; exit 2; }
MODEL=$(adb -s "$SERIAL" shell getprop ro.product.model | tr -d '\r')
case "$MODEL" in "$WANT"*) ;; *) echo "refusing: $SERIAL is '$MODEL', expected $WANT*" >&2; exit 2;; esac
cd "$ROOT/example"
[ -d android ] || npx expo prebuild --platform android --no-install
ASSETS=android/app/src/main/assets
BUNDLE="$ASSETS/index.android.bundle"
mkdir -p "$ASSETS"
trap 'rm -f "$ROOT/example/$BUNDLE"' EXIT
npx expo export:embed --platform android --dev false --bundle-output "$BUNDLE" --assets-dest android/app/build/phone-assets
(cd android && ./gradlew :app:assembleDebug -PreactNativeArchitectures=arm64-v8a)
APK=android/app/build/outputs/apk/debug/app-debug.apk
adb -s "$SERIAL" install -r "$APK"
echo "installed on $MODEL ($SERIAL)"
