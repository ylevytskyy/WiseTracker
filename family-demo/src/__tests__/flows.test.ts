import {
  confirmChildPairing,
  confirmParentSetup,
  reviewChildPairing,
  reviewParentSetup,
} from '../flows';

const DEMO_TOKEN = 'demo-token-from-the-setup-link';

describe('parent setup flow', () => {
  it('only reviews the input before the person confirms the host: no network is reachable from it', () => {
    const review = reviewParentSetup(
      { url: 'https://demo.example.com/', token: DEMO_TOKEN, name: ' Alex ' },
      false
    );
    expect(review).toEqual({
      ok: true,
      confirm: { url: 'https://demo.example.com', name: 'Alex' },
    });
  });

  it.each([
    [{ url: 'http://evil.example', token: 't', name: 'A' }, /https/i],
    [{ url: 'https://h.example', token: ' ', name: 'A' }, /token/i],
    [{ url: 'https://h.example', token: 't', name: '' }, /name/i],
    [{ url: 'https://h.example', token: 't', name: 'x'.repeat(51) }, /name/i],
  ])('refuses %j without any confirm step', (input, message) => {
    const review = reviewParentSetup(input, false);
    expect(review.ok).toBe(false);
    expect(review.ok === false && review.error).toMatch(message);
  });

  it('creates the parent only after confirm, at the confirmed host, and never stores the demo token', async () => {
    const calls: unknown[][] = [];
    const api = {
      createParent: async (...args: unknown[]) => {
        calls.push(args);
        return { parentId: 'p1', parentToken: 'parent-secret' };
      },
    };
    const review = reviewParentSetup(
      { url: 'https://h.example', token: DEMO_TOKEN, name: 'Alex' },
      false
    );
    expect(calls).toHaveLength(0);
    if (!review.ok) throw new Error('review failed');
    const session = await confirmParentSetup(api, review.confirm, DEMO_TOKEN);
    expect(calls).toEqual([['https://h.example', DEMO_TOKEN, 'Alex']]);
    expect(session).toEqual({
      role: 'parent',
      url: 'https://h.example',
      parentToken: 'parent-secret',
      name: 'Alex',
    });
    expect(JSON.stringify(session)).not.toContain(DEMO_TOKEN);
  });

  it('passes a server failure on and creates no session', async () => {
    const api = {
      createParent: async () => {
        throw new Error('boom');
      },
    };
    await expect(
      confirmParentSetup(api, { url: 'https://h.example', name: 'A' }, DEMO_TOKEN)
    ).rejects.toThrow('boom');
  });
});

describe('child pairing flow', () => {
  it('reviews with the code normalized and the host cleaned, calling nothing', () => {
    expect(
      reviewChildPairing({ url: 'https://h.example/', code: 'k7m2ql', name: ' Sam ' }, false)
    ).toEqual({
      ok: true,
      confirm: { url: 'https://h.example', code: 'K7M2Q1', name: 'Sam' },
    });
  });

  it.each([
    [{ url: 'ftp://h', code: 'K7M2QX', name: 'S' }, /https/i],
    [{ url: 'https://h.example', code: 'xx', name: 'S' }, /code/i],
    [{ url: 'https://h.example', code: 'K7M2QX', name: '  ' }, /name/i],
  ])('refuses %j', (input, message) => {
    const review = reviewChildPairing(input, false);
    expect(review.ok === false && review.error).toMatch(message);
  });

  it('claims only after confirm, at the confirmed host, and builds the session from the answer', async () => {
    const calls: unknown[][] = [];
    const api = {
      claimPairing: async (...args: unknown[]) => {
        calls.push(args);
        return { childId: 'c1', childToken: 'child-secret', parentName: 'Alex' };
      },
    };
    const review = reviewChildPairing(
      { url: 'https://h.example', code: 'K7M2QX', name: 'Sam' },
      false
    );
    expect(calls).toHaveLength(0);
    if (!review.ok) throw new Error('review failed');
    const session = await confirmChildPairing(api, review.confirm);
    expect(calls).toEqual([['https://h.example', 'K7M2QX', 'Sam']]);
    expect(session).toEqual({
      role: 'child',
      url: 'https://h.example',
      childToken: 'child-secret',
      childId: 'c1',
      parentName: 'Alex',
    });
    expect(JSON.stringify(session)).not.toContain('K7M2QX');
  });
});
