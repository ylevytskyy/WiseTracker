import { useState } from 'react';
import { View } from 'react-native';

import { queuePreset, type Endpoint, type PresetChange, type PresetName } from '../api';
import { PRESET_LABEL, PRESET_ORDER, presetView } from '../presetView';
import { Body, Button, ErrorText, colors, explain } from '../ui';

/**
 * The child's tracker preset: what it is now, where the latest change stands (Pending, Delivered, Applied) and one
 * button per preset. `preset` is null until the first read of the server answered. The state arrives from the
 * parent screen (first read plus live 'preset' events); this component only asks for a change.
 */
export function PresetPicker({
  endpoint,
  childId,
  childName,
  preset,
  change,
  now,
  deliveredSeenAt,
  onQueued,
}: {
  endpoint: Endpoint;
  childId: string;
  childName: string;
  preset: PresetName | null;
  change: PresetChange | null;
  now: number;
  deliveredSeenAt: number | null;
  onQueued: (change: PresetChange) => void;
}) {
  const [busy, setBusy] = useState<PresetName | null>(null);
  const [error, setError] = useState('');

  if (preset === null) {
    return (
      <View
        testID="preset-picker"
        style={{ borderWidth: 1, borderColor: colors.line, padding: 12 }}
      >
        <Body testID="preset-state">Reading the tracker preset...</Body>
        {error ? <ErrorText>{error}</ErrorText> : null}
      </View>
    );
  }

  const view = presetView({ current: preset, change, childName, now, deliveredSeenAt });

  const choose = async (next: PresetName) => {
    setBusy(next);
    setError('');
    try {
      onQueued((await queuePreset(endpoint, childId, next)).presetChange);
    } catch (e) {
      setError(explain(e, 'parent token'));
    } finally {
      setBusy(null);
    }
  };

  return (
    <View
      testID="preset-picker"
      style={{ borderWidth: 1, borderColor: colors.line, padding: 12, gap: 8 }}
    >
      <Body testID="preset-current">{`Tracker preset: ${view.currentLabel}`}</Body>
      <Body testID="preset-state">{view.label}</Body>
      {view.hint ? <Body testID="preset-hint">{view.hint}</Body> : null}
      {error ? <ErrorText>{error}</ErrorText> : null}
      {PRESET_ORDER.map((name) => (
        <Button
          key={name}
          testID={`preset-${name}`}
          kind={name === preset && view.inFlight === null ? 'primary' : 'secondary'}
          label={PRESET_LABEL[name]}
          selected={name === preset}
          busy={busy === name}
          disabled={busy !== null || view.inFlight === name}
          onPress={() => choose(name)}
        />
      ))}
    </View>
  );
}
