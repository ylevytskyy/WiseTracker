/**
 * The three tracker presets: the five geolocation keys each sends. Equal to the precision modes of
 * example/src/demoConfig.ts (a test locks that). Every preset sends all five keys, because setConfig
 * merges and Balanced has to undo what Precise set.
 */
export const PRESET_NAMES = ['precise', 'balanced', 'powerSaving'] as const;
export type PresetName = (typeof PRESET_NAMES)[number];

export const PRESET_GEOLOCATION: Readonly<
  Record<PresetName, Readonly<Record<string, number | boolean>>>
> = {
  precise: {
    desiredAccuracy: -2,
    distanceFilter: 5,
    disableElasticity: true,
    locationUpdateInterval: 1000,
    fastestLocationUpdateInterval: 1000,
  },
  balanced: {
    desiredAccuracy: 10,
    distanceFilter: 10,
    disableElasticity: false,
    locationUpdateInterval: 1000,
    fastestLocationUpdateInterval: -1,
  },
  powerSaving: {
    desiredAccuracy: 100,
    distanceFilter: 50,
    disableElasticity: false,
    locationUpdateInterval: 1000,
    fastestLocationUpdateInterval: -1,
  },
};

/**
 * The app keys each preset sends next to the geolocation keys: Precise keeps a still iPhone running in the background
 * (preventSuspend, owner decision 2026-12-14); Balanced and Power saving switch it off again, because setConfig merges
 * the app group one level deep and would otherwise leave Precise's true behind.
 *
 * No heartbeatInterval is sent, on purpose. The engine derives it from preventSuspend unless it was set explicitly: on
 * iOS 60 s while preventSuspend is true and off (-1) when it is false; on Android preventSuspend does nothing and the
 * derived heartbeat stays off. An explicit value would also switch on Android's 60 s heartbeat alarm (a still phone
 * would wake and upload every minute), which must not change.
 */
export const PRESET_APP: Readonly<Record<PresetName, Readonly<Record<string, boolean>>>> = {
  precise: { preventSuspend: true },
  balanced: { preventSuspend: false },
  powerSaving: { preventSuspend: false },
};

/** The preset a value names, or undefined (exact match only). */
export function parsePreset(v: unknown): PresetName | undefined {
  return PRESET_NAMES.find((n) => n === v);
}
