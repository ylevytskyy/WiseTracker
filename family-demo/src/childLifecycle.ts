import type { AccessState } from 'wisetracker';

import { ApiError } from './api';
import { startSharing, type Engine } from './childEngine';
import { describeAccess, type ChildFlags } from './childTracking';
import type { Session } from './setup';

type Child = Extract<Session, { role: 'child' }>;

/** Every device boundary the child's life cycle touches, so the order of steps can be tested. */
export type LifecyclePorts = {
  session: Child;
  os: string;
  engine: Engine & {
    stop(): Promise<unknown>;
    reset(config?: Record<string, unknown>): Promise<unknown>;
  };
  /** Deletes every location still queued for upload. */
  clearQueue(): Promise<void>;
  flags: {
    load(): Promise<ChildFlags>;
    save(patch: Partial<ChildFlags>): Promise<void>;
    clear(): Promise<void>;
  };
  server: { pause(): Promise<void>; resume(): Promise<void> };
  /** The system's answer, read without asking the user for anything. */
  readAccess(): Promise<AccessState>;
};

const isUnauthorized = (e: unknown) => e instanceof ApiError && e.status === 401;

export type OpenResult =
  | { phase: 'unpaired' }
  | { phase: 'permissions' }
  | { phase: 'paused'; notice?: string }
  | { phase: 'blocked' }
  | { phase: 'sharing' };

async function markUnpaired(p: LifecyclePorts): Promise<void> {
  await p.flags.save({ unpaired: true });
  await p.engine.stop();
}

/**
 * What the child screen does when it opens. Nothing here prompts: the access state is only read. A phone that was
 * unpaired stays unpaired and starts nothing; a paused phone stays paused (and tells the server again if the
 * last pause never reached it; `pendingServerPause` means the server's state may differ from the phone's, so on a
 * phone that is not paused it repeats the resume); only a first start after pairing or a resume moves the engine to the moving state.
 */
export async function openChild(p: LifecyclePorts): Promise<OpenResult> {
  const flags = await p.flags.load();
  if (flags.unpaired) return { phase: 'unpaired' };
  if (flags.paused) {
    let notice: string | undefined;
    try {
      // A pause saved just before the app died may have left the engine running.
      await p.engine.stop();
    } catch {
      notice = 'Tracking could not be stopped. Pause again.';
    }
    if (flags.pendingServerPause) {
      try {
        await p.server.pause();
        await p.flags.save({ pendingServerPause: false });
      } catch (e) {
        if (isUnauthorized(e)) {
          await markUnpaired(p).catch(() => {});
          return { phase: 'unpaired' };
        }
        notice ??= 'Paused here, but the server could not be told yet. It will be tried again.';
      }
    }
    return notice ? { phase: 'paused', notice } : { phase: 'paused' };
  }
  if (!flags.permissionsAsked) return { phase: 'permissions' };
  const access = await p.readAccess();
  if (!describeAccess(access, p.os).ready) return { phase: 'blocked' };
  await startSharing(p.engine, p.session, { kick: !flags.paceKicked });
  if (!flags.paceKicked) await p.flags.save({ paceKicked: true });
  // The app died between the local resume and the server call: tell the server it is sharing again.
  if (flags.pendingServerPause) {
    try {
      await p.server.resume();
      await p.flags.save({ pendingServerPause: false });
    } catch (e) {
      if (isUnauthorized(e)) {
        await markUnpaired(p).catch(() => {});
        return { phase: 'unpaired' };
      }
    }
  }
  return { phase: 'sharing' };
}

export type PauseResult = { unpaired: boolean; serverKnows: boolean };

/**
 * Pause: the flag is saved first (a crash must never leave a phone that looks sharing), then tracking stops, then
 * the server is told. A failed request leaves a note so the next open repeats it.
 */
export async function pauseChild(p: LifecyclePorts): Promise<PauseResult> {
  await p.flags.save({ paused: true, pendingServerPause: true, permissionsAsked: true });
  await p.engine.stop();
  try {
    await p.server.pause();
  } catch (e) {
    if (isUnauthorized(e)) {
      await markUnpaired(p).catch(() => {});
      return { unpaired: true, serverKnows: false };
    }
    return { unpaired: false, serverKnows: false };
  }
  await p.flags.save({ pendingServerPause: false });
  return { unpaired: false, serverKnows: true };
}

export type ResumeResult =
  | { ok: true }
  | { ok: false; reason: 'access'; problem: string }
  | { ok: false; reason: 'unpaired' | 'server' | 'start' };

/**
 * Resume: access is checked first, then tracking starts with the moving kick, then the pause flag is cleared, then
 * the server is told. A start that fails leaves the phone paused. A server that cannot be told puts the phone back
 * to paused (flag first, then the engine stops), so the screen, the engine and the server agree.
 */
export async function resumeChild(p: LifecyclePorts): Promise<ResumeResult> {
  const description = describeAccess(await p.readAccess(), p.os);
  if (!description.ready) {
    return {
      ok: false,
      reason: 'access',
      problem: description.problem ?? 'Location access is not enough.',
    };
  }
  try {
    await startSharing(p.engine, p.session, { kick: true });
  } catch {
    // A step after start() may have failed: stop, so the phone, the flag (still paused) and the server agree.
    await p.engine.stop().catch(() => {});
    return { ok: false, reason: 'start' };
  }
  // pendingServerPause stays true until the server answered: a crash or a failed call leaves the retry note.
  await p.flags.save({
    paused: false,
    pendingServerPause: true,
    permissionsAsked: true,
    paceKicked: true,
  });
  try {
    await p.server.resume();
  } catch (e) {
    if (isUnauthorized(e)) {
      await markUnpaired(p).catch(() => {});
      return { ok: false, reason: 'unpaired' };
    }
    await p.flags.save({ paused: true });
    await p.engine.stop().catch(() => {});
    return { ok: false, reason: 'server' };
  }
  await p.flags.save({ pendingServerPause: false });
  return { ok: true };
}

/** An upload result from any screen: a 401 stores Not paired and stops tracking; anything else changes nothing. */
export async function onUploadResult(
  p: LifecyclePorts,
  event: { success: boolean; status: number }
): Promise<'unpaired' | null> {
  if (event.status !== 401) return null;
  await markUnpaired(p);
  return 'unpaired';
}

export class ResetError extends Error {
  readonly step: 'stop' | 'clearQueue' | 'engine.reset';
  constructor(step: ResetError['step']) {
    super(`Reset stopped at: ${step}`);
    this.name = 'ResetError';
    this.step = step;
  }
}

/**
 * Reset: stop tracking, delete the locations still queued (they were recorded under the old pairing and must not
 * reach a new one), reset the engine config, forget the flags. A failing step stops the reset with the pairing
 * intact, so nothing is half forgotten silently; the caller shows the error.
 */
export async function resetChild(p: LifecyclePorts): Promise<void> {
  const run = async (step: ResetError['step'], fn: () => Promise<unknown>) => {
    try {
      await fn();
    } catch {
      throw new ResetError(step);
    }
  };
  await run('stop', () => p.engine.stop());
  await run('clearQueue', () => p.clearQueue());
  await run('engine.reset', () => p.engine.reset({}));
  await p.flags.clear();
}
