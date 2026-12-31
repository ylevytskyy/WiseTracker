import { useEffect, useState } from 'react';
import { View } from 'react-native';
import QRCode from 'react-native-qrcode-svg';

import { createPairing } from '../api';
import type { Nav } from '../navigation';
import type { Session } from '../setup';
import { Body, Button, ErrorText, Page, Title, explain } from '../ui';

type Parent = Extract<Session, { role: 'parent' }>;

/** Asks the server for a pairing code and shows it as text and as a QR code of the pair link. */
export function AddChild({ session, nav }: { session: Parent; nav: Nav }) {
  const [pairing, setPairing] = useState<{ code: string; expiresAt: number; link: string } | null>(
    null
  );
  const [error, setError] = useState('');

  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    let alive = true;
    createPairing({ url: session.url, token: session.parentToken }).then(
      (made) => {
        if (!alive) return;
        setError('');
        setPairing(made);
      },
      (e) => {
        if (!alive) return;
        setPairing(null);
        setError(explain(e, 'parent token'));
      }
    );
    return () => {
      alive = false;
    };
  }, [session.url, session.parentToken, attempt]);

  return (
    <Page testID="screen-add-child">
      <Title>Add a child</Title>
      <Body>
        On the child's phone, open the app, choose the child role and scan the QR code, or enter
        this code and server address. The code works once and expires in 10 minutes.
      </Body>
      {error ? <ErrorText>{error}</ErrorText> : null}
      {pairing ? (
        <View style={{ alignItems: 'center', gap: 16 }}>
          <Body testID="pairing-code">{pairing.code}</Body>
          <Body testID="pairing-server">{session.url}</Body>
          <QRCode value={pairing.link} size={220} />
        </View>
      ) : null}
      <Button
        testID="new-code"
        kind="secondary"
        label="New code"
        onPress={() => setAttempt((n) => n + 1)}
      />
      <Button testID="done" label="Done" onPress={() => nav.go({ name: 'parentHome' })} />
    </Page>
  );
}
