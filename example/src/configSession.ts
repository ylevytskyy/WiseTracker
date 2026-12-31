// Applies the tracking config exactly once through ready(), then through setConfig(). The readied
// state is held synchronously (a shared promise), so a fast double Start cannot call ready() twice.
export interface ConfigApi<C> {
  ready(config: C): Promise<unknown>;
  setConfig(config: C): Promise<unknown>;
}

export function createConfigSession<C>(api: ConfigApi<C>) {
  let readied = false;
  let pending: Promise<unknown> | null = null;
  return {
    markReadied(): void {
      readied = true;
    },
    async apply(config: C): Promise<void> {
      if (!readied && !pending) {
        pending = api.ready(config).then(
          () => {
            readied = true;
            pending = null;
          },
          (e: unknown) => {
            pending = null;
            throw e;
          }
        );
        await pending;
        return;
      }
      if (pending) await pending;
      await api.setConfig(config);
    },
  };
}
