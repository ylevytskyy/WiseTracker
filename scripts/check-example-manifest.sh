#!/usr/bin/env bash
# Checks the example app's Android backup settings and minimum API after a fresh prebuild:
# merged manifest has allowBackup=false, the data extraction rules, minSdk >= 29 and private boot and geofence receivers, and the
# rules file excludes every domain for both cloud backup and device transfer.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
export EXPO_NO_TELEMETRY=1
cd "$ROOT/example"
npx expo prebuild --platform android --no-install
cd android
./gradlew :app:processDebugManifest --rerun
M=app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml
fail() { echo "MANIFEST CHECK FAILED: $1" >&2; exit 1; }
grep -q 'android:allowBackup="false"' "$M" || fail "allowBackup is not false"
grep -q 'android:dataExtractionRules="@xml/wisetracker_data_extraction_rules"' "$M" || fail "no data extraction rules attribute"
MIN=$(grep -o 'android:minSdkVersion="[0-9]*"' "$M" | head -1 | grep -o '[0-9]*') || true
[ -n "${MIN:-}" ] && [ "$MIN" -ge 29 ] || fail "minSdkVersion is '${MIN:-missing}', need 29 or more"
# Only the system sends the boot broadcasts; the receiver needs no export (WorkManager's own boot receiver has none).
BOOT=$(tr '\n' ' ' < "$M" | grep -o '<receiver[^>]*test.invalid.wisetracker.BootReceiver[^>]*>') || fail "BootReceiver is missing from the merged manifest"
echo "$BOOT" | grep -q 'android:exported="false"' || fail "BootReceiver is exported"
# Play services delivers user geofence transitions through a PendingIntent; the receiver stays private to the app.
GEO=$(tr '\n' ' ' < "$M" | grep -o '<receiver[^>]*test.invalid.wisetracker.GeofenceTransitionReceiver[^>]*>') || fail "GeofenceTransitionReceiver is missing from the merged manifest"
echo "$GEO" | grep -q 'android:exported="false"' || fail "GeofenceTransitionReceiver is exported"
RULES=app/src/main/res/xml/wisetracker_data_extraction_rules.xml
[ -f "$RULES" ] || fail "rules file missing"
for section in cloud-backup device-transfer; do
  body=$(awk "/<$section>/{f=1;next} /<\/$section>/{f=0} f" "$RULES")
  [ -n "$body" ] || fail "section $section missing"
  for d in root file database sharedpref external device_root device_file device_database device_sharedpref; do
    echo "$body" | grep -q "<exclude domain=\"$d\"" || fail "$section does not exclude $d"
  done
  echo "$body" | grep -q "<include" && fail "$section has an include"
done
echo "manifest ok: allowBackup=false, minSdk=$MIN, BootReceiver and GeofenceTransitionReceiver not exported, rules exclude every domain for cloud-backup and device-transfer"
