import type { PresetChange } from '../api';
import { presetView } from '../presetView';

const MIN = 60 * 1000;
const at = (h: number, m: number) => new Date(2026, 11, 10, h, m, 0).getTime();
const change = (over: Partial<PresetChange>): PresetChange => ({
  preset: 'precise',
  state: 'pending',
  queuedAt: at(10, 0),
  deliveredAt: null,
  appliedAt: null,
  ...over,
});

describe('delivered age with a skewed server clock', () => {
  it('counts from when this phone saw Delivered, not from the server stamp', () => {
    const c = change({ state: 'delivered', deliveredAt: at(10, 0) - 10 * MIN });
    const fresh = presetView({
      current: 'balanced',
      change: c,
      childName: 'Mia',
      now: at(10, 1),
      deliveredSeenAt: at(10, 0),
    });
    expect(fresh.hint).toBe('Sent to Mia, waiting for it to take effect');
    const old = presetView({
      current: 'balanced',
      change: c,
      childName: 'Mia',
      now: at(10, 0) + 3 * MIN,
      deliveredSeenAt: at(10, 0),
    });
    expect(old.hint).toBe("Waiting for Mia's next upload");
  });
});

describe('what the preset picker says', () => {
  it.each([
    {
      name: 'no change was ever requested',
      current: 'balanced' as const,
      change: null,
      now: at(10, 5),
      currentLabel: 'Balanced',
      label: 'No change requested',
      hint: null,
      inFlight: null,
    },
    {
      name: 'a change is queued and waits for the next upload',
      current: 'balanced' as const,
      change: change({}),
      now: at(10, 1),
      currentLabel: 'Balanced',
      label: 'Pending: Precise',
      hint: "Will be sent with Mia's next upload",
      inFlight: 'precise',
    },
    {
      name: 'a change was delivered a minute ago',
      current: 'balanced' as const,
      change: change({ state: 'delivered', deliveredAt: at(10, 1) }),
      now: at(10, 2),
      currentLabel: 'Balanced',
      label: 'Delivered: Precise',
      hint: 'Sent to Mia, waiting for it to take effect',
      inFlight: 'precise',
    },
    {
      name: 'a change was delivered exactly 2 minutes ago',
      current: 'balanced' as const,
      change: change({ state: 'delivered', deliveredAt: at(10, 1) }),
      now: at(10, 1) + 2 * MIN,
      currentLabel: 'Balanced',
      label: 'Delivered: Precise',
      hint: 'Sent to Mia, waiting for it to take effect',
      inFlight: 'precise',
    },
    {
      name: 'a change was delivered over 2 minutes ago',
      current: 'balanced' as const,
      change: change({ state: 'delivered', deliveredAt: at(10, 1) }),
      now: at(10, 1) + 2 * MIN + 1000,
      currentLabel: 'Balanced',
      label: 'Delivered: Precise',
      hint: "Waiting for Mia's next upload",
      inFlight: 'precise',
    },
    {
      name: 'a change was applied',
      current: 'precise' as const,
      change: change({ state: 'applied', deliveredAt: at(10, 1), appliedAt: at(14, 5) }),
      now: at(15, 0),
      currentLabel: 'Precise',
      label: 'Applied at 14:05: Precise',
      hint: null,
      inFlight: null,
    },
    {
      name: 'power saving is current after an applied change',
      current: 'powerSaving' as const,
      change: change({
        preset: 'powerSaving',
        state: 'applied',
        deliveredAt: at(9, 1),
        appliedAt: at(9, 2),
      }),
      now: at(9, 30),
      currentLabel: 'Power saving',
      label: 'Applied at 09:02: Power saving',
      hint: null,
      inFlight: null,
    },
  ])('$name', ({ current, change: c, now, currentLabel, label, hint, inFlight }) => {
    expect(presetView({ current, change: c, childName: 'Mia', now })).toEqual({
      currentLabel,
      label,
      hint,
      inFlight,
    });
  });
});
