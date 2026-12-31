// Turns off Android cloud backup and device-to-device transfer for the family demo app, so the
// encrypted location database and its journey state are never copied off the phone.
// app.json sets android.allowBackup=false; this plugin adds the Android 12+ data extraction rules
// (and the older full backup rules) that exclude every domain.
const fs = require('fs');
const path = require('path');
const {
  withAndroidManifest,
  withAppBuildGradle,
  withDangerousMod,
} = require('expo/config-plugins');

// Android 10 (API 29) is the lowest supported version; Expo's default is lower.
const MIN_SDK = 29;

const EXTRACTION = `<?xml version="1.0" encoding="utf-8"?>
<data-extraction-rules>
  <cloud-backup>
    <exclude domain="root" />
    <exclude domain="file" />
    <exclude domain="database" />
    <exclude domain="sharedpref" />
    <exclude domain="external" />
    <exclude domain="device_root" />
    <exclude domain="device_file" />
    <exclude domain="device_database" />
    <exclude domain="device_sharedpref" />
  </cloud-backup>
  <device-transfer>
    <exclude domain="root" />
    <exclude domain="file" />
    <exclude domain="database" />
    <exclude domain="sharedpref" />
    <exclude domain="external" />
    <exclude domain="device_root" />
    <exclude domain="device_file" />
    <exclude domain="device_database" />
    <exclude domain="device_sharedpref" />
  </device-transfer>
</data-extraction-rules>
`;

const FULL_BACKUP = `<?xml version="1.0" encoding="utf-8"?>
<full-backup-content>
  <exclude domain="root" />
  <exclude domain="file" />
  <exclude domain="database" />
  <exclude domain="sharedpref" />
  <exclude domain="external" />
</full-backup-content>
`;

module.exports = function withNoBackup(config) {
  config = withAppBuildGradle(config, (c) => {
    const from = 'minSdkVersion rootProject.ext.minSdkVersion';
    const to = `minSdkVersion Math.max(rootProject.ext.minSdkVersion as int, ${MIN_SDK})`;
    if (c.modResults.contents.includes(from)) {
      c.modResults.contents = c.modResults.contents.replace(from, to);
    } else if (!c.modResults.contents.includes(to)) {
      throw new Error('with-no-backup: could not set minSdkVersion in app/build.gradle');
    }
    return c;
  });
  config = withAndroidManifest(config, (c) => {
    const app = c.modResults.manifest.application[0];
    app.$['android:allowBackup'] = 'false';
    app.$['android:dataExtractionRules'] = '@xml/wisetracker_data_extraction_rules';
    app.$['android:fullBackupContent'] = '@xml/wisetracker_full_backup_content';
    return c;
  });
  return withDangerousMod(config, [
    'android',
    (c) => {
      const dir = path.join(c.modRequest.platformProjectRoot, 'app/src/main/res/xml');
      fs.mkdirSync(dir, { recursive: true });
      fs.writeFileSync(path.join(dir, 'wisetracker_data_extraction_rules.xml'), EXTRACTION);
      fs.writeFileSync(path.join(dir, 'wisetracker_full_backup_content.xml'), FULL_BACKUP);
      return c;
    },
  ]);
};
