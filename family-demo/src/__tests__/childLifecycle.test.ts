import type { AccessState } from 'wisetracker';

import { ApiError } from '../api';
import type { Engine } from '../childEngine';
import {
  onUploadResult,
  openChild,
  pauseChild,
  resetChild,
  resumeChild,
  type LifecyclePorts,
} from '../childLifecycle';
import { parseFlags, type ChildFlags } from '../childTracking';
import type { Session } from '../setup';

type Child = Extract<Session, { role: 'child' }>;
const session: Child = {
  role: 'child',
  url: 'http://localhost:8791',
  childToken: 'ct',
  childId: 'c1',
  parentName: 'Alex',
};
const ALWAYS: AccessState = { level: 'always', precise: true, notificationsAllowed: true };

type World = {
  flags: ChildFlags;
  log: string[];
  ports: LifecyclePorts;
  fail: Record<string, unknown>;
  access: AccessState;
};

/** All the device boundaries as fakes that write one ordered log. */
function world(initial: Partial<ChildFlags> = {}): World {
  const w: World = {
    flags: { ...parseFlags(null), permissionsAsked: true, ...initial },
    log: [],
    fail: {},
    access: ALWAYS,
    ports: undefined as never,
  };
  const step = async (name: string) => {
    w.log.push(name);
    if (w.fail[name]) throw w.fail[name];
    return {} as never;
  };
  const engine: Engine & {
    stop(): Promise<unknown>;
    reset(config?: object): Promise<unknown>;
  } = {
    ready: async () => {
      await step('ready');
      return { ready: true, enabled: false, http: {} } as never;
    },
    setConfig: () => step('setConfig'),
    start: () => step('start'),
    changePace: () => step('changePace'),
    stop: () => step('stop'),
    reset: () => step('engine.reset'),
  };
  w.ports = {
    session,
    os: 'android',
    engine,
    clearQueue: () => step('clearQueue'),
    flags: {
      load: async () => ({ ...w.flags }),
      save: async (patch) => {
        w.log.push('flags ' + JSON.stringify(patch));
        w.flags = { ...w.flags, ...patch };
      },
      clear: async () => {
        w.log.push('flags.clear');
      },
    },
    server: { pause: () => step('server.pause'), resume: () => step('server.resume') },
    readAccess: async () => {
      w.log.push('readAccess');
      return w.access;
    },
  };
  return w;
}
const unauthorized = new ApiError(401, 'Server answered 401');
const offline = new ApiError(0, 'Could not reach the server');

describe('opening the child screen', () => {
  it('shows Not paired and starts nothing when the phone was unpaired before', async () => {
    const w = world({ unpaired: true });
    expect(await openChild(w.ports)).toEqual({ phase: 'unpaired' });
    expect(w.log).not.toContain('ready');
    expect(w.log).not.toContain('start');
    expect(w.log).not.toContain('readAccess');
  });

  it('goes to Permissions when they were never shown', async () => {
    const w = world({ permissionsAsked: false });
    expect(await openChild(w.ports)).toEqual({ phase: 'permissions' });
    expect(w.log).not.toContain('start');
  });

  it('reads the access state, never asks for it, and does not start when it is not Always', async () => {
    const w = world();
    w.access = { level: 'whileUsing', precise: true };
    expect(await openChild(w.ports)).toMatchObject({ phase: 'blocked' });
    expect(w.log).toContain('readAccess');
    expect(w.log).not.toContain('ready');
  });

  it('starts sharing when access is Always', async () => {
    const w = world();
    expect(await openChild(w.ports)).toEqual({ phase: 'sharing' });
    expect(w.log).toContain('start');
  });

  it('moves to the moving state on the first start only, not on every app open', async () => {
    const w = world();
    await openChild(w.ports);
    await openChild(w.ports);
    await openChild(w.ports);
    expect(w.log.filter((l) => l === 'changePace')).toHaveLength(1);
    expect(w.flags.paceKicked).toBe(true);
  });

  it('stays paused after a restart: stops the engine, starts nothing, and does not call the server when it knows', async () => {
    const w = world({ paused: true });
    expect(await openChild(w.ports)).toMatchObject({ phase: 'paused' });
    expect(w.log).toContain('stop');
    expect(w.log).not.toContain('start');
    expect(w.log).not.toContain('server.pause');
  });

  it('tells the server again when the pause never reached it, and clears the note once it did', async () => {
    const w = world({ paused: true, pendingServerPause: true });
    w.fail['server.pause'] = offline;
    await openChild(w.ports);
    expect(w.flags.pendingServerPause).toBe(true);
    delete w.fail['server.pause'];
    await openChild(w.ports);
    expect(w.log.filter((l) => l === 'server.pause')).toHaveLength(2);
    expect(w.flags.pendingServerPause).toBe(false);
  });

  it('shows Not paired when the retried pause gets a 401', async () => {
    const w = world({ paused: true, pendingServerPause: true });
    w.fail['server.pause'] = unauthorized;
    expect(await openChild(w.ports)).toEqual({ phase: 'unpaired' });
    expect(w.flags.unpaired).toBe(true);
  });
});

describe('pausing', () => {
  it('saves the paused flag first, then stops tracking, then tells the server', async () => {
    const w = world();
    await pauseChild(w.ports);
    const first = w.log.findIndex((l) => l.startsWith('flags') && l.includes('"paused":true'));
    expect(first).toBe(0);
    expect(w.log.indexOf('stop')).toBeGreaterThan(first);
    expect(w.log.indexOf('server.pause')).toBeGreaterThan(w.log.indexOf('stop'));
    expect(w.flags).toMatchObject({ paused: true, pendingServerPause: false });
  });

  it('keeps the pause for retry when the server cannot be told', async () => {
    const w = world();
    w.fail['server.pause'] = offline;
    expect(await pauseChild(w.ports)).toEqual({ unpaired: false, serverKnows: false });
    expect(w.flags).toMatchObject({ paused: true, pendingServerPause: true });
  });

  it('leaves the child paused here, with a retry note, when stopping fails', async () => {
    const w = world();
    w.fail.stop = new Error('native');
    await expect(pauseChild(w.ports)).rejects.toThrow('native');
    expect(w.flags).toMatchObject({ paused: true, pendingServerPause: true });
    expect(w.log).not.toContain('server.pause');
  });

  it('records Not paired on a 401', async () => {
    const w = world();
    w.fail['server.pause'] = unauthorized;
    expect(await pauseChild(w.ports)).toEqual({ unpaired: true, serverKnows: false });
    expect(w.flags.unpaired).toBe(true);
  });
});

describe('resuming', () => {
  it('checks access first and neither tells the server nor starts when it is not Always', async () => {
    const w = world({ paused: true });
    w.access = { level: 'none', precise: false };
    expect(await resumeChild(w.ports)).toMatchObject({ ok: false, reason: 'access' });
    expect(w.log).not.toContain('server.resume');
    expect(w.log).not.toContain('start');
    expect(w.flags.paused).toBe(true);
  });

  it('starts the engine first, then clears the pause, then tells the server', async () => {
    const w = world({ paused: true, paceKicked: true });
    expect(await resumeChild(w.ports)).toEqual({ ok: true });
    expect(w.flags).toMatchObject({ paused: false, pendingServerPause: false, paceKicked: true });
    expect(w.log).toContain('changePace');
    const at = (s: string) => w.log.findIndex((l) => l.startsWith(s));
    expect(at('readAccess')).toBeLessThan(at('start'));
    expect(at('start')).toBeLessThan(at('flags {"paused":false'));
    expect(at('flags {"paused":false')).toBeLessThan(at('server.resume'));
  });

  it('stays paused and shows the error when the engine cannot start', async () => {
    const w = world({ paused: true });
    w.fail.start = new Error('native');
    expect(await resumeChild(w.ports)).toMatchObject({ ok: false, reason: 'start' });
    expect(w.flags.paused).toBe(true);
    expect(w.log).not.toContain('server.resume');
    expect(w.log.some((l) => l.startsWith('flags {"paused":false'))).toBe(false);
  });

  it('goes back to paused, engine stopped, when the server cannot be reached', async () => {
    const w = world({ paused: true });
    w.fail['server.resume'] = offline;
    expect(await resumeChild(w.ports)).toMatchObject({ ok: false, reason: 'server' });
    expect(w.flags.paused).toBe(true);
    expect(w.log.lastIndexOf('stop')).toBeGreaterThan(w.log.indexOf('server.resume'));
  });

  it('keeps the note that the server was not told of the pause when resume also fails', async () => {
    const w = world({ paused: true, pendingServerPause: true });
    w.fail['server.resume'] = offline;
    expect(await resumeChild(w.ports)).toMatchObject({ ok: false, reason: 'server' });
    expect(w.flags).toMatchObject({ paused: true, pendingServerPause: true });
    delete w.fail['server.resume'];
    await openChild(w.ports);
    expect(w.log.filter((l) => l === 'server.pause')).toHaveLength(1);
    expect(w.flags.pendingServerPause).toBe(false);
  });

  it('leaves a retry note before the server is called, and clears it once the server answered', async () => {
    const w = world({ paused: true });
    let atCall: ChildFlags | null = null;
    const original = w.ports.server.resume;
    w.ports.server.resume = () => {
      atCall = { ...w.flags };
      return original();
    };
    expect(await resumeChild(w.ports)).toEqual({ ok: true });
    expect(atCall).toMatchObject({ paused: false, pendingServerPause: true });
    expect(w.flags).toMatchObject({ paused: false, pendingServerPause: false });
  });

  it('tells the server again on open when the app died between the local resume and the server call', async () => {
    const w = world({ paused: false, pendingServerPause: true, paceKicked: true });
    expect(await openChild(w.ports)).toEqual({ phase: 'sharing' });
    expect(w.log).toContain('server.resume');
    expect(w.log).not.toContain('server.pause');
    expect(w.flags.pendingServerPause).toBe(false);
  });

  it('keeps that note when the repeated resume fails, and shows Not paired on a 401', async () => {
    const w = world({ paused: false, pendingServerPause: true });
    w.fail['server.resume'] = offline;
    expect(await openChild(w.ports)).toEqual({ phase: 'sharing' });
    expect(w.flags.pendingServerPause).toBe(true);
    w.fail['server.resume'] = unauthorized;
    expect(await openChild(w.ports)).toEqual({ phase: 'unpaired' });
    expect(w.flags.unpaired).toBe(true);
  });

  it('stops the engine when a step after start fails, so phone, flag and server agree', async () => {
    const w = world({ paused: true });
    w.fail.changePace = new Error('native');
    expect(await resumeChild(w.ports)).toMatchObject({ ok: false, reason: 'start' });
    expect(w.log.lastIndexOf('stop')).toBeGreaterThan(w.log.indexOf('changePace'));
    expect(w.flags.paused).toBe(true);
    expect(w.log).not.toContain('server.resume');
  });

  it('records Not paired and stops the engine on a 401', async () => {
    const w = world({ paused: true });
    w.fail['server.resume'] = unauthorized;
    expect(await resumeChild(w.ports)).toMatchObject({ ok: false, reason: 'unpaired' });
    expect(w.flags.unpaired).toBe(true);
    expect(w.log.lastIndexOf('stop')).toBeGreaterThan(w.log.indexOf('server.resume'));
  });
});

describe('an upload result', () => {
  it('stores Not paired and stops tracking on a 401, from any screen', async () => {
    const w = world();
    expect(await onUploadResult(w.ports, { success: false, status: 401 })).toBe('unpaired');
    expect(w.flags.unpaired).toBe(true);
    expect(w.log).toContain('stop');
  });
  it.each([200, 500, 0])('ignores status %s', async (status) => {
    const w = world();
    expect(await onUploadResult(w.ports, { success: status === 200, status })).toBeNull();
    expect(w.flags.unpaired).toBe(false);
    expect(w.log).toEqual([]);
  });
});

describe('resetting the app', () => {
  it('stops, empties the upload queue, resets the engine, then forgets the flags', async () => {
    const w = world();
    await resetChild(w.ports);
    expect(w.log).toEqual(['stop', 'clearQueue', 'engine.reset', 'flags.clear']);
  });

  it.each(['stop', 'clearQueue', 'engine.reset'])(
    'reports a failure of %s and keeps the pairing',
    async (step) => {
      const w = world();
      w.fail[step] = new Error('native');
      await expect(resetChild(w.ports)).rejects.toMatchObject({ name: 'ResetError', step });
      expect(w.log).not.toContain('flags.clear');
    }
  );
});
