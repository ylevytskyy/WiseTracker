import type { PresetChange, PresetName } from './api';

export const PRESET_ORDER: readonly PresetName[] = ['precise', 'balanced', 'powerSaving'];

export const PRESET_LABEL: Record<PresetName, string> = {
  precise: 'Precise',
  balanced: 'Balanced',
  powerSaving: 'Power saving',
};

/** A Delivered change that stays unconfirmed longer than this probably waits for a child that is standing still. */
const SLOW_DELIVERY_MS = 2 * 60 * 1000;

export type PresetView = {
  currentLabel: string;
  label: string;
  hint: string | null;
  /** The preset of a change that is not Applied yet (its button stays disabled), else null. */
  inFlight: PresetName | null;
};

const two = (n: number) => String(n).padStart(2, '0');
const clock = (ms: number) => {
  const d = new Date(ms);
  return `${two(d.getHours())}:${two(d.getMinutes())}`;
};

/** The words the picker shows for the current preset and the latest preset change at `now` (local ms). */
export function presetView(input: {
  current: PresetName;
  change: PresetChange | null;
  childName: string;
  now: number;
  /** Local ms when this phone saw the change become Delivered; used instead of the server's clock when known. */
  deliveredSeenAt?: number | null;
}): PresetView {
  const { current, change, childName, now, deliveredSeenAt } = input;
  const currentLabel = PRESET_LABEL[current];
  if (!change) return { currentLabel, label: 'No change requested', hint: null, inFlight: null };
  const name = PRESET_LABEL[change.preset];
  switch (change.state) {
    case 'pending':
      return {
        currentLabel,
        label: `Pending: ${name}`,
        hint: `Will be sent with ${childName}'s next upload`,
        inFlight: change.preset,
      };
    case 'delivered': {
      const since = deliveredSeenAt ?? change.deliveredAt;
      const slow = since !== null && now - since > SLOW_DELIVERY_MS;
      return {
        currentLabel,
        label: `Delivered: ${name}`,
        hint: slow
          ? `Waiting for ${childName}'s next upload`
          : `Sent to ${childName}, waiting for it to take effect`,
        inFlight: change.preset,
      };
    }
    case 'applied':
      return {
        currentLabel,
        label: `Applied${change.appliedAt === null ? '' : ` at ${clock(change.appliedAt)}`}: ${name}`,
        hint: null,
        inFlight: null,
      };
  }
}
