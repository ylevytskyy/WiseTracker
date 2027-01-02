import { useEffect, useState } from 'react';
import { AppState, Linking, PermissionsAndroid, Platform, Text, View } from 'react-native';
import {
  isIgnoringBatteryOptimizations,
  requestAccess,
  requestIgnoreBatteryOptimizations,
  type AccessState,
} from 'wisetracker';

import { ACTIVITY_RECOGNITION, describeMotion, locationButtonLabel, motionAsked } from '../access';
import { loadFlags, saveFlags } from '../childFlags';
import { describeAccess } from '../childTracking';
import type { Nav } from '../navigation';
import type { Session } from '../setup';
import { Body, Button, ErrorText, Page, Title, colors } from '../ui';

type Child = Extract<Session, { role: 'child' }>;

const row = (label: string, ok: boolean | null) => (
  <Text style={{ fontSize: 16, color: colors.ink }}>
    {ok === null ? '\u25CB' : ok ? '\u2713' : '\u2717'} {label}
  </Text>
);

const sdk = Platform.OS === 'android' ? Number(Platform.Version) : 0;
const hasMotionStep = motionAsked(Platform.OS, sdk);

/**
 * Location access in the two steps the system needs: while using the app first, then in the background
 * ("Allow all the time" on Android, Always on iPhone). On Android the first request also asks for notifications.
 * A refusal is explained here; sharing starts only on Always access. On Android two more buttons ask for motion
 * detection and for running without battery limits; without them the start of a walk can be missed.
 * This is the only screen that asks for permissions.
 */
export function Permissions({ session, nav }: { session: Child; nav: Nav }) {
  const [access, setAccess] = useState<AccessState | null>(null);
  const [motion, setMotion] = useState<boolean | null>(null);
  const [unlimited, setUnlimited] = useState<boolean | null>(null);
  const [motionNote, setMotionNote] = useState('');
  const [busy, setBusy] = useState(false);
  const [failure, setFailure] = useState('');
  const description = access ? describeAccess(access, Platform.OS) : null;
  const locationLabel = locationButtonLabel(access);

  // Reads (does not ask) whether motion detection is already allowed.
  useEffect(() => {
    if (!hasMotionStep) return;
    let alive = true;
    PermissionsAndroid.check(ACTIVITY_RECOGNITION as never)
      .then((granted) => alive && setMotion(granted))
      .catch(() => {});
    return () => {
      alive = false;
    };
  }, []);

  // The system's battery question reports nothing back, so it is read on every return to the app.
  useEffect(() => {
    if (Platform.OS !== 'android') return;
    let alive = true;
    const read = () =>
      isIgnoringBatteryOptimizations()
        .then((on) => alive && setUnlimited(on))
        .catch(() => {});
    read();
    const sub = AppState.addEventListener('change', (s) => {
      if (s === 'active') read();
    });
    return () => {
      alive = false;
      sub.remove();
    };
  }, []);

  const ask = async () => {
    setBusy(true);
    setFailure('');
    try {
      await saveFlags(session.childId, {
        ...(await loadFlags(session.childId)),
        permissionsAsked: true,
      });
      let state = await requestAccess('whileUsing');
      setAccess(state);
      if (state.level !== 'none') {
        state = await requestAccess('always');
        setAccess(state);
      }
      // With the motion or battery step still open, stay here so it can be taken; Continue leaves.
      const stepOpen =
        (hasMotionStep && motion !== true) || (Platform.OS === 'android' && unlimited !== true);
      if (describeAccess(state, Platform.OS).ready && !stepOpen) {
        nav.go({ name: 'childHome' });
      }
    } catch {
      setFailure(
        'The system could not show the permission request. Open Settings and allow location.'
      );
    } finally {
      setBusy(false);
    }
  };

  const askMotion = async () => {
    setBusy(true);
    try {
      const result = await PermissionsAndroid.request(ACTIVITY_RECOGNITION as never);
      const described = describeMotion(result);
      setMotion(described.granted);
      setMotionNote(described.note ?? '');
    } catch {
      setMotionNote(describeMotion('denied').note ?? '');
    } finally {
      setBusy(false);
    }
  };

  const askUnlimited = () =>
    requestIgnoreBatteryOptimizations()
      .then((opened) => {
        if (!opened) setFailure('Open Settings and set Battery to Unrestricted for this app.');
      })
      .catch(() => setFailure('Open Settings and set Battery to Unrestricted for this app.'));

  return (
    <Page testID="screen-permissions">
      <Title>Location permission</Title>
      <Body>
        {session.parentName} will see where this phone is. To keep sharing while the screen is off,
        this app needs location access all the time. You can pause sharing whenever you want.
      </Body>
      <View style={{ gap: 6 }}>
        {row('1. Location while using the app', access ? access.level !== 'none' : null)}
        {row(
          Platform.OS === 'ios' ? '2. Location Always' : '2. Location "Allow all the time"',
          access ? access.level === 'always' : null
        )}
        {Platform.OS === 'android'
          ? row(
              '3. Notifications (shows that sharing is on)',
              access ? access.notificationsAllowed !== false : null
            )
          : null}
        {hasMotionStep ? row('4. Motion detection', motion) : null}
        {Platform.OS === 'android' ? row('5. No battery limits', unlimited) : null}
      </View>
      {description?.problem ? <ErrorText>{description.problem}</ErrorText> : null}
      {description?.notice ? <Body testID="permission-notice">{description.notice}</Body> : null}
      {failure ? <ErrorText>{failure}</ErrorText> : null}
      {locationLabel ? (
        <Button testID="allow" label={locationLabel} busy={busy} onPress={() => ask()} />
      ) : null}
      {hasMotionStep ? (
        <>
          <Body>
            Motion detection lets the phone notice when a walk starts and ends. It is not shared
            with {session.parentName}. Without it the start of a walk can be missing on the map.
          </Body>
          {motionNote ? <Body testID="motion-note">{motionNote}</Body> : null}
          {motion !== true ? (
            <Button
              testID="allow-motion"
              kind="secondary"
              label="Allow motion detection"
              busy={busy}
              onPress={() => askMotion()}
            />
          ) : null}
        </>
      ) : null}
      {unlimited === false ? (
        <>
          <Body>
            Some phones put this app to sleep while the screen is off. Let it run in the background,
            or parts of the route can be missing.
          </Body>
          <Button
            testID="allow-unlimited"
            kind="secondary"
            label="Run without battery limits"
            onPress={() => askUnlimited()}
          />
        </>
      ) : null}
      {description && !description.ready ? (
        <Button
          testID="open-settings"
          kind="secondary"
          label="Open Settings"
          onPress={() => Linking.openSettings()}
        />
      ) : null}
      <Button
        testID="back"
        kind="secondary"
        label={description?.ready ? 'Continue' : 'Back'}
        onPress={() => nav.go({ name: 'childHome' })}
      />
    </Page>
  );
}
