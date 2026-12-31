import { StatusBar } from 'expo-status-bar';
import { useState } from 'react';
import { Pressable, StyleSheet, Text, View } from 'react-native';

import DemoScreen from './src/DemoScreen';
import JourneyScreen from './src/JourneyScreen';
import { startMatrixDriver } from './src/matrixDriver';

// Debug builds only: lets scripts/http-matrix.sh drive the HTTP sync against the local mock server.
startMatrixDriver();

type Tab = 'journey' | 'demo';

// The example app: the journey screen (access, time limit, Start, End, Resume and live status), and
// the Demo screen that uploads locations to the local live-map server. Journey is the default.
export default function App() {
  const [tab, setTab] = useState<Tab>('journey');
  return (
    <View style={styles.root}>
      <View style={styles.body}>
        {/* Both stay mounted so the Demo form (token) survives a tab switch. */}
        <View style={[styles.pane, tab !== 'journey' && styles.hidden]}>
          <JourneyScreen />
        </View>
        <View style={[styles.pane, tab !== 'demo' && styles.hidden]}>
          <DemoScreen />
        </View>
      </View>
      <View style={styles.switcher}>
        {(['journey', 'demo'] as const).map((t) => (
          <Pressable
            key={t}
            testID={`tab-${t}`}
            accessibilityRole="button"
            accessibilityState={{ selected: tab === t }}
            onPress={() => setTab(t)}
            style={[styles.tab, tab === t && styles.tabSelected]}
          >
            <Text style={[styles.tabText, tab === t && styles.tabTextSelected]}>
              {t === 'journey' ? 'Journey' : 'Demo'}
            </Text>
          </Pressable>
        ))}
      </View>
      <StatusBar style="dark" />
    </View>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1, backgroundColor: '#F2F4F7' },
  body: { flex: 1 },
  pane: { flex: 1 },
  hidden: { display: 'none' },
  switcher: {
    flexDirection: 'row',
    gap: 8,
    paddingHorizontal: 20,
    paddingTop: 8,
    paddingBottom: 24,
    backgroundColor: '#FFFFFF',
  },
  tab: {
    flex: 1,
    alignItems: 'center',
    paddingVertical: 10,
    borderRadius: 12,
    backgroundColor: '#EEF0F4',
  },
  tabSelected: { backgroundColor: '#12161C' },
  tabText: { fontSize: 15, fontWeight: '600', color: '#374151' },
  tabTextSelected: { color: '#FFFFFF' },
});
