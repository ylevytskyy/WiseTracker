import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Platform,
  Pressable,
  ScrollView,
  StatusBar as RNStatusBar,
  StyleSheet,
  Switch,
  Text,
  TextInput,
  View,
} from 'react-native';
import {
  BackgroundTracking,
  getStatus,
  requestAccess,
  type AccessState,
  type TrackingConfig,
} from 'wisetracker';

import {
  baseFromPostUrl,
  buildDemoConfig,
  defaultDeviceId,
  extractPoint,
  initialDemoUrl,
  applyKeepGps,
  keepGpsFromState,
  modeFromState,
  precisionConfig,
  preciseWarning,
  PRECISION_OPTIONS,
  validateDemoInput,
  type PrecisionMode,
  type DemoErrors,
} from './demoConfig';
import { createConfigSession } from './configSession';
import { canStart } from './journeyView';

// The Demo screen: sends the recorded locations to the local demo server (server/) so a browser can
// show them on a map. Unlike the Journey screen it shows the last point's coordinates (it is a map
// demo). It never logs the token or coordinates.
// Expo inlines EXPO_PUBLIC_* only when read literally.
const ENV_URL = process.env.EXPO_PUBLIC_DEMO_URL ?? '';
const ENV_TOKEN = process.env.EXPO_PUBLIC_DEMO_TOKEN ?? '';

function errorText(e: unknown): string {
  return String((e as { code?: string }).code ?? 'error');
}

function Field({
  id,
  label,
  value,
  onChange,
  error,
  secure = false,
  editable,
}: {
  id: string;
  label: string;
  value: string;
  onChange: (v: string) => void;
  error?: string;
  secure?: boolean;
  editable: boolean;
}) {
  return (
    <View style={styles.field}>
      <Text style={styles.label}>{label}</Text>
      <TextInput
        testID={id}
        value={value}
        onChangeText={onChange}
        editable={editable}
        secureTextEntry={secure}
        autoCapitalize="none"
        autoCorrect={false}
        style={[styles.input, !editable && styles.inputLocked, error ? styles.inputError : null]}
      />
      {error ? <Text style={styles.error}>{error}</Text> : null}
    </View>
  );
}

export default function DemoScreen() {
  const [url, setUrl] = useState(initialDemoUrl(ENV_URL));
  const [token, setToken] = useState(ENV_TOKEN);
  const [deviceId, setDeviceId] = useState(defaultDeviceId(Platform.OS));
  const [errors, setErrors] = useState<DemoErrors>({});
  const [enabled, setEnabled] = useState(false);
  const [busy, setBusy] = useState(false);
  const [mode, setMode] = useState<PrecisionMode>('balanced');
  // A tap before getState() resolves wins over the stored mode.
  const userPickedMode = useRef(false);
  const [keepGps, setKeepGps] = useState(false);
  const userPickedKeepGps = useRef(false);
  const [access, setAccess] = useState<AccessState | null>(null);
  const [message, setMessage] = useState('');
  const [httpResult, setHttpResult] = useState('none yet');
  const [count, setCount] = useState(0);
  const [point, setPoint] = useState<{ lat: number; lng: number } | null>(null);
  const session = useRef(
    createConfigSession<TrackingConfig>({
      ready: (c) => BackgroundTracking.ready(c),
      setConfig: (c) => BackgroundTracking.setConfig(c),
    })
  ).current;

  // Prefill from a config that is already stored (the token stays in the secure store: only the URL
  // and the device id come back to the form).
  useEffect(() => {
    let cancelled = false;
    BackgroundTracking.getState()
      .then((state) => {
        if (cancelled) return;
        setEnabled(state.enabled === true);
        if (!userPickedMode.current) setMode(modeFromState(state));
        if (!userPickedKeepGps.current) setKeepGps(keepGpsFromState(state));
        const http = state.http as { url?: unknown; headers?: Record<string, unknown> } | undefined;
        if (typeof http?.url === 'string' && http.url !== '') {
          if (state.ready === true) session.markReadied();
          setUrl(baseFromPostUrl(http.url));
          const id = http.headers?.['X-Device-Id'];
          if (typeof id === 'string' && id !== '') setDeviceId(id);
        }
      })
      .catch(() => {});
    const subs = [
      BackgroundTracking.onHttp((e) =>
        setHttpResult(`${e.success ? 'ok' : 'failed'} (status ${e.status})`)
      ),
      BackgroundTracking.onLocation((loc) => {
        setCount((n) => n + 1);
        setPoint(extractPoint(loc));
      }),
      BackgroundTracking.onEnabledChange((on) => {
        setEnabled(on);
        if (!on) setAccess(null);
      }),
    ];
    return () => {
      cancelled = true;
      subs.forEach((s) => s.remove());
    };
  }, []);

  // The precise-location warning comes from the access read at Start only: requestAccess can prompt or
  // open Settings (iOS while-using/allow-once, Android background), so it is never called on foreground.
  // It is cleared when tracking stops (onEnabledChange below).

  // The tracking stream re-applies accuracy, distance filter and elasticity on setConfig (iOS
  // IOSMotionEffectExecutor.handleConfigCommitted, Android AndroidMotionEffectExecutor
  // .handleConfigCommitted), so no stop and start is needed while tracking.
  const changeMode = useCallback(
    async (next: PrecisionMode) => {
      if (next === mode) return;
      userPickedMode.current = true;
      setMessage('');
      if (!enabled) {
        setMode(next);
        return;
      }
      setBusy(true);
      try {
        await BackgroundTracking.setConfig(precisionConfig(next));
        setMode(next);
      } catch (e) {
        setMessage(errorText(e));
      } finally {
        setBusy(false);
      }
    },
    [mode, enabled]
  );

  // Keep GPS on: while tracking, switch stop detection off and restart moving (applyKeepGps), so the
  // stream turns on even when tracking already stopped at a stationary point or a stop countdown runs.
  // Off lets stop detection run again; the app goes stationary on its own after the next stop.
  const changeKeepGps = useCallback(
    async (next: boolean) => {
      userPickedKeepGps.current = true;
      setMessage('');
      if (!enabled) {
        setKeepGps(next);
        return;
      }
      setBusy(true);
      try {
        // The switch follows the stored config even if the pace change after it fails.
        await applyKeepGps(
          {
            setConfig: async (c) => {
              await BackgroundTracking.setConfig(c);
              setKeepGps(next);
            },
            changePace: (m) => BackgroundTracking.changePace(m),
          },
          next
        );
      } catch (e) {
        setMessage(errorText(e));
      } finally {
        setBusy(false);
      }
    },
    [enabled]
  );

  const start = useCallback(async () => {
    setMessage('');
    const checked = validateDemoInput({ url, token, deviceId });
    if (!checked.ok) {
      setErrors(checked.errors);
      return;
    }
    setErrors({});
    setBusy(true);
    try {
      const journey = await getStatus();
      if (journey && !canStart(journey.status)) {
        setMessage('A journey is active: end it on the Journey screen first');
        return;
      }
      // start() never asks for permission (the runtime just does not turn location on without it),
      // so ask here; "none" means tracking cannot run.
      const granted = await requestAccess('always');
      setAccess(granted);
      if (granted.level === 'none') {
        setMessage('Location access is denied: allow it in the system settings');
        return;
      }
      const config = buildDemoConfig(checked.value, mode, keepGps);
      await session.apply(config);
      setCount(0);
      setPoint(null);
      const state = await BackgroundTracking.start();
      setEnabled(state.enabled === true);
      if (keepGps && state.enabled === true) await BackgroundTracking.changePace(true);
    } catch (e) {
      setMessage(errorText(e));
    } finally {
      setBusy(false);
    }
  }, [url, token, deviceId, session, mode, keepGps]);

  const stop = useCallback(async () => {
    setMessage('');
    setBusy(true);
    try {
      const state = await BackgroundTracking.stop();
      setEnabled(state.enabled === true);
    } catch (e) {
      setMessage(errorText(e));
    } finally {
      setBusy(false);
    }
  }, []);

  return (
    <ScrollView
      style={styles.screen}
      contentContainerStyle={styles.content}
      keyboardShouldPersistTaps="handled"
    >
      <Text style={styles.title}>Live map demo</Text>
      <View style={styles.card}>
        <Field
          id="demo-url"
          label="Server URL"
          value={url}
          onChange={setUrl}
          error={errors.url}
          editable={!enabled}
        />
        <Field
          id="demo-token"
          label="Token"
          value={token}
          onChange={setToken}
          error={errors.token}
          secure
          editable={!enabled}
        />
        <Field
          id="demo-device"
          label="Device id"
          value={deviceId}
          onChange={setDeviceId}
          error={errors.deviceId}
          editable={!enabled}
        />
        <Text style={styles.label}>Precision</Text>
        <View style={styles.segments}>
          {PRECISION_OPTIONS.map((o) => (
            <Pressable
              key={o.mode}
              testID={`demo-mode-${o.mode}`}
              accessibilityRole="button"
              accessibilityState={{ selected: mode === o.mode, disabled: busy }}
              disabled={busy}
              onPress={() => void changeMode(o.mode)}
              style={[
                styles.segment,
                mode === o.mode && styles.segmentSelected,
                busy && styles.buttonDisabled,
              ]}
            >
              <Text style={[styles.segmentText, mode === o.mode && styles.segmentTextSelected]}>
                {o.label}
              </Text>
            </Pressable>
          ))}
        </View>
        <Text testID="demo-mode-tradeoff" style={styles.hint}>
          {PRECISION_OPTIONS.find((o) => o.mode === mode)?.tradeoff}
        </Text>
        <View style={styles.switchRow}>
          <View style={styles.switchText}>
            <Text style={styles.label}>Keep GPS on</Text>
            <Text style={styles.hint}>
              Shows moves of a few metres; GPS never turns off while standing still (more battery)
            </Text>
          </View>
          <Switch
            testID="demo-keep-gps"
            value={keepGps}
            disabled={busy}
            onValueChange={(v) => void changeKeepGps(v)}
          />
        </View>
        {preciseWarning(access) ? (
          <Text testID="demo-precise-warning" style={styles.warning}>
            {preciseWarning(access)}
          </Text>
        ) : null}
        <View style={styles.actions}>
          <Pressable
            testID="demo-start"
            accessibilityRole="button"
            disabled={enabled || busy}
            onPress={() => void start()}
            style={[
              styles.button,
              styles.buttonPrimary,
              (enabled || busy) && styles.buttonDisabled,
            ]}
          >
            <Text style={styles.buttonText}>Start</Text>
          </Pressable>
          <Pressable
            testID="demo-stop"
            accessibilityRole="button"
            disabled={!enabled || busy}
            onPress={() => void stop()}
            style={[
              styles.button,
              styles.buttonDanger,
              (!enabled || busy) && styles.buttonDisabled,
            ]}
          >
            <Text style={styles.buttonText}>Stop</Text>
          </Pressable>
        </View>
      </View>
      <View style={styles.card}>
        <Text
          testID="demo-state"
          style={styles.row}
        >{`state: ${enabled ? 'tracking' : 'stopped'}`}</Text>
        <Text testID="demo-http" style={styles.row}>{`last upload: ${httpResult}`}</Text>
        <Text testID="demo-count" style={styles.row}>{`locations: ${count}`}</Text>
        <Text testID="demo-point" style={styles.row}>
          {point
            ? `last point: ${point.lat.toFixed(5)}, ${point.lng.toFixed(5)}`
            : 'last point: none'}
        </Text>
        <Text testID="demo-message" style={styles.row}>{`error: ${message || 'none'}`}</Text>
      </View>
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: '#F2F4F7' },
  content: {
    paddingHorizontal: 20,
    paddingTop: Platform.OS === 'ios' ? 56 : (RNStatusBar.currentHeight ?? 24) + 8,
    paddingBottom: 24,
    gap: 10,
  },
  title: { fontSize: 26, fontWeight: '700', color: '#12161C' },
  card: { backgroundColor: '#FFFFFF', borderRadius: 18, padding: 14, gap: 8 },
  field: { gap: 4 },
  label: { fontSize: 13, fontWeight: '700', color: '#6B7280' },
  input: {
    borderRadius: 12,
    backgroundColor: '#EEF0F4',
    paddingHorizontal: 12,
    paddingVertical: 10,
    fontSize: 15,
    color: '#12161C',
  },
  inputLocked: { opacity: 0.55 },
  inputError: { borderWidth: 1, borderColor: '#D6403A' },
  error: { fontSize: 12, color: '#D6403A' },
  segments: { flexDirection: 'row', gap: 6 },
  segment: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    minHeight: 40,
    borderRadius: 12,
    backgroundColor: '#EEF0F4',
  },
  segmentSelected: { backgroundColor: '#12161C' },
  segmentText: { fontSize: 14, fontWeight: '600', color: '#374151' },
  segmentTextSelected: { color: '#FFFFFF' },
  hint: { fontSize: 12, color: '#6B7280' },
  switchRow: { flexDirection: 'row', alignItems: 'center', gap: 10 },
  switchText: { flex: 1, gap: 2 },
  warning: { fontSize: 13, fontWeight: '600', color: '#B45309' },
  actions: { flexDirection: 'row', gap: 10 },
  button: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    minHeight: 44,
    borderRadius: 14,
  },
  buttonPrimary: { backgroundColor: '#2563EB' },
  buttonDanger: { backgroundColor: '#D6403A' },
  buttonDisabled: { opacity: 0.4 },
  buttonText: { fontSize: 15, fontWeight: '700', color: '#FFFFFF' },
  row: { fontSize: 14, color: '#12161C' },
});
