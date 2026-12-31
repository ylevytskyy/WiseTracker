// @maplibre/maplibre-react-native 10.4.x declares a buildConfigField in its Android library, but the Android Gradle
// Plugin used by Expo SDK 58 no longer generates BuildConfig classes by default, so the build fails with
// "defaultConfig contains custom BuildConfig fields, but the feature is disabled". This turns the feature on for
// that one library, before its own android {} block runs. The library's sources are not changed.
const { withProjectBuildGradle } = require('expo/config-plugins');

const MARKER = '// wisetracker-family: maplibre buildConfig';
const SNIPPET = `
${MARKER}
subprojects { sub ->
  if (sub.name == 'maplibre_maplibre-react-native') {
    sub.plugins.withId('com.android.library') {
      sub.android.buildFeatures.buildConfig = true
    }
  }
}
`;

module.exports = function withMaplibreBuildConfig(config) {
  return withProjectBuildGradle(config, (c) => {
    if (c.modResults.language !== 'groovy') {
      throw new Error('with-maplibre-buildconfig: expected a Groovy build.gradle');
    }
    if (!c.modResults.contents.includes(MARKER)) c.modResults.contents += SNIPPET;
    return c;
  });
};
