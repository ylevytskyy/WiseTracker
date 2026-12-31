import { normalizeCode, parseServerUrl, type Session } from './setup';

const validName = (name: string) => name.trim().length >= 1 && name.trim().length <= 50;
const BAD_URL = 'Enter an https address (http only to this computer in debug builds).';
const BAD_NAME = 'Enter your name (1 to 50 characters).';

export type ParentInput = { url: string; token: string; name: string };
export type ParentConfirm = { url: string; name: string };
export type ChildInput = { url: string; code: string; name: string };
export type ChildConfirm = { url: string; code: string; name: string };
export type Review<C> = { ok: true; confirm: C } | { ok: false; error: string };

/**
 * First step of parent setup: checks the typed or scanned input and returns what the person must confirm (the
 * host). It has no access to the network; nothing is sent before the confirm step.
 */
export function reviewParentSetup(input: ParentInput, dev?: boolean): Review<ParentConfirm> {
  const url = parseServerUrl(input.url, dev);
  if (!url) return { ok: false, error: BAD_URL };
  if (!input.token.trim()) return { ok: false, error: 'Enter the server token.' };
  if (!validName(input.name)) return { ok: false, error: BAD_NAME };
  return { ok: true, confirm: { url, name: input.name.trim() } };
}

/**
 * Second step, after the person confirmed the host: creates the parent on the confirmed host. The demo token only
 * travels in this one request; the session holds the parent token the server answers with.
 */
export async function confirmParentSetup(
  api: {
    createParent: (
      url: string,
      demoToken: string,
      name: string
    ) => Promise<{ parentId: string; parentToken: string }>;
  },
  confirm: ParentConfirm,
  demoToken: string
): Promise<Extract<Session, { role: 'parent' }>> {
  const { parentToken } = await api.createParent(confirm.url, demoToken.trim(), confirm.name);
  return { role: 'parent', url: confirm.url, parentToken, name: confirm.name };
}

/** First step of child pairing: input checked, code normalized, nothing sent. */
export function reviewChildPairing(input: ChildInput, dev?: boolean): Review<ChildConfirm> {
  const url = parseServerUrl(input.url, dev);
  if (!url) return { ok: false, error: BAD_URL };
  const code = normalizeCode(input.code);
  if (!code) return { ok: false, error: 'The pairing code has 6 letters and digits.' };
  if (!validName(input.name)) return { ok: false, error: BAD_NAME };
  return { ok: true, confirm: { url, code, name: input.name.trim() } };
}

/** Second step, after the host was confirmed: claims the code on the confirmed host. */
export async function confirmChildPairing(
  api: {
    claimPairing: (
      url: string,
      code: string,
      name: string
    ) => Promise<{ childId: string; childToken: string; parentName: string }>;
  },
  confirm: ChildConfirm
): Promise<Extract<Session, { role: 'child' }>> {
  const claimed = await api.claimPairing(confirm.url, confirm.code, confirm.name);
  return {
    role: 'child',
    url: confirm.url,
    childToken: claimed.childToken,
    childId: claimed.childId,
    parentName: claimed.parentName,
  };
}
