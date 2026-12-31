import { useState } from 'react';
import { View } from 'react-native';

import { QrScanner } from '../QrScanner';
import { createParent } from '../api';
import { confirmParentSetup, reviewParentSetup, type ParentConfirm } from '../flows';
import type { Nav, Screen } from '../navigation';
import { builtInServer, hostOf } from '../setup';
import { Body, Button, ErrorText, Field, Page, Title, explain } from '../ui';

type Props = { nav: Nav; link?: Extract<Screen, { name: 'parentSetup' }>['link'] };

/**
 * Server address + demo token (from the setup link, a scan or typed), then a display name. The host is confirmed first.
 * When the build has the server built in (builtInServer), only the name is asked and there is no host to confirm.
 */
export function ParentSetup({ nav, link }: Props) {
  const [builtIn] = useState(() => (link ? null : builtInServer()));
  const [url, setUrl] = useState(link?.url ?? builtIn?.url ?? '');
  const [token, setToken] = useState(link?.token ?? builtIn?.token ?? '');
  const [name, setName] = useState('');
  const [confirming, setConfirming] = useState<ParentConfirm | null>(null);
  const [scanning, setScanning] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const review = () => {
    const result = reviewParentSetup({ url, token, name });
    if (!result.ok) return setError(result.error);
    setError('');
    if (builtIn) void create(result.confirm);
    else setConfirming(result.confirm);
  };

  async function create(confirm: ParentConfirm) {
    setBusy(true);
    try {
      // The token field is only read here, after the host was confirmed; the session never holds it.
      const session = await confirmParentSetup({ createParent }, confirm, token);
      await nav.setSession(session);
    } catch (e) {
      setConfirming(null);
      setError(explain(e, 'token'));
      setBusy(false);
    }
  }

  if (scanning) {
    return (
      <QrScanner
        expect="setup"
        onClose={() => setScanning(false)}
        onLink={(scanned) => {
          if (scanned.kind !== 'setup') return;
          setUrl(scanned.url);
          setToken(scanned.token);
          setError('');
          setScanning(false);
        }}
      />
    );
  }
  if (confirming) {
    return (
      <Page testID="screen-parent-confirm">
        <Title>Connect to this server?</Title>
        <Body testID="confirm-host">{hostOf(confirming.url)}</Body>
        <Body>
          Only continue if you know this address. It will create a parent called {confirming.name}.
        </Body>
        <Button testID="confirm" label="Connect" busy={busy} onPress={() => create(confirming)} />
        <Button
          testID="cancel"
          kind="secondary"
          label="Cancel"
          onPress={() => setConfirming(null)}
        />
      </Page>
    );
  }
  return (
    <Page testID="screen-parent-setup">
      <Title>Parent setup</Title>
      {builtIn ? (
        <Body>Enter your name. Your children will see it when they pair.</Body>
      ) : (
        <>
          <Body>Scan the QR code the server printed, or type its address and token.</Body>
          <Button
            testID="scan"
            kind="secondary"
            label="Scan QR code"
            onPress={() => setScanning(true)}
          />
        </>
      )}
      <View style={{ gap: 12 }}>
        {builtIn ? null : (
          <>
            <Field
              testID="url"
              label="Server address"
              value={url}
              onChangeText={setUrl}
              keyboardType="url"
              placeholder="https://"
            />
            <Field
              testID="token"
              label="Server token"
              value={token}
              onChangeText={setToken}
              secureTextEntry
            />
          </>
        )}
        <Field
          testID="name"
          label="Your name"
          value={name}
          onChangeText={setName}
          autoCapitalize="words"
        />
      </View>
      {error ? <ErrorText>{error}</ErrorText> : null}
      <Button testID="continue" label="Continue" busy={busy} onPress={review} />
      <Button
        testID="back"
        kind="secondary"
        label="Back"
        onPress={() => nav.go({ name: 'role' })}
      />
    </Page>
  );
}
