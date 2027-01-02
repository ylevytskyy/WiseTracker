import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, AppState } from 'react-native';
import { BackgroundTracking, isIgnoringBatteryOptimizations } from 'wisetracker';

import type { PresetName } from '../api';
import {
  openChild,
  pauseChild,
  resetChild,
  resumeChild,
  ResetError,
  type OpenResult,
} from '../childLifecycle';
import { childPorts } from '../childPorts';
import { afterHttp, presetFromState, uploadAge, type ChildView } from '../childTracking';
import type { Nav } from '../navigation';
import { PRESET_LABEL } from '../presetView';
import type { Session } from '../setup';
import { Body, Button, ErrorText, Page, Title } from '../ui';

type Child = Extract<Session, { role: 'child' }>;

const RESET_FAILURE: Record<ResetError['step'], string> = {
  stop: 'Tracking could not be stopped, so the app was not reset. Try again.',
  clearQueue:
    'The locations waiting to be uploaded could not be deleted, so the app was not reset (they would go to a new pairing). Try again.',
  'engine.reset': 'The tracker settings could not be reset, so the app was not reset. Try again.',
};

/**
 * The Child screen: who the location goes to, the current preset, the last successful upload, and Pause sharing.
 * Sharing starts here once location access is Always (read, never asked for, on open). A 401 means the parent
 * unpaired this phone: it is remembered, tracking stops and the screen offers Reset app.
 */
export function ChildHome({ session, nav }: { session: Child; nav: Nav }) {
  const [view, setView] = useState<ChildView>({ phase: 'sharing', lastUploadAt: null });
  const [tracking, setTracking] = useState(false);
  const [preset, setPreset] = useState<PresetName>('balanced');
  const [limited, setLimited] = useState(false);
  const [blocked, setBlocked] = useState(false);
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const [now, setNow] = useState(() => Date.now());
  const alive = useRef(true);
  const ports = useMemo(() => childPorts(session), [session]);
  // App builds a new nav object on every render; the start effect must not rerun because of that.
  const navRef = useRef(nav);
  useEffect(() => {
    navRef.current = nav;
  });

  const refreshPreset = useCallback(async () => {
    try {
      const state = await BackgroundTracking.getState();
      if (alive.current) {
        setPreset(presetFromState(state));
        setTracking(state.enabled === true);
      }
      const unlimited = await isIgnoringBatteryOptimizations();
      if (alive.current) setLimited(!unlimited);
    } catch {
      // The labels keep their last value.
    }
  }, []);

  const show = useCallback((result: OpenResult) => {
    switch (result.phase) {
      case 'unpaired':
        setView((v) => ({ ...v, phase: 'unpaired' }));
        break;
      case 'permissions':
        navRef.current.go({ name: 'permissions' });
        break;
      case 'paused':
        setView((v) => ({ ...v, phase: 'paused' }));
        if (result.notice) setMessage(result.notice);
        break;
      case 'blocked':
        setBlocked(true);
        break;
      case 'sharing':
        setBlocked(false);
        break;
    }
  }, []);

  // The open check: starts sharing, or shows why not. Safe to run again.
  const open = useCallback(async () => {
    try {
      const result = await openChild(ports);
      if (!alive.current) return;
      show(result);
      if (result.phase !== 'permissions') await refreshPreset();
    } catch {
      if (alive.current) setMessage('Sharing could not start. Open Permissions and try again.');
    }
  }, [ports, show, refreshPreset]);

  // Start (or show why not) when the screen opens.
  useEffect(() => {
    alive.current = true;
    // The state updates happen after the awaited open check, not synchronously.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    open();
    return () => {
      alive.current = false;
    };
  }, [open]);

  // Coming back from Settings with access granted: while blocked, check again on 'active'.
  const blockedRef = useRef(false);
  useEffect(() => {
    blockedRef.current = blocked;
  }, [blocked]);

  // Upload results, tracking on/off, and coming back to the app. (Storing a 401 is done app-wide in App.)
  useEffect(() => {
    const subs = [
      BackgroundTracking.onHttp((e) => {
        setView((v) => afterHttp(v, e, Date.now()));
        refreshPreset();
      }),
      BackgroundTracking.onEnabledChange((on) => setTracking(on)),
      AppState.addEventListener('change', (s) => {
        if (s === 'active') {
          refreshPreset();
          if (blockedRef.current) open();
        }
      }),
    ];
    const timer = setInterval(() => setNow(Date.now()), 5000);
    return () => {
      subs.forEach((s) => s.remove());
      clearInterval(timer);
    };
  }, [refreshPreset, open]);

  // Not paired any more: stop tracking at once.
  useEffect(() => {
    if (view.phase !== 'unpaired') return;
    BackgroundTracking.stop()
      .then(() => refreshPreset())
      .catch(() => setMessage('Tracking could not be stopped. Reset the app.'));
  }, [view.phase, refreshPreset]);

  const pause = async () => {
    setBusy(true);
    setMessage('');
    try {
      const result = await pauseChild(ports);
      setView((v) => ({ ...v, phase: result.unpaired ? 'unpaired' : 'paused' }));
      if (!result.unpaired && !result.serverKnows) {
        setMessage('Paused here, but the server could not be told. It will be tried again.');
      }
    } catch {
      // The paused flag is saved before tracking is stopped, so the screen follows it.
      setView((v) => ({ ...v, phase: 'paused' }));
      setMessage('Tracking could not be stopped. Close and reopen the app to try again.');
    } finally {
      await refreshPreset();
      setBusy(false);
    }
  };

  const resume = async () => {
    setBusy(true);
    setMessage('');
    try {
      const result = await resumeChild(ports);
      if (result.ok) {
        setView((v) => ({ ...v, phase: 'sharing' }));
        setBlocked(false);
      } else if (result.reason === 'access') setMessage(result.problem);
      else if (result.reason === 'unpaired') setView((v) => ({ ...v, phase: 'unpaired' }));
      else if (result.reason === 'server')
        setMessage('The server could not be reached. Try again.');
      else setMessage('Sharing could not start. Open Permissions and try again.');
    } catch {
      setMessage('Sharing could not start. Open Permissions and try again.');
    } finally {
      await refreshPreset();
      setBusy(false);
    }
  };

  const reset = () =>
    Alert.alert('Reset the app?', 'This phone forgets its pairing and stops sharing.', [
      { text: 'Cancel', style: 'cancel' },
      {
        text: 'Reset',
        style: 'destructive',
        onPress: async () => {
          try {
            await resetChild(ports);
          } catch (e) {
            const text =
              e instanceof ResetError ? RESET_FAILURE[e.step] : 'The app could not be reset.';
            setMessage(text);
            Alert.alert('Reset failed', text);
            return;
          }
          await nav.setSession(null);
        },
      },
    ]);

  const resetButton = <Button testID="reset" kind="danger" label="Reset app" onPress={reset} />;

  if (view.phase === 'unpaired') {
    return (
      <Page testID="screen-child-home">
        <Title>Not paired</Title>
        <Body testID="child-status">
          {session.parentName} removed this phone. Location sharing is stopped. Reset the app to
          pair again.
        </Body>
        {message ? <ErrorText>{message}</ErrorText> : null}
        {resetButton}
      </Page>
    );
  }

  const paused = view.phase === 'paused';
  return (
    <Page testID="screen-child-home">
      <Title>{paused ? 'Sharing is paused' : `Sharing location with ${session.parentName}`}</Title>
      <Body testID="child-status">
        {paused
          ? `${session.parentName} sees that you paused. Nothing is shared until you resume.`
          : blocked
            ? 'Sharing is not running: location access is not set to all the time.'
            : tracking
              ? 'Tracking is on.'
              : 'Starting...'}
      </Body>
      <Body testID="child-preset">{`Preset: ${PRESET_LABEL[preset]}`}</Body>
      <Body testID="child-last-upload">{`Last upload: ${uploadAge(view.lastUploadAt, now)}`}</Body>
      {limited && !paused ? (
        <Body testID="child-battery-limits">
          This phone may put the app to sleep, and parts of the route can be missing. Open
          Permissions and choose Run without battery limits.
        </Body>
      ) : null}
      {message ? <ErrorText>{message}</ErrorText> : null}
      {paused ? (
        <Button testID="resume" label="Resume sharing" busy={busy} onPress={() => resume()} />
      ) : (
        <Button testID="pause" label="Pause sharing" busy={busy} onPress={() => pause()} />
      )}
      <Button
        testID="open-permissions"
        kind="secondary"
        label="Permissions"
        onPress={() => nav.go({ name: 'permissions' })}
      />
      {resetButton}
    </Page>
  );
}
