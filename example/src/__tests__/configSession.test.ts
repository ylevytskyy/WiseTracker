import { createConfigSession } from '../configSession';

const deferred = () => {
  let resolve!: () => void;
  const promise = new Promise<void>((r) => (resolve = r));
  return { promise, resolve };
};

describe('createConfigSession', () => {
  it('calls ready once for two Start presses before the first ready finishes', async () => {
    const gate = deferred();
    const api = { ready: jest.fn(() => gate.promise), setConfig: jest.fn(async () => {}) };
    const session = createConfigSession(api);
    const a = session.apply({ n: 1 });
    const b = session.apply({ n: 2 });
    gate.resolve();
    await Promise.all([a, b]);
    expect(api.ready).toHaveBeenCalledTimes(1);
    expect(api.setConfig).toHaveBeenCalledTimes(1);
    expect(api.setConfig).toHaveBeenCalledWith({ n: 2 });
  });

  it('uses setConfig when the runtime was already readied', async () => {
    const api = { ready: jest.fn(async () => {}), setConfig: jest.fn(async () => {}) };
    const session = createConfigSession(api);
    session.markReadied();
    await session.apply({ n: 1 });
    expect(api.ready).not.toHaveBeenCalled();
    expect(api.setConfig).toHaveBeenCalledWith({ n: 1 });
  });

  it('retries ready after a failed ready', async () => {
    const api = {
      ready: jest.fn().mockRejectedValueOnce(new Error('x')).mockResolvedValue(undefined),
      setConfig: jest.fn(async () => {}),
    };
    const session = createConfigSession(api);
    await expect(session.apply({ n: 1 })).rejects.toThrow('x');
    await session.apply({ n: 2 });
    expect(api.ready).toHaveBeenCalledTimes(2);
  });
});
