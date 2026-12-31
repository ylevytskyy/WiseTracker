import { StatusBar } from 'expo-status-bar';
import { useCallback, useEffect, useRef, useState } from 'react';
import { ActivityIndicator, Alert, BackHandler, Linking, View } from 'react-native';
import { BackgroundTracking } from 'wisetracker';

import { onUploadResult } from './src/childLifecycle';
import { childPorts } from './src/childPorts';
import { backTarget, initialScreen, screenForLink, type Nav, type Screen } from './src/navigation';
import { AddChild } from './src/screens/AddChild';
import { ChildHome } from './src/screens/ChildHome';
import { ChildMap } from './src/screens/ChildMap';
import { ChildPairing } from './src/screens/ChildPairing';
import { History } from './src/screens/History';
import { MapCheck } from './src/screens/MapCheck';
import { ParentHome } from './src/screens/ParentHome';
import { ParentSetup } from './src/screens/ParentSetup';
import { Permissions } from './src/screens/Permissions';
import { RoleChoice } from './src/screens/RoleChoice';
import {
  isDevClientLink,
  loadSession,
  parseLink,
  resetSession,
  saveSession,
  type Session,
} from './src/setup';

export default function App() {
  const [ready, setReady] = useState(false);
  const [session, setSessionState] = useState<Session | null>(null);
  const [screen, setScreen] = useState<Screen>({ name: 'role' });
  // Links can arrive before the stored session has loaded; handlers read the latest values from refs.
  const sessionRef = useRef<Session | null>(null);
  const screenRef = useRef<Screen>(screen);
  useEffect(() => {
    screenRef.current = screen;
    sessionRef.current = session;
  }, [screen, session]);

  const go = useCallback((next: Screen) => setScreen(next), []);

  const setSession = useCallback(async (next: Session | null) => {
    if (next) await saveSession(next);
    else await resetSession();
    setSessionState(next);
    setScreen(initialScreen(next));
  }, []);

  const handleUrl = useCallback((url: string | null | undefined) => {
    if (!url || isDevClientLink(url)) return;
    const link = parseLink(url);
    if (!link) {
      Alert.alert(
        'Link not accepted',
        `This is not a valid WiseTracker Family link for this build (${url.split(/[?#]/)[0]}).`
      );
      return;
    }
    const target = screenForLink(link, sessionRef.current);
    if (!target) {
      Alert.alert('Already set up', 'Reset the app first to use another link.');
      return;
    }
    setScreen(target);
  }, []);

  useEffect(() => {
    let alive = true;
    (async () => {
      const stored = await loadSession().catch(() => null);
      if (!alive) return;
      sessionRef.current = stored;
      setSessionState(stored);
      setScreen(initialScreen(stored));
      setReady(true);
      handleUrl(await Linking.getInitialURL());
    })();
    const sub = Linking.addEventListener('url', (e) => handleUrl(e.url));
    return () => {
      alive = false;
      sub.remove();
    };
  }, [handleUrl]);

  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', () => {
      const target = backTarget(screenRef.current, sessionRef.current);
      if (!target) return false;
      setScreen(target);
      return true;
    });
    return () => sub.remove();
  }, []);

  // A 401 on an upload means the parent unpaired this phone. It is stored and tracking stops whatever screen is
  // open (the child screen reads the stored flag when it opens), so Not paired survives a restart.
  const childId = session?.role === 'child' ? session.childId : null;
  useEffect(() => {
    const current = sessionRef.current;
    if (!childId || current?.role !== 'child') return;
    const ports = childPorts(current);
    const sub = BackgroundTracking.onHttp((e) => {
      onUploadResult(ports, e)
        .then((result) => {
          if (result === 'unpaired' && screenRef.current.name !== 'childHome') {
            setScreen({ name: 'childHome' });
          }
        })
        .catch(() => Alert.alert('Not paired', 'Tracking could not be stopped. Reset the app.'));
    });
    return () => sub.remove();
  }, [childId]);

  const nav: Nav = { go, setSession };

  if (!ready) {
    return (
      <View style={{ flex: 1, justifyContent: 'center' }}>
        <ActivityIndicator />
      </View>
    );
  }
  return (
    <>
      <StatusBar style="dark" />
      {renderScreen(screen, session, nav)}
    </>
  );
}

function renderScreen(screen: Screen, session: Session | null, nav: Nav) {
  const parent = session?.role === 'parent' ? session : null;
  const child = session?.role === 'child' ? session : null;
  switch (screen.name) {
    case 'role':
      return <RoleChoice nav={nav} />;
    case 'mapCheck':
      return <MapCheck nav={nav} />;
    case 'parentSetup':
      return <ParentSetup key={screen.link?.token ?? 'typed'} nav={nav} link={screen.link} />;
    case 'childPairing':
      return <ChildPairing key={screen.link?.code ?? 'typed'} nav={nav} link={screen.link} />;
    case 'parentHome':
      return parent ? <ParentHome session={parent} nav={nav} /> : <RoleChoice nav={nav} />;
    case 'addChild':
      return parent ? <AddChild session={parent} nav={nav} /> : <RoleChoice nav={nav} />;
    case 'childMap':
      return parent ? (
        <ChildMap
          session={parent}
          nav={nav}
          childId={screen.childId}
          childName={screen.childName}
        />
      ) : (
        <RoleChoice nav={nav} />
      );
    case 'history':
      return parent ? (
        <History session={parent} nav={nav} childId={screen.childId} childName={screen.childName} />
      ) : (
        <RoleChoice nav={nav} />
      );
    case 'childHome':
      return child ? <ChildHome session={child} nav={nav} /> : <RoleChoice nav={nav} />;
    case 'permissions':
      return child ? <Permissions session={child} nav={nav} /> : <RoleChoice nav={nav} />;
  }
}
