import { File, Paths } from 'expo-file-system';
import * as SecureStore from 'expo-secure-store';

export type Link =
  { kind: 'setup'; url: string; token: string } | { kind: 'pair'; url: string; code: string };

export type Session =
  | { role: 'parent'; url: string; parentToken: string; name: string }
  | { role: 'child'; url: string; childToken: string; childId: string; parentName: string };

const SCHEME_LINK = /^wisetracker-family:\/\/(setup|pair)\?(.*)$/is;
const SERVER_URL = /^(https?):\/\/([a-z0-9.-]+|\[[0-9a-f:]+\])(?::(\d{1,5}))?\/?$/i;
const CROCKFORD = '0123456789ABCDEFGHJKMNPQRSTVWXYZ';
const CODE_LENGTH = 6;

function isPrivateHost(host: string): boolean {
  if (host === 'localhost') return true;
  const m = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(host);
  if (!m) return false;
  const octets = m.slice(1);
  // "010" would be read as octal or decimal depending on the parser, so only canonical numbers pass.
  if (octets.some((o) => o !== String(Number(o)))) return false;
  const [a, b, c, d] = octets.map(Number);
  if ([a, b, c, d].some((n) => n > 255)) return false;
  return a === 127 || a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

/**
 * A server address as origin only (scheme, host, optional port), or null. https to any host; http only in
 * Debug builds and only to localhost, 127.x, 10.x (includes the emulator's 10.0.2.2), 172.16-31.x or 192.168.x.
 */
export function parseServerUrl(raw: string, dev: boolean = __DEV__): string | null {
  const m = SERVER_URL.exec(raw.trim());
  if (!m) return null;
  const scheme = m[1].toLowerCase();
  const host = m[2].toLowerCase();
  const port = m[3];
  if (port !== undefined && Number(port) > 65535) return null;
  if (scheme === 'http' && !(dev && isPrivateHost(host))) return null;
  return `${scheme}://${host}${port ? `:${port}` : ''}`;
}

/**
 * The server built into the app at build time (EXPO_PUBLIC_WT_SERVER_URL and EXPO_PUBLIC_WT_DEMO_TOKEN), so parent
 * setup asks only for a name; null when either is missing or the address is not allowed. Both are read as static
 * process.env.EXPO_PUBLIC_ references so Expo inlines them into the bundle; the token never goes into git.
 */
export function builtInServer(dev: boolean = __DEV__): { url: string; token: string } | null {
  const url = parseServerUrl(process.env.EXPO_PUBLIC_WT_SERVER_URL ?? '', dev);
  const token = process.env.EXPO_PUBLIC_WT_DEMO_TOKEN?.trim() ?? '';
  return url && token ? { url, token } : null;
}

/** The address as shown to a person for confirmation: host and port, no scheme. */
export const hostOf = (url: string): string => url.replace(/^https?:\/\//i, '');

/** Upper case, Crockford look-alikes folded (O to 0, I and L to 1); null if not a pairing code. */
export function normalizeCode(raw: string): string | null {
  const code = raw.trim().toUpperCase().replace(/O/g, '0').replace(/[IL]/g, '1');
  const valid = code.length === CODE_LENGTH && [...code].every((ch) => CROCKFORD.includes(ch));
  return valid ? code : null;
}

function parseQuery(query: string): Map<string, string> | null {
  const out = new Map<string, string>();
  for (const part of query.split('&')) {
    if (!part) continue;
    const eq = part.indexOf('=');
    const rawKey = eq < 0 ? part : part.slice(0, eq);
    const rawValue = eq < 0 ? '' : part.slice(eq + 1);
    try {
      const key = decodeURIComponent(rawKey);
      if (out.has(key)) return null;
      out.set(key, decodeURIComponent(rawValue));
    } catch {
      return null;
    }
  }
  return out;
}

/** The Expo development client's own link (Debug builds); the app ignores it instead of calling it invalid. */
export const isDevClientLink = (input: string): boolean =>
  /^[a-z][a-z0-9+.-]*:\/\/expo-development-client(?:[/?#]|$)/i.test(input.trim());

/** Parses a wisetracker-family:// setup or pair link; null unless every part is valid. */
export function parseLink(input: string, options: { dev?: boolean } = {}): Link | null {
  const m = SCHEME_LINK.exec(input.trim());
  if (!m) return null;
  const params = parseQuery(m[2]);
  if (!params) return null;
  const url = parseServerUrl(params.get('url') ?? '', options.dev ?? __DEV__);
  if (!url) return null;
  if (m[1].toLowerCase() === 'setup') {
    const token = params.get('token') ?? '';
    return /^\S{1,256}$/.test(token) ? { kind: 'setup', url, token } : null;
  }
  const code = normalizeCode(params.get('code') ?? '');
  return code ? { kind: 'pair', url, code } : null;
}

const SESSION_KEY = 'wisetracker-family-session';
const STORE_OPTIONS = { keychainAccessible: SecureStore.AFTER_FIRST_UNLOCK_THIS_DEVICE_ONLY };

const isString = (v: unknown): v is string => typeof v === 'string' && v.length > 0;

function toSession(value: unknown): Session | null {
  if (typeof value !== 'object' || value === null) return null;
  const s = value as Record<string, unknown>;
  if (s.role === 'parent' && isString(s.url) && isString(s.parentToken) && isString(s.name)) {
    return { role: 'parent', url: s.url, parentToken: s.parentToken, name: s.name };
  }
  if (
    s.role === 'child' &&
    isString(s.url) &&
    isString(s.childToken) &&
    isString(s.childId) &&
    isString(s.parentName)
  ) {
    return {
      role: 'child',
      url: s.url,
      childToken: s.childToken,
      childId: s.childId,
      parentName: s.parentName,
    };
  }
  return null;
}

/**
 * The stored session, or null. A marker file in the document directory proves the app has run since it was
 * installed: iOS keychain items can outlive an uninstall (unverified), so when the marker is missing the
 * secure storage is cleared first and a reinstall always means pairing again.
 */
export async function loadSession(): Promise<Session | null> {
  const marker = new File(Paths.document, 'wisetracker-family-first-run');
  if (!marker.exists) {
    await SecureStore.deleteItemAsync(SESSION_KEY, STORE_OPTIONS);
    marker.create({ overwrite: true });
    return null;
  }
  const raw = await SecureStore.getItemAsync(SESSION_KEY, STORE_OPTIONS);
  if (!raw) return null;
  try {
    return toSession(JSON.parse(raw));
  } catch {
    return null;
  }
}

export async function saveSession(session: Session): Promise<void> {
  await SecureStore.setItemAsync(SESSION_KEY, JSON.stringify(session), STORE_OPTIONS);
}

export async function resetSession(): Promise<void> {
  await SecureStore.deleteItemAsync(SESSION_KEY, STORE_OPTIONS);
}
