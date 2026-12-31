import { loadSession, resetSession, saveSession, type Session } from '../setup';

// In-memory stand-ins for the two device boundaries: secure storage and the document directory.
const mockSecure = new Map<string, string>();
const mockFiles = new Set<string>();

jest.mock('expo-secure-store', () => ({
  getItemAsync: async (key: string) => mockSecure.get(key) ?? null,
  setItemAsync: async (key: string, value: string) => {
    mockSecure.set(key, value);
  },
  deleteItemAsync: async (key: string) => {
    mockSecure.delete(key);
  },
}));

jest.mock('expo-file-system', () => ({
  Paths: { document: { uri: 'file:///documents/' } },
  File: class {
    uri: string;
    constructor(dir: { uri: string }, name: string) {
      this.uri = dir.uri + name;
    }
    get exists() {
      return mockFiles.has(this.uri);
    }
    create() {
      mockFiles.add(this.uri);
    }
    write() {
      mockFiles.add(this.uri);
    }
  },
}));

const parent: Session = {
  role: 'parent',
  url: 'https://demo.example.com',
  parentToken: 'parent-token-1',
  name: 'Alex',
};
const child: Session = {
  role: 'child',
  url: 'https://demo.example.com',
  childToken: 'child-token-1',
  childId: 'c1',
  parentName: 'Alex',
};

beforeEach(() => {
  mockSecure.clear();
  mockFiles.clear();
});

describe('session storage', () => {
  it('returns null on a fresh install', async () => {
    expect(await loadSession()).toBeNull();
  });

  it('gives back a saved parent session once the app has run before', async () => {
    await loadSession(); // first launch writes the marker
    await saveSession(parent);
    expect(await loadSession()).toEqual(parent);
  });

  it('gives back a saved child session once the app has run before', async () => {
    await loadSession();
    await saveSession(child);
    expect(await loadSession()).toEqual(child);
  });

  it('clears a stored session when the first-run marker is missing', async () => {
    // Simulates a reinstall: the keychain item survived, the app's document directory did not.
    mockSecure.set('wisetracker-family-session', JSON.stringify(parent));
    expect(await loadSession()).toBeNull();
    expect(mockSecure.size).toBe(0);
  });

  it('writes the marker so the next launch keeps the session', async () => {
    mockSecure.set('wisetracker-family-session', JSON.stringify(parent));
    await loadSession(); // clears, writes marker
    await saveSession(child);
    expect(await loadSession()).toEqual(child);
  });

  it('resetSession removes the session but keeps the marker', async () => {
    await loadSession();
    await saveSession(parent);
    await resetSession();
    expect(await loadSession()).toBeNull();
    await saveSession(child);
    expect(await loadSession()).toEqual(child);
  });

  it('treats an unreadable stored session as no session', async () => {
    await loadSession();
    mockSecure.set('wisetracker-family-session', '{not json');
    expect(await loadSession()).toBeNull();
  });

  it('treats a stored session of the wrong shape as no session', async () => {
    await loadSession();
    mockSecure.set('wisetracker-family-session', JSON.stringify({ role: 'parent', url: 5 }));
    expect(await loadSession()).toBeNull();
  });
});
