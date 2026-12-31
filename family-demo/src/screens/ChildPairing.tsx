import { useState } from 'react';
import { View } from 'react-native';

import { QrScanner } from '../QrScanner';
import { claimPairing } from '../api';
import { confirmChildPairing, reviewChildPairing, type ChildConfirm } from '../flows';
import type { Nav, Screen } from '../navigation';
import { hostOf } from '../setup';
import { Body, Button, ErrorText, Field, Page, Title, explain } from '../ui';

type Props = { nav: Nav; link?: Extract<Screen, { name: 'childPairing' }>['link'] };

/** The server address when the child types a code instead of opening a link; empty unless the build names one. */
const DEFAULT_URL = process.env.EXPO_PUBLIC_WT_SERVER_URL ?? '';

/** Pairing code (from the link, a scan or typed) and a display name. The host is confirmed before the claim. */
export function ChildPairing({ nav, link }: Props) {
  const [url, setUrl] = useState(link?.url ?? DEFAULT_URL);
  const [code, setCode] = useState(link?.code ?? '');
  const [name, setName] = useState('');
  const [confirming, setConfirming] = useState<ChildConfirm | null>(null);
  const [scanning, setScanning] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const review = () => {
    const result = reviewChildPairing({ url, code, name });
    if (!result.ok) return setError(result.error);
    setError('');
    setConfirming(result.confirm);
  };

  const claim = async (confirm: ChildConfirm) => {
    setBusy(true);
    try {
      await nav.setSession(await confirmChildPairing({ claimPairing }, confirm));
    } catch (e) {
      setConfirming(null);
      setError(explain(e, 'code'));
      setBusy(false);
    }
  };

  if (scanning) {
    return (
      <QrScanner
        expect="pair"
        onClose={() => setScanning(false)}
        onLink={(scanned) => {
          if (scanned.kind !== 'pair') return;
          setUrl(scanned.url);
          setCode(scanned.code);
          setError('');
          setScanning(false);
        }}
      />
    );
  }
  if (confirming) {
    return (
      <Page testID="screen-child-confirm">
        <Title>Pair with this server?</Title>
        <Body testID="confirm-host">{hostOf(confirming.url)}</Body>
        <Body>
          Only continue if a parent you know gave you this code. Your name, {confirming.name}, will
          be shown to them.
        </Body>
        <Button testID="confirm" label="Pair" busy={busy} onPress={() => claim(confirming)} />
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
    <Page testID="screen-child-pairing">
      <Title>Pair with a parent</Title>
      <Body>Open the link or scan the QR code your parent shows, or type the code.</Body>
      <Button
        testID="scan"
        kind="secondary"
        label="Scan QR code"
        onPress={() => setScanning(true)}
      />
      <View style={{ gap: 12 }}>
        <Field
          testID="code"
          label="Pairing code"
          value={code}
          onChangeText={setCode}
          autoCapitalize="characters"
          maxLength={12}
        />
        <Field
          testID="url"
          label="Server address"
          value={url}
          onChangeText={setUrl}
          keyboardType="url"
        />
        <Field
          testID="name"
          label="Your name"
          value={name}
          onChangeText={setName}
          autoCapitalize="words"
        />
      </View>
      {error ? <ErrorText>{error}</ErrorText> : null}
      <Button testID="continue" label="Continue" onPress={review} />
      <Button
        testID="back"
        kind="secondary"
        label="Back"
        onPress={() => nav.go({ name: 'role' })}
      />
    </Page>
  );
}
