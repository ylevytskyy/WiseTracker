import { backTarget, initialScreen, screenForLink } from '../navigation';
import type { Session } from '../setup';

const parent: Session = { role: 'parent', url: 'https://h.example', parentToken: 't', name: 'A' };
const child: Session = {
  role: 'child',
  url: 'https://h.example',
  childToken: 't',
  childId: 'c1',
  parentName: 'A',
};

describe('initialScreen', () => {
  it('asks for a role when there is no session', () => {
    expect(initialScreen(null)).toEqual({ name: 'role' });
  });
  it('opens the parent home for a parent session', () => {
    expect(initialScreen(parent)).toEqual({ name: 'parentHome' });
  });
  it('opens the child home for a child session', () => {
    expect(initialScreen(child)).toEqual({ name: 'childHome' });
  });
});

describe('screenForLink', () => {
  const setup = { kind: 'setup', url: 'https://h.example', token: 'dt' } as const;
  const pair = { kind: 'pair', url: 'https://h.example', code: 'K7M2QX' } as const;
  it('a setup link without a session opens parent setup with the link', () => {
    expect(screenForLink(setup, null)).toEqual({ name: 'parentSetup', link: setup });
  });
  it('a pair link without a session opens child pairing with the link', () => {
    expect(screenForLink(pair, null)).toEqual({ name: 'childPairing', link: pair });
  });
  it('any link is ignored once the app has a role', () => {
    expect(screenForLink(setup, child)).toBeNull();
    expect(screenForLink(pair, parent)).toBeNull();
  });
});

describe('backTarget', () => {
  it.each([
    [{ name: 'parentSetup' }, null, { name: 'role' }],
    [{ name: 'childPairing' }, null, { name: 'role' }],
    [{ name: 'mapCheck' }, null, { name: 'role' }],
    [{ name: 'addChild' }, parent, { name: 'parentHome' }],
    [{ name: 'childMap', childId: 'c1', childName: 'Sam' }, parent, { name: 'parentHome' }],
    [
      { name: 'history', childId: 'c1', childName: 'Sam' },
      parent,
      { name: 'childMap', childId: 'c1', childName: 'Sam' },
    ],
    [{ name: 'permissions' }, child, { name: 'childHome' }],
  ] as const)('from %j goes to %j', (from, session, to) => {
    expect(backTarget(from, session)).toEqual(to);
  });
  it.each([[{ name: 'role' }], [{ name: 'parentHome' }], [{ name: 'childHome' }]] as const)(
    'has no target from the root screen %j (the system handles back)',
    (from) => {
      expect(backTarget(from, null)).toBeNull();
    }
  );
});
