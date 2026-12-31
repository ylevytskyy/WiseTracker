import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Text, View } from 'react-native';

import { listChildren, unpairChild, type ChildSummary } from '../api';
import { uploadAge } from '../childTracking';
import { latestRequest, unpairIgnoringGone } from '../liveTrack';
import type { Nav } from '../navigation';
import type { Session } from '../setup';
import { Body, Button, ErrorText, Page, Title, colors, explain } from '../ui';

type Parent = Extract<Session, { role: 'parent' }>;

const REFRESH_MS = 10000;

/** The children list: name, last seen, paused badge; open a child's map, add a child, unpair. */
export function ParentHome({ session, nav }: { session: Parent; nav: Nav }) {
  const [children, setChildren] = useState<ChildSummary[] | null>(null);
  const [error, setError] = useState('');
  const [now, setNow] = useState(() => Date.now());
  const [attempt, setAttempt] = useState(0);
  // Only the newest list request may set the state; an older, slower answer is ignored.
  const requests = useRef(latestRequest());

  useEffect(() => {
    let alive = true;
    const load = () => {
      const id = requests.current.start();
      return listChildren({ url: session.url, token: session.parentToken }).then(
        (list) => {
          if (!alive || !requests.current.isCurrent(id)) return;
          setError('');
          setChildren(list);
          setNow(Date.now());
        },
        (e) => {
          if (alive && requests.current.isCurrent(id)) setError(explain(e, 'parent token'));
        }
      );
    };
    // The first setState happens after the awaited request, not synchronously.

    load();
    const timer = setInterval(load, REFRESH_MS);
    return () => {
      alive = false;
      clearInterval(timer);
    };
  }, [session.url, session.parentToken, attempt]);

  const unpair = useCallback(
    async (child: ChildSummary) => {
      try {
        await unpairIgnoringGone(() =>
          unpairChild({ url: session.url, token: session.parentToken }, child.id)
        );
        // A list request started before the unpair may still list the child; its answer is stale now.
        requests.current.invalidate();
        setChildren((list) => (list ? list.filter((c) => c.id !== child.id) : list));
        setAttempt((n) => n + 1);
      } catch (e) {
        setError(explain(e, 'child'));
      }
    },
    [session.url, session.parentToken]
  );

  const confirmUnpair = (child: ChildSummary) =>
    Alert.alert(
      `Unpair ${child.name}?`,
      'The phone stops sharing and shows "Not paired". Positions already recorded stay on the server.',
      [
        { text: 'Cancel', style: 'cancel' },
        { text: 'Unpair', style: 'destructive', onPress: () => unpair(child) },
      ]
    );

  const reset = () =>
    Alert.alert('Reset the app?', 'This phone forgets its role and the server link.', [
      { text: 'Cancel', style: 'cancel' },
      { text: 'Reset', style: 'destructive', onPress: () => nav.setSession(null) },
    ]);

  return (
    <Page testID="screen-parent-home">
      <Title>Hello, {session.name}</Title>
      <Body testID="children-count">
        {children === null ? 'Loading children...' : `Children: ${children.length}`}
      </Body>
      {error ? <ErrorText>{error}</ErrorText> : null}
      <View style={{ gap: 14 }}>
        {(children ?? []).map((c) => (
          <View
            key={c.id}
            testID={`row-${c.id}`}
            style={{
              gap: 8,
              padding: 12,
              borderWidth: 1,
              borderColor: colors.line,
              borderRadius: 12,
            }}
          >
            <Text style={{ fontSize: 18, fontWeight: '600', color: colors.ink }}>{c.name}</Text>
            <Text testID={`seen-${c.id}`} style={{ color: colors.muted }}>
              Last seen: {uploadAge(c.lastSeenAt, now)}
            </Text>
            {c.paused ? (
              <Text testID={`paused-${c.id}`} style={{ color: colors.danger, fontWeight: '600' }}>
                Paused by child
              </Text>
            ) : null}
            <Button
              testID={`child-${c.id}`}
              label="Open map"
              onPress={() => nav.go({ name: 'childMap', childId: c.id, childName: c.name })}
            />
            <Button
              testID={`unpair-${c.id}`}
              kind="secondary"
              label="Unpair"
              onPress={() => confirmUnpair(c)}
            />
          </View>
        ))}
      </View>
      <Button testID="add-child" label="Add a child" onPress={() => nav.go({ name: 'addChild' })} />
      <Button
        testID="refresh"
        kind="secondary"
        label="Refresh"
        onPress={() => setAttempt((n) => n + 1)}
      />
      <Button testID="reset" kind="danger" label="Reset app" onPress={reset} />
    </Page>
  );
}
