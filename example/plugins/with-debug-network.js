// Network rules of the example app that differ between Debug and Release.
//
// Android: a network security config in the Debug source set only (app/src/debug), set through the Debug manifest.
//   Cleartext HTTP is allowed in Debug (Metro and the local mock server on 127.0.0.1 / localhost, as the Expo Debug
//   manifest already does with usesCleartextTraffic); the Release manifest sets nothing, so Release stays HTTPS-only.
//   When WT_MATRIX_CA names a PEM file (scripts/http-matrix.sh sets it), Debug builds also trust that certificate
//   through debug-overrides, which only applies to debuggable apps. That is what lets the HTTPS-to-HTTP row
//   talk TLS to the local mock server.
// iOS: Expo's template keeps NSAllowsLocalNetworking (Metro and the mock server on 127.0.0.1) in Info.plist. A build
//   phase deletes that exception from the built Info.plist in every configuration but Debug, so Release is HTTPS-only.
const fs = require('fs');
const path = require('path');
const { withDangerousMod, withXcodeProject } = require('expo/config-plugins');

const NSC = (withCa) => `<?xml version="1.0" encoding="utf-8"?>
<network-security-config>
  <!-- Debug builds only (this file lives in app/src/debug). -->
  <base-config cleartextTrafficPermitted="true" />
${
  withCa
    ? `  <debug-overrides>
    <trust-anchors>
      <certificates src="system" />
      <certificates src="@raw/wisetracker_matrix_ca" />
    </trust-anchors>
  </debug-overrides>
`
    : ''
}</network-security-config>
`;

const PHASE_NAME = 'Remove local networking exception (non-Debug)';
const PHASE_SCRIPT =
  'if [ "$CONFIGURATION" != "Debug" ]; then\n' +
  '  /usr/libexec/PlistBuddy -c "Delete :NSAppTransportSecurity:NSAllowsLocalNetworking" ' +
  '"${TARGET_BUILD_DIR}/${INFOPLIST_PATH}" 2>/dev/null || true\n' +
  'fi\n';

module.exports = function withDebugNetwork(config) {
  config = withDangerousMod(config, [
    'android',
    (c) => {
      const debugDir = path.join(c.modRequest.platformProjectRoot, 'app/src/debug');
      const ca = process.env.WT_MATRIX_CA;
      const withCa = Boolean(ca && fs.existsSync(ca));
      fs.mkdirSync(path.join(debugDir, 'res/xml'), { recursive: true });
      fs.writeFileSync(
        path.join(debugDir, 'res/xml/wisetracker_debug_network_security_config.xml'),
        NSC(withCa)
      );
      const rawFile = path.join(debugDir, 'res/raw/wisetracker_matrix_ca.pem');
      if (withCa) {
        fs.mkdirSync(path.dirname(rawFile), { recursive: true });
        fs.copyFileSync(ca, rawFile);
      } else {
        fs.rmSync(rawFile, { force: true });
      }
      const manifest = path.join(debugDir, 'AndroidManifest.xml');
      let xml = fs.readFileSync(manifest, 'utf8');
      if (!xml.includes('android:networkSecurityConfig')) {
        xml = xml.replace(
          '<application ',
          '<application android:networkSecurityConfig="@xml/wisetracker_debug_network_security_config" '
        );
        if (!xml.includes('android:networkSecurityConfig')) {
          throw new Error('with-debug-network: no <application> element in the Debug manifest');
        }
        fs.writeFileSync(manifest, xml);
      }
      return c;
    },
  ]);
  return withXcodeProject(config, (c) => {
    const project = c.modResults;
    const phases = project.hash.project.objects.PBXShellScriptBuildPhase || {};
    const exists = Object.values(phases).some(
      (p) => typeof p === 'object' && p.name === `"${PHASE_NAME}"`
    );
    if (!exists) {
      project.addBuildPhase([], 'PBXShellScriptBuildPhase', PHASE_NAME, null, {
        shellPath: '/bin/sh',
        shellScript: PHASE_SCRIPT,
      });
    }
    return c;
  });
};
