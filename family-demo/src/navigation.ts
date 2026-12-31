import type { Link, Session } from './setup';

/** Every screen of the app. Later slices replace the stub files, not this list. */
export type Screen =
  | { name: 'role' }
  | { name: 'mapCheck' }
  | { name: 'parentSetup'; link?: Extract<Link, { kind: 'setup' }> }
  | { name: 'childPairing'; link?: Extract<Link, { kind: 'pair' }> }
  | { name: 'parentHome' }
  | { name: 'addChild' }
  | { name: 'childMap'; childId: string; childName: string }
  | { name: 'history'; childId: string; childName: string }
  | { name: 'childHome' }
  | { name: 'permissions' };

export type Nav = {
  go: (screen: Screen) => void;
  /** Stores (or with null removes) the session and shows its first screen. */
  setSession: (session: Session | null) => Promise<void>;
};

export function initialScreen(session: Session | null): Screen {
  if (!session) return { name: 'role' };
  return session.role === 'parent' ? { name: 'parentHome' } : { name: 'childHome' };
}

/** Where an app link leads, or null when it must be ignored (the app already has a role). */
export function screenForLink(link: Link, session: Session | null): Screen | null {
  if (session) return null;
  return link.kind === 'setup' ? { name: 'parentSetup', link } : { name: 'childPairing', link };
}

/** The screen the back button returns to, or null at a root screen (the system handles it). */
export function backTarget(screen: Screen, _session: Session | null): Screen | null {
  switch (screen.name) {
    case 'parentSetup':
    case 'childPairing':
    case 'mapCheck':
      return { name: 'role' };
    case 'addChild':
    case 'childMap':
      return { name: 'parentHome' };
    case 'history':
      return { name: 'childMap', childId: screen.childId, childName: screen.childName };
    case 'permissions':
      return { name: 'childHome' };
    default:
      return null;
  }
}
