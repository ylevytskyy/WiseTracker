import {
  describeMotion,
  locationButtonLabel,
  motionAsked,
  readAccess,
  readAndroidAccess,
} from '../access';

const FINE = 'android.permission.ACCESS_FINE_LOCATION';
const COARSE = 'android.permission.ACCESS_COARSE_LOCATION';
const BACKGROUND = 'android.permission.ACCESS_BACKGROUND_LOCATION';
const NOTIFICATIONS = 'android.permission.POST_NOTIFICATIONS';

const granted = (...list: string[]) => {
  const asked: string[] = [];
  const check = async (p: string) => {
    asked.push(p);
    return list.includes(p);
  };
  return { check, asked };
};

describe('reading Android access without asking', () => {
  it.each([
    ['always and precise', [FINE, COARSE, BACKGROUND], 'always', true],
    ['while using, precise', [FINE, COARSE], 'whileUsing', true],
    ['approximate only', [COARSE], 'approximate', false],
    ['nothing', [], 'none', false],
    ['background without foreground', [BACKGROUND], 'none', false],
  ])('%s', async (_name, list, level, precise) => {
    const { check } = granted(...(list as string[]));
    expect(await readAndroidAccess(check, 34)).toMatchObject({ level, precise });
  });

  it('reports refused notifications on Android 13 and later', async () => {
    const off = granted(FINE, BACKGROUND);
    expect((await readAndroidAccess(off.check, 34)).notificationsAllowed).toBe(false);
    const on = granted(FINE, BACKGROUND, NOTIFICATIONS);
    expect((await readAndroidAccess(on.check, 34)).notificationsAllowed).toBe(true);
  });

  it('does not ask about notifications before Android 13, where they need no permission', async () => {
    const { check, asked } = granted(FINE, BACKGROUND);
    expect((await readAndroidAccess(check, 31)).notificationsAllowed).toBe(true);
    expect(asked).not.toContain(NOTIFICATIONS);
  });
});

describe('reading access on open', () => {
  it('on iOS asks only for While using, which prompts nothing once the user has answered', async () => {
    const requested: string[] = [];
    const state = await readAccess({
      os: 'ios',
      sdk: 0,
      check: async () => false,
      requestAccess: async (level) => {
        requested.push(level);
        return { level: 'always', precise: true };
      },
    });
    expect(requested).toEqual(['whileUsing']);
    expect(state.level).toBe('always');
  });

  it('on Android uses only the permission checks, never a request', async () => {
    const { check } = granted(FINE, COARSE, BACKGROUND, NOTIFICATIONS);
    const state = await readAccess({
      os: 'android',
      sdk: 34,
      check,
      requestAccess: async () => {
        throw new Error('must not prompt');
      },
    });
    expect(state.level).toBe('always');
  });
});

describe('motion permission (optional)', () => {
  it('is asked only on Android 10 and later', () => {
    expect(motionAsked('android', 29)).toBe(true);
    expect(motionAsked('android', 28)).toBe(false);
    expect(motionAsked('ios', 0)).toBe(false);
  });
  it.each([
    ['granted', true, null],
    ['denied', false, /still works/i],
    ['never_ask_again', false, /settings/i],
  ])('explains %s', (result, ok, note) => {
    const d = describeMotion(result);
    expect(d.granted).toBe(ok);
    if (note) expect(d.note).toMatch(note);
    else expect(d.note).toBeNull();
  });
  it('treats an unknown answer as a refusal', () => {
    expect(describeMotion('whatever').granted).toBe(false);
  });
});

describe('location button on the permissions screen', () => {
  const base = { notificationsAllowed: true } as const;

  it('offers "Allow location" before anything was asked', () => {
    expect(locationButtonLabel(null)).toBe('Allow location');
  });

  it('offers "Try again" while location is not allowed all the time', () => {
    expect(locationButtonLabel({ ...base, level: 'whileUsing' } as never)).toBe('Try again');
  });

  it('is hidden once location is allowed all the time', () => {
    expect(locationButtonLabel({ ...base, level: 'always' } as never)).toBeNull();
  });
});
