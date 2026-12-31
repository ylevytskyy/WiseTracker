import * as SecureStore from 'expo-secure-store';

import { parseFlags, type ChildFlags } from './childTracking';

const OPTIONS = { keychainAccessible: SecureStore.AFTER_FIRST_UNLOCK_THIS_DEVICE_ONLY };
// One key per child id: a new pairing starts with both flags off, even if an old keychain item survived.
const keyOf = (childId: string) => `wisetracker-family-child-flags-${childId}`;

/** The child's flags: whether sharing is paused, and whether the permissions screen was shown. */
export async function loadFlags(childId: string): Promise<ChildFlags> {
  try {
    return parseFlags(await SecureStore.getItemAsync(keyOf(childId), OPTIONS));
  } catch {
    return parseFlags(null);
  }
}

export async function saveFlags(childId: string, flags: ChildFlags): Promise<void> {
  await SecureStore.setItemAsync(keyOf(childId), JSON.stringify(flags), OPTIONS);
}

/** The flags of one child as the life cycle's flag port: a patch changes only the keys it names. */
export function flagStore(childId: string) {
  return {
    load: () => loadFlags(childId),
    save: async (patch: Partial<ChildFlags>) =>
      saveFlags(childId, { ...(await loadFlags(childId)), ...patch }),
    clear: () => clearFlags(childId),
  };
}

export async function clearFlags(childId: string): Promise<void> {
  await SecureStore.deleteItemAsync(keyOf(childId), OPTIONS).catch(() => {});
}
