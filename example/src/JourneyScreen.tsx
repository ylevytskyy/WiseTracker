import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Platform,
  Pressable,
  ScrollView,
  StatusBar as RNStatusBar,
  StyleSheet,
  Text,
  View,
} from 'react-native';
import {
  addListener,
  endJourney,
  getLibraryVersion,
  getLocations,
  getStatus,
  requestAccess,
  resumeJourney,
  startJourney,
} from 'wisetracker';
import type { AccessLevel, GapInfo, JourneyStatus } from 'wisetracker';

import {
  DEFAULT_LIMIT_MS,
  LIMIT_OPTIONS,
  canEnd,
  canResume,
  canStart,
  describeGap,
  formatAge,
  formatLimit,
  latestRecordedAt,
  showDelayed,
  statusTone,
  type Tone,
} from './journeyView';

// The tracking screen of the example app. It shows counts, times, status names and error codes
// only, never coordinates: saved locations are read for their recorded time and nothing else.
const OWNER = 'example-user';

const TONE_COLOR: Record<Tone, string> = {
  good: '#1F9D57',
  busy: '#D99A00',
  warn: '#E4701E',
  muted: '#8B909A',
};

/** One "label: value" line. The nested texts read as a single "label: value" string. */
function Row({
  id,
  label,
  value,
  wide = false,
}: {
  id: string;
  label: string;
  value: string;
  wide?: boolean;
}) {
  return (
    <View style={[styles.row, wide && styles.rowWide]}>
      <Text testID={id} style={styles.rowText}>
        <Text style={styles.rowLabel}>{label}</Text>
        {': '}
        <Text style={styles.rowValue}>{value}</Text>
      </Text>
    </View>
  );
}

function Button({
  id,
  title,
  onPress,
  kind = 'secondary',
  disabled = false,
}: {
  id: string;
  title: string;
  onPress: () => void;
  kind?: 'primary' | 'danger' | 'secondary';
  disabled?: boolean;
}) {
  return (
    <Pressable
      testID={id}
      accessibilityRole="button"
      accessibilityState={{ disabled }}
      disabled={disabled}
      onPress={onPress}
      style={({ pressed }) => [
        styles.button,
        kind === 'primary' && styles.buttonPrimary,
        kind === 'danger' && styles.buttonDanger,
        kind === 'secondary' && styles.buttonSecondary,
        disabled && styles.buttonDisabled,
        pressed && styles.buttonPressed,
      ]}
    >
      <Text style={[styles.buttonText, kind === 'secondary' && styles.buttonTextSecondary]}>
        {title}
      </Text>
    </Pressable>
  );
}

export default function JourneyScreen() {
  const [journeyId, setJourneyId] = useState<string | null>(null);
  const [status, setStatus] = useState('none');
  const [offers, setOffers] = useState<readonly string[]>([]);
  const [saved, setSaved] = useState(0);
  const [counted, setCounted] = useState(0);
  const [afterLimit, setAfterLimit] = useState(0);
  const [pastLimit, setPastLimit] = useState(0);
  const [mode, setMode] = useState('none');
  const [access, setAccess] = useState('unknown');
  const [notifications, setNotifications] = useState('unknown');
  const [gaps, setGaps] = useState<GapInfo[]>([]);
  const [delayed, setDelayed] = useState(false);
  const [events, setEvents] = useState(0);
  const [message, setMessage] = useState('');
  const [limitMs, setLimitMs] = useState(DEFAULT_LIMIT_MS);
  // Wall time of the latest location (event time minus its age); ticks once a second.
  const [lastFixAt, setLastFixAt] = useState<number | null>(null);
  const [now, setNow] = useState(Date.now());
  const startedAtWall = useRef<number | null>(null);

  const refresh = useCallback(async () => {
    try {
      const s = await getStatus();
      setStatus(s ? s.status : 'none');
      setMode(s?.mode ?? 'none');
      setOffers(s?.offers ?? []);
      setGaps(s?.gaps ?? []);
      setNotifications(String(s?.notificationsAllowed ?? 'unknown'));
      if (s) setJourneyId(s.id);
      if (s) {
        const all = await getLocations({ journeyId: s.id, owner: s.owner });
        setSaved(all.length);
        // Seed the latest-location age from the saved times, so it is right after End or a remount.
        const newest = latestRecordedAt(all.map((l) => l.recordedAtMs));
        if (newest !== null)
          setLastFixAt((prev) => (prev === null ? newest : Math.max(prev, newest)));
        // Saved locations recorded more than 3 s after the limit (counted, never shown).
        const limitAt = (startedAtWall.current ?? Infinity) + (s.deadlineMs - s.startedAtMs) + 3000;
        setAfterLimit(all.filter((l) => l.recordedAtMs > limitAt).length);
        setCounted(s.savedCount);
        if (s.status !== 'active') setDelayed(false);
        // Both times are on the protected clock, so this holds across a process restart.
        setPastLimit(
          s.lastLocationAtMs != null && s.lastLocationAtMs > s.deadlineMs + 3000 ? 1 : 0
        );
      }
    } catch (e) {
      setMessage(String((e as { code?: string }).code ?? 'error'));
    }
  }, []);

  useEffect(() => {
    const applyStatus = (s: JourneyStatus) => {
      setStatus(s.status);
      setOffers(s.offers);
      setMode(s.mode ?? 'none');
      setGaps(s.gaps);
    };
    const subs = [
      addListener('status', (s) => {
        applyStatus(s);
        void refresh();
      }),
      addListener('location', (e) => {
        setEvents((n) => n + 1);
        setLastFixAt(Date.now() - e.ageMs);
        setDelayed(false);
      }),
      addListener('gap', () => void refresh()),
      addListener('delayed', () => setDelayed(true)),
      addListener('error', (e) => setMessage(e.code)),
    ];
    void refresh();
    return () => subs.forEach((s) => s.remove());
  }, [refresh]);

  const running = !canStart(status);
  // Keep ticking once a location is known, also after End, so the age stays right.
  const hasFix = lastFixAt !== null;
  useEffect(() => {
    if (!hasFix) return;
    setNow(Date.now());
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [hasFix]);

  const run = async (fn: () => Promise<unknown>) => {
    setMessage('');
    try {
      await fn();
    } catch (e) {
      setMessage(String((e as { code?: string }).code ?? 'error'));
    }
    await refresh();
  };

  const ask = (level: AccessLevel) =>
    run(async () => {
      const a = await requestAccess(level);
      setAccess(a.precise || a.level === 'none' ? a.level : `${a.level}, approximate`);
    });

  const tone = statusTone(status as Parameters<typeof statusTone>[0]);
  const lastGap = gaps.length > 0 ? gaps[gaps.length - 1] : null;

  return (
    <ScrollView
      style={styles.screen}
      contentContainerStyle={styles.content}
      showsVerticalScrollIndicator={false}
    >
      <View style={styles.header}>
        <Text style={styles.title}>WiseTracker</Text>
        <View style={styles.versionBox}>
          <Text style={styles.caption}>Native library version </Text>
          <Text testID="library-version" style={styles.captionStrong}>
            {getLibraryVersion()}
          </Text>
        </View>
      </View>

      <View style={styles.card}>
        <View style={[styles.pill, { backgroundColor: TONE_COLOR[tone] + '22' }]}>
          <View style={[styles.dot, { backgroundColor: TONE_COLOR[tone] }]} />
          <Text testID="journey-status" style={[styles.pillText, { color: TONE_COLOR[tone] }]}>
            {`status: ${status}`}
          </Text>
        </View>
        <View style={styles.grid}>
          <Row id="journey-mode" label="mode" value={mode} />
          <Row id="saved-count" label="saved" value={String(saved)} />
          <Row id="gap-count" label="gaps" value={String(gaps.length)} />
          <Row id="notifications-allowed" label="notifications" value={notifications} />
          <Row
            id="last-location"
            label="latest location"
            value={formatAge(lastFixAt === null ? null : now - lastFixAt)}
            wide
          />
          <Row id="access-level" label="access" value={access} wide />
          <Row id="last-error" label="error" value={message || 'none'} wide />
        </View>
        {lastGap ? (
          <Text testID="last-gap" style={styles.note}>
            {`Last gap: ${describeGap(lastGap)}`}
          </Text>
        ) : null}
        {showDelayed(delayed, status) ? (
          <Text testID="delayed-note" style={[styles.note, styles.noteWarn]}>
            Locations are delayed
          </Text>
        ) : null}
      </View>

      <View style={styles.card}>
        <Text style={styles.sectionTitle}>Time limit</Text>
        <View style={styles.chips}>
          {LIMIT_OPTIONS.map((ms) => {
            const selected = ms === limitMs;
            return (
              <Pressable
                key={ms}
                testID={`limit-${ms / 60000}`}
                accessibilityRole="button"
                accessibilityState={{ selected, disabled: running }}
                disabled={running}
                onPress={() => setLimitMs(ms)}
                style={[styles.chip, selected && styles.chipSelected, running && styles.chipLocked]}
              >
                <Text style={[styles.chipText, selected && styles.chipTextSelected]}>
                  {formatLimit(ms)}
                </Text>
              </Pressable>
            );
          })}
        </View>
        <View style={styles.actions}>
          <Button
            id="start-journey"
            title="Start"
            kind="primary"
            disabled={running}
            onPress={() =>
              run(async () => {
                setEvents(0);
                setLastFixAt(null);
                setDelayed(false);
                startedAtWall.current = Date.now();
                await startJourney({
                  id: `journey-${Date.now()}`,
                  owner: OWNER,
                  timeLimitMs: limitMs,
                });
              })
            }
          />
          <Button
            id="end-journey"
            title="End"
            kind="danger"
            disabled={!canEnd(offers)}
            onPress={() => run(async () => journeyId && endJourney(journeyId))}
          />
          {canResume(offers) ? (
            <Button
              id="resume-journey"
              title="Resume"
              kind="primary"
              onPress={() => run(async () => journeyId && resumeJourney(journeyId))}
            />
          ) : null}
        </View>
      </View>

      <View style={styles.card}>
        <Text style={styles.sectionTitle}>Access</Text>
        <View style={styles.actions}>
          <Button id="request-access" title="Allow always" onPress={() => ask('always')} />
          <Button id="request-while-using" title="While using" onPress={() => ask('whileUsing')} />
          <Button id="refresh" title="Refresh" onPress={() => run(async () => {})} />
        </View>
      </View>

      <View style={styles.diagnostics}>
        <Text testID="status-count" style={styles.diag}>{`counted: ${counted}`}</Text>
        <Text testID="after-limit" style={styles.diag}>{`after-limit: ${afterLimit}`}</Text>
        <Text testID="past-limit" style={styles.diag}>{`past-limit: ${pastLimit}`}</Text>
        <Text testID="event-count" style={styles.diag}>{`events: ${events}`}</Text>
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
  header: { marginBottom: 2 },
  versionBox: { flexDirection: 'row' },
  title: { fontSize: 26, fontWeight: '700', color: '#12161C' },
  caption: { fontSize: 13, color: '#6B7280' },
  captionStrong: { fontSize: 13, fontWeight: '600', color: '#374151' },
  card: {
    backgroundColor: '#FFFFFF',
    borderRadius: 18,
    padding: 14,
    gap: 8,
    shadowColor: '#0B1B33',
    shadowOpacity: 0.07,
    shadowRadius: 12,
    shadowOffset: { width: 0, height: 4 },
    elevation: 2,
  },
  pill: {
    flexDirection: 'row',
    alignItems: 'center',
    alignSelf: 'flex-start',
    borderRadius: 999,
    paddingHorizontal: 12,
    paddingVertical: 6,
    marginBottom: 4,
  },
  dot: { width: 9, height: 9, borderRadius: 5, marginRight: 8 },
  pillText: { fontSize: 15, fontWeight: '700' },
  grid: { flexDirection: 'row', flexWrap: 'wrap' },
  row: { width: '50%', paddingVertical: 3 },
  rowWide: { width: '100%' },
  rowText: { fontSize: 14 },
  rowLabel: { color: '#6B7280' },
  rowValue: { color: '#12161C', fontWeight: '600' },
  note: { fontSize: 13, color: '#4B5563', backgroundColor: '#F2F4F7', borderRadius: 8, padding: 8 },
  noteWarn: { color: '#9A4A0D', backgroundColor: '#FDEBDD' },
  sectionTitle: { fontSize: 13, fontWeight: '700', color: '#6B7280', textTransform: 'uppercase' },
  chips: { flexDirection: 'row', gap: 8 },
  chip: {
    flex: 1,
    alignItems: 'center',
    paddingVertical: 8,
    borderRadius: 12,
    backgroundColor: '#EEF0F4',
  },
  chipSelected: { backgroundColor: '#12161C' },
  chipLocked: { opacity: 0.55 },
  chipText: { fontSize: 14, fontWeight: '600', color: '#374151' },
  chipTextSelected: { color: '#FFFFFF' },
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
  buttonSecondary: { backgroundColor: '#EEF0F4' },
  buttonDisabled: { opacity: 0.4 },
  buttonPressed: { opacity: 0.75 },
  buttonText: { fontSize: 15, fontWeight: '700', color: '#FFFFFF' },
  buttonTextSecondary: { color: '#1F2937' },
  diagnostics: { flexDirection: 'row', flexWrap: 'wrap', gap: 12, paddingHorizontal: 4 },
  diag: { fontSize: 12, color: '#8B909A' },
});
