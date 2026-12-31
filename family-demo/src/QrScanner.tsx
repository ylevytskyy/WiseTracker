import { Camera, CameraView } from 'expo-camera';
import { useEffect, useRef, useState } from 'react';
import { Linking, View } from 'react-native';

import { handleScan } from './scan';
import type { Link } from './setup';
import { Body, Button, ErrorText, Title } from './ui';

type Props = {
  /** The kind of link this screen accepts. */
  expect: Link['kind'];
  onLink: (link: Link) => void;
  onClose: () => void;
};

/**
 * Scans a QR code with the camera. The camera permission is asked here, when the person has tapped Scan and this
 * view opens, never earlier. The scanned text is parsed by handleScan and never shown.
 */
export function QrScanner({ expect, onLink, onClose }: Props) {
  const [permission, setPermission] = useState<'asking' | 'granted' | 'denied'>('asking');
  const [message, setMessage] = useState('');
  const lastData = useRef('');

  useEffect(() => {
    let alive = true;
    Camera.requestCameraPermissionsAsync()
      .then((r) => alive && setPermission(r.granted ? 'granted' : 'denied'))
      .catch(() => alive && setPermission('denied'));
    return () => {
      alive = false;
    };
  }, []);

  const onScanned = ({ data }: { data: string }) => {
    if (data === lastData.current) return;
    lastData.current = data;
    const result = handleScan(data, expect);
    if (result.ok) onLink(result.link);
    else setMessage(result.message);
  };

  return (
    <View style={{ flex: 1, backgroundColor: '#fff', padding: 20, paddingTop: 64, gap: 14 }}>
      <Title>Scan the QR code</Title>
      {permission === 'asking' ? <Body>Waiting for the camera permission...</Body> : null}
      {permission === 'denied' ? (
        <>
          <ErrorText>
            The camera is not allowed. Allow it in Settings, or type the details instead.
          </ErrorText>
          <Button
            testID="open-settings"
            kind="secondary"
            label="Open Settings"
            onPress={() => Linking.openSettings()}
          />
        </>
      ) : null}
      {permission === 'granted' ? (
        <View style={{ flex: 1, minHeight: 280, borderRadius: 12, overflow: 'hidden' }}>
          <CameraView
            testID="scan-camera"
            style={{ flex: 1 }}
            facing="back"
            barcodeScannerSettings={{ barcodeTypes: ['qr'] }}
            onBarcodeScanned={onScanned}
          />
        </View>
      ) : null}
      {message ? <ErrorText>{message}</ErrorText> : null}
      <Button testID="scan-close" kind="secondary" label="Close" onPress={onClose} />
    </View>
  );
}
