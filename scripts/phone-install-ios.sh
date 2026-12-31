#!/usr/bin/env bash
# Builds the Debug example app with the JS bundle embedded (runs away from the Mac, no Metro) and
# installs it on ONE named physical iPhone. Debug is required: release builds refuse every start
# until milestone 2 (development time source).
# Usage: scripts/phone-install-ios.sh <device-udid> <team-id>
# Signs with automatic development signing for the given team only. Grants nothing on the phone.
set -euo pipefail
UDID="${1:?usage: $0 <device-udid> <team-id>}"
TEAM="${2:?usage: $0 <device-udid> <team-id>}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
xcrun devicectl list devices 2>/dev/null | grep -F "$UDID" | grep -q physical || { echo "iPhone $UDID is not paired and available" >&2; exit 2; }
cd "$ROOT/example"
[ -d ios ] || npx expo prebuild --platform ios
cd ios
UPD=.xcode.env.updates
[ -e "$UPD" ] && { echo "$UPD already exists; not overwriting it" >&2; exit 2; }
trap 'rm -f "$ROOT/example/ios/$UPD"' EXIT
echo "unset SKIP_BUNDLING" > "$UPD"   # the Expo build phase sets SKIP_BUNDLING=1 for Debug
xcodebuild -workspace WiseTrackerExample.xcworkspace -scheme WiseTrackerExample -configuration Debug \
  -destination "id=$UDID" -derivedDataPath build/phone DEVELOPMENT_TEAM="$TEAM" CODE_SIGN_STYLE=Automatic \
  -allowProvisioningUpdates -allowProvisioningDeviceRegistration build
APP=build/phone/Build/Products/Debug-iphoneos/WiseTrackerExample.app
[ -f "$APP/main.jsbundle" ] || { echo "no embedded main.jsbundle in $APP" >&2; exit 1; }
xcrun devicectl device install app --device "$UDID" "$APP"
echo "installed on $UDID"
