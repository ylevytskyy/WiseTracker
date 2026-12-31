#!/usr/bin/env node
// The rows of the geofence matrix (slice 10.1c, design section 5). Started by scripts/geofence-matrix.sh once the mock
// server runs and the debug example app is up and polling the mock server's command channel. Plain node, no dependencies.
// The rows run in order and share state (row 2 starts from row 1's registrations, and so on).
//
// Environment: PLATFORM (android | ios), MOCK_URL (default http://127.0.0.1:8787), KILL_CMD and LAUNCH_CMD (shell
// commands that end and start the app), ANDROID_SERIAL (default emulator-5556) or WS_SIM_UDID (iOS) for the location
// fix, LOG_CMD (prints the device log; "{SINCE}" is replaced by a local "YYYY-MM-DD HH:MM:SS" mark, for iOS
// `log show --start`), LOG_CLEAR_CMD (optional, run at each mark: Android `logcat -c`), REBOOT=1 with REBOOT_CMD
// (Android only: reboots, waits for boot and restores adb reverse; adds row 7).
// SUITE (base | transitions | all, default all): "transitions" runs only the slice 10.2d rows (10 and up), which need the debug-only
// injection (gfDebug) where the OS cannot produce an input. TRANSITION_WAIT_MS / TRANSITION_QUIET_MS bound the waits for native transitions.
// Output: one PASS, FAIL or NOT-RUNNABLE line per row and a summary. Counts only: no identifier or coordinate is ever printed,
// and a failing device command reports its label, never the command line. Exit 1 when any row failed or none ran.
import { execSync } from 'node:child_process';
import { pathToFileURL } from 'node:url';
import { gridGeofences } from './geofence-matrix-grid.mjs';

export const CAPACITY = { android: 96, ios: 19 };
// Made-up open sea in the South Atlantic near (-30, -20): nothing real is there. B is 5 km (0.044966 deg) north of A.
export const coordinates = {
  A: { lat: -20.0, lon: -30.0 },
  B: { lat: -19.955034, lon: -30.0 },
};
// 700 m north of A: more than half of the proximity radius (the over-capacity re-selection row).
export const MOVED_NORTH_M = 700;
coordinates.C = { lat: coordinates.A.lat + MOVED_NORTH_M / 111195, lon: coordinates.A.lon };
export const TRANSITION_GEOFENCE = { identifier: 'tg', radius: 100 };
export const FIXTURE = {
  a: { rows: 10, cols: 10, spacingM: 100, radius: 50, prefix: 'a', at: 'A' },
  b: { rows: 10, cols: 5, spacingM: 100, radius: 50, prefix: 'b', at: 'B' },
};
// Assumed wording of the native log lines (see the report of unit C); change here when unit A or B words them differently.
export const RECONCILE_PATTERN = {
  android: /geofence reconcile:.*\bregistered=(\d+)\s+on=(\d+)\s+off=(\d+)/,
  ios: /\bowned=(\d+)\b.*\borphans=(\d+)/,
};
export const STATIONARY_REMOVAL_PATTERN = /stationary[^\n]*remov/i;
export const GEOFENCE_LINE_PATTERN = /geofence/i;

/** The one geofence of the transition rows, centred on A. */
export function transitionGeofence({ dwellMs = 0 } = {}) {
  return {
    identifier: TRANSITION_GEOFENCE.identifier,
    latitude: coordinates.A.lat,
    longitude: coordinates.A.lon,
    radius: TRANSITION_GEOFENCE.radius,
    notifyOnEntry: true,
    notifyOnExit: true,
    notifyOnDwell: dwellMs > 0,
    ...(dwellMs > 0 ? { loiteringDelay: dwellMs } : {}),
  };
}

/** Drained transition summaries as words: "geofence:ENTER" or "filter:EXIT:geofence-spurious-exit". */
export function transitionKinds(events) {
  return events.map((e) =>
    e.kind === 'geofence' ? `geofence:${e.action}` : `filter:${e.action}:${e.reason}`
  );
}

/** A row the OS cannot drive on this device: reported as NOT-RUNNABLE with the reason, never as a pass. */
export class NotRunnable extends Error {}

/** Shell command that places the device at `at` ({lat, lon}). Android takes lon then lat; iOS takes lat,lon. */
export function fixCommand(
  platform,
  at,
  { serial = 'emulator-5556', udid = '', device = '' } = {}
) {
  if (platform === 'android') return `adb -s ${serial} emu geo fix ${at.lon} ${at.lat}`;
  if (device) {
    return `xcrun devicectl device simulate location coordinate --device "${device}" --latitude=${at.lat} --longitude=${at.lon} --quiet`;
  }
  return `xcrun simctl location "${udid}" set ${at.lat},${at.lon}`;
}

/** Compares drained event summaries with expectations ({on, off, overlap?, active?} each); a count mismatch fails. */
export function checkEvents(events, expected, what) {
  const problems = [];
  if (events.length !== expected.length) {
    problems.push(`${what}: expected ${expected.length} event(s), got ${events.length}`);
    return problems;
  }
  expected.forEach((want, i) => {
    for (const key of ['on', 'off', 'overlap', 'active']) {
      if (want[key] === undefined) continue;
      if (events[i][key] !== want[key]) {
        problems.push(
          `${what} (event ${i + 1}) ${key}: expected ${want[key]}, got ${events[i][key]}`
        );
      }
    }
  });
  return problems;
}

/**
 * Judges the device log after a relaunch. Android: every `geofence reconcile:` line must say registered=<capacity>
 * on=0 off=0. iOS: every line with owned= must say owned=<capacity> orphans=0. No such line is a failure.
 */
export function judgeReconcileLog(text, platform) {
  const problems = [];
  let evidence = 0;
  const capacity = CAPACITY[platform];
  for (const line of String(text).split('\n')) {
    const m = RECONCILE_PATTERN[platform].exec(line);
    if (!m) continue;
    evidence++;
    if (platform === 'android') {
      const [registered, on, off] = [m[1], m[2], m[3]].map(Number);
      if (registered !== capacity)
        problems.push(`reconcile log registered: expected ${capacity}, got ${registered}`);
      if (on !== 0 || off !== 0)
        problems.push(`reconcile log on/off: expected 0/0, got ${on}/${off}`);
    } else {
      const [owned, orphans] = [m[1], m[2]].map(Number);
      if (owned !== capacity) problems.push(`launch log owned: expected ${capacity}, got ${owned}`);
      if (orphans !== 0) problems.push(`launch log orphans: expected 0, got ${orphans}`);
    }
  }
  if (evidence === 0) problems.push('no reconcile/launch log line found: no evidence');
  return { problems, evidence };
}

// ---------------------------------------------------------------------------------------------- runner
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function main() {
  const MOCK = process.env.MOCK_URL ?? 'http://127.0.0.1:8787';
  const PLATFORM = process.env.PLATFORM ?? 'unknown';
  const CAP = CAPACITY[PLATFORM];
  if (CAP === undefined) {
    console.log(`FAIL [${PLATFORM}] PLATFORM must be android or ios`);
    return 1;
  }
  const FIX_OPTS = {
    serial: process.env.ANDROID_SERIAL ?? 'emulator-5556',
    udid: process.env.WS_SIM_UDID ?? '',
    device: process.env.IOS_DEVICE ?? '', // a physical iPhone (--ios-device)
  };
  const EVENT_WAIT_MS = Number(process.env.EVENT_WAIT_MS ?? 30000);
  const SETTLE_MS = Number(process.env.SETTLE_MS ?? 4000);

  async function mock(method, path, value) {
    const send = () =>
      fetch(MOCK + path, {
        method,
        headers: process.env.MOCK_TOKEN ? { 'x-wt-matrix-token': process.env.MOCK_TOKEN } : {},
        body: value === undefined ? undefined : JSON.stringify(value),
      });
    let res;
    try {
      res = await send();
    } catch (e) {
      // A blocking device command (reboot) stalls this event loop past the server's keep-alive timeout, so the pooled
      // socket is dead (ECONNRESET); one retry opens a new connection.
      if (e?.cause?.code !== 'ECONNRESET') throw e;
      res = await send();
    }
    const text = await res.text();
    return { status: res.status, json: text ? JSON.parse(text) : null };
  }
  async function waitFor(fn, ms, what) {
    const end = Date.now() + ms;
    for (;;) {
      const v = await fn();
      if (v) return v;
      if (Date.now() > end) throw new Error('timed out waiting for ' + what);
      await sleep(100);
    }
  }
  async function cmd(op, args = {}, ms = 60000) {
    const { json } = await mock('POST', '/__cmd', { op, ...args });
    return waitFor(
      async () => {
        const r = await mock('GET', '/__result?id=' + json.id);
        return r.status === 200 ? r.json : null;
      },
      ms,
      'the app to answer ' + op
    );
  }
  /** Runs a device command; the failure message carries the label only (the command line holds coordinates). */
  function device(label, command) {
    if (!command) throw new Error(`${label}: no command configured`);
    try {
      execSync(command, { stdio: 'ignore', shell: '/bin/bash' });
    } catch {
      throw new Error(`device command failed: ${label}`);
    }
  }
  // Play services on the emulator throttles a stationary device and switches GNSS off after the first fix (logcat:
  // "stationary throttling engaged", dumpsys location: gps request OFF), so a later `geo fix` never reaches the app.
  // A real device's motion lifts the throttle; here, after a fix made while tracking runs (`nudge`), the tracker goes
  // stationary and back to moving, which registers a fresh request and delivers the emulator's current position.
  // changePace(true) alone, a config change, toggling location and fake accelerometer input did not (logs/10.1c-gfm-*).
  // iOS keeps the simulated location, so one command is enough there.
  let held = null; // the place the device is held at: re-sent while a transition row waits (see holdPlace)
  let holdTimer = null;
  const fixAt = async (name, nudge = false) => {
    held = name;
    device('location fix', fixCommand(PLATFORM, coordinates[name], FIX_OPTS));
    if (nudge && PLATFORM === 'android') {
      await sleep(500);
      await cmd('changePace', { isMoving: false });
      await sleep(1000);
      await cmd('changePace', { isMoving: true });
    }
  };

  /** Collects event summaries until `n` arrived (or the wait ends), then keeps listening for a quiet period. */
  async function collect(n) {
    const all = [];
    const end = Date.now() + EVENT_WAIT_MS;
    while (all.length < n && Date.now() < end) {
      const r = await cmd('gfEvents');
      all.push(...(r.events ?? []));
      if (all.length < n) await sleep(300);
    }
    await sleep(SETTLE_MS);
    all.push(...((await cmd('gfEvents')).events ?? []));
    return all;
  }

  let mark = new Date();
  function markLog() {
    mark = new Date();
    if (process.env.LOG_CLEAR_CMD) {
      try {
        execSync(process.env.LOG_CLEAR_CMD, { stdio: 'ignore', shell: '/bin/bash' });
      } catch {
        throw new Error('device command failed: log clear');
      }
    }
  }
  function readLog() {
    if (!process.env.LOG_CMD) throw new Error('no LOG_CMD: no evidence can be read');
    const p = (n) => String(n).padStart(2, '0');
    const since = `${mark.getFullYear()}-${p(mark.getMonth() + 1)}-${p(mark.getDate())} ${p(mark.getHours())}:${p(mark.getMinutes())}:${p(mark.getSeconds())}`;
    try {
      return execSync(process.env.LOG_CMD.replaceAll('{SINCE}', since), {
        encoding: 'utf8',
        shell: '/bin/bash',
        maxBuffer: 256 * 1024 * 1024,
        stdio: ['ignore', 'pipe', 'ignore'],
      });
    } catch {
      throw new Error('device command failed: read log');
    }
  }

  class Row {
    constructor() {
      this.problems = [];
    }
    eq(actual, expected, what) {
      if (JSON.stringify(actual) !== JSON.stringify(expected))
        this.problems.push(
          `${what}: expected ${JSON.stringify(expected)}, got ${JSON.stringify(actual)}`
        );
    }
    add(list) {
      this.problems.push(...list);
    }
  }

  const addFixture = async (t) => {
    for (const g of [FIXTURE.a, FIXTURE.b]) {
      const centre = coordinates[g.at];
      const geofences = gridGeofences({ ...g, centre });
      const r = await cmd('gfGrid', { geofences });
      t.eq([r.ok, r.added], [true, g.rows * g.cols], 'gfGrid result');
    }
  };
  async function relaunch() {
    device('kill app', process.env.KILL_CMD);
    await sleep(1500);
    device('launch app', process.env.LAUNCH_CMD);
    const ping = await cmd('ping', {}, 180000);
    if (ping.platform !== PLATFORM) throw new Error('the app on the channel is not ' + PLATFORM);
    await cmd('config', { config: CONFIG }); // events are buffered until ready
  }

  const CONFIG = { geolocation: { distanceFilter: 10 } };
  const rows = [];
  let suite = 'base';
  const row = (name, fn) => rows.push({ name, fn, suite });

  row(`1 fix at A: one event, on=${CAP} off=0, active=${CAP}`, async (t) => {
    await cmd('stop');
    await cmd('gfRemoveAll');
    await fixAt('A');
    await addFixture(t);
    await collect(0); // drain whatever the setup produced
    t.eq((await cmd('gfList')).count, 150, 'stored after add');
    await cmd('start');
    await cmd('changePace', { isMoving: true });
    t.add(
      checkEvents(await collect(1), [{ on: CAP, off: 0, overlap: 0, active: CAP }], 'fix at A')
    );
  });

  row(`2 fix at B: one event, on=${Math.min(50, CAP)} off=${CAP}, overlap=0`, async (t) => {
    await fixAt('B', true);
    t.add(
      checkEvents(
        await collect(1),
        [{ on: Math.min(50, CAP), off: CAP, overlap: 0, active: Math.min(50, CAP) }],
        'fix at B'
      )
    );
  });

  row('3 removeGeofences([]) resolves, count stays 150, no event', async (t) => {
    await collect(0);
    const r = await cmd('gfRemove', { identifiers: [] });
    t.eq(r.ok, true, 'gfRemove([]) result');
    t.eq((await cmd('gfList')).count, 150, 'stored after remove([])');
    t.add(checkEvents(await collect(0), [], 'remove([])'));
  });

  row('4 removeAllGeofences: one empty event, count 0, no stationary-removal log', async (t) => {
    markLog();
    const r = await cmd('gfRemoveAll');
    t.eq(r.ok, true, 'gfRemoveAll result');
    t.add(checkEvents(await collect(1), [{ on: 0, off: 0 }], 'remove all'));
    t.eq((await cmd('gfList')).count, 0, 'stored after remove all');
    const log = readLog();
    if (!GEOFENCE_LINE_PATTERN.test(log))
      t.problems.push('log: no geofence line captured since the mark: no evidence');
    if (STATIONARY_REMOVAL_PATTERN.test(log))
      t.problems.push('log: a stationary-removal line appeared after removeAllGeofences');
  });

  row('5 re-add then stop(): one empty event, count 150, allZero', async (t) => {
    await addFixture(t);
    await collect(0); // the re-add may reconcile while still tracking; not asserted here
    const s = await cmd('stop');
    t.eq(s.enabled, false, 'enabled after stop');
    t.add(checkEvents(await collect(1), [{ on: 0, off: 0 }], 'stop'));
    const l = await cmd('gfList');
    t.eq([l.count, l.allZero], [150, true], 'list after stop');
  });

  row(
    `6 kill and relaunch: no non-empty event, registered=${CAP} on=0 off=0 in the log`,
    async (t) => {
      // Back to row 1's state first (a stopped tracker registers nothing).
      await fixAt('A');
      await cmd('start');
      await cmd('changePace', { isMoving: true });
      // start() evaluates at once with the last fix the process holds (B, from before stop()), so an event for B
      // may come before the fresh fix at A swaps the sets; only the state after the last event is asserted here.
      const restored = await collect(2);
      if (restored.length < 1 || restored.length > 2) {
        t.add([`restore A: expected 1 or 2 events, got ${restored.length}`]);
      } else {
        const last = restored[restored.length - 1];
        t.add(
          checkEvents([last], [{ on: CAP, overlap: 0, active: CAP }], 'restore A (last event)')
        );
      }
      markLog();
      await relaunch();
      // A new process holds no fix, so nothing is reconciled until one arrives (and the emulator throttle stops it).
      await fixAt('A', true);
      let log = readLog();
      for (
        let waited = 0;
        !RECONCILE_PATTERN[PLATFORM].test(log) && waited < 30000;
        waited += 2000
      ) {
        await sleep(2000);
        log = readLog();
      }
      const events = await collect(0); // after the reconcile, so its event (if any) is in
      log = readLog(); // judge every reconcile line up to now, not just the first
      const moved = events.filter((e) => e.on !== 0 || e.off !== 0);
      t.eq(moved.length, 0, 'non-empty events after relaunch');
      t.eq((await cmd('gfList')).count, 150, 'stored after relaunch');
      const judged = judgeReconcileLog(log, PLATFORM);
      t.add(judged.problems);
    }
  );

  if (process.env.REBOOT === '1' && PLATFORM === 'android') {
    row(`7 reboot: no non-empty event, registered=${CAP} on=0 off=0 in the log`, async (t) => {
      // With the default startOnBoot=false the tracker stays stopped after a reboot and clears every registration
      // (one empty event); this row checks the re-registration of a tracker that resumes on boot.
      await cmd('config', {
        config: { ...CONFIG, app: { startOnBoot: true, stopOnTerminate: false } },
      });
      await cmd('start');
      await collect(0); // drain
      device('reboot', process.env.REBOOT_CMD);
      device('launch app', process.env.LAUNCH_CMD);
      const ping = await cmd('ping', {}, 240000);
      if (ping.platform !== PLATFORM) throw new Error('the app on the channel is not ' + PLATFORM);
      await cmd('config', {
        config: { ...CONFIG, app: { startOnBoot: true, stopOnTerminate: false } },
      });
      // After a reboot nothing is registered until the first fix; the forced evaluation then removes the old-boot rows
      // and registers the same set again. The active set is unchanged, so no event (slice 10.1a decision 10).
      markLog(); // this row's evidence only
      await fixAt('A', true);
      let log = readLog();
      for (
        let waited = 0;
        !RECONCILE_PATTERN[PLATFORM].test(log) && waited < 30000;
        waited += 2000
      ) {
        await sleep(2000);
        log = readLog();
      }
      const events = await collect(0);
      log = readLog();
      t.eq(
        events.filter((e) => e.on !== 0 || e.off !== 0).length,
        0,
        'non-empty events after reboot'
      );
      t.add(judgeReconcileLog(log, PLATFORM).problems);
      await cmd('config', { config: CONFIG });
    });
  }

  suite = 'transitions';
  // ------------------------------------------------------------------ slice 10.2d: transition rows
  // One geofence "tg" (radius 100 m) at A; the device is at A (inside) or B (5 km north, clearly outside). Real OS transitions
  // wherever the emulator or phone can make them; where it cannot (poor accuracy, an EXIT with no ENTER) the debug-only
  // `gfDebug` op injects a native transition or fix placed relative to the geofence. Only counts, kinds and actions are read.
  const TRANSITION_WAIT_MS = Number(process.env.TRANSITION_WAIT_MS ?? 120000);
  const QUIET_MS = Number(process.env.TRANSITION_QUIET_MS ?? 8000);
  const R_M = TRANSITION_GEOFENCE.radius;
  // On the emulator Play services never saw a move made while the app only ran geofences (no location request of ours; logs/m102d-
  // matrix-android-attempt3-partial.log), so rows that need a real move in or out run in tracking mode there; the phone uses geofences-only.
  const MOVE_MODE = PLATFORM === 'android' ? 'location' : 'geofences';
  const moveTo = (place) => fixAt(place, MOVE_MODE === 'location');

  // Play services on the emulator only sees a fix that arrives while it is listening, and a single `geo fix` can be missed (a
  // stale position then fires a transition for the wrong place). The transition rows therefore re-send the held place every 4 s.
  function holdPlace() {
    if (holdTimer || PLATFORM !== 'android') return;
    holdTimer = setInterval(() => {
      if (!held) return;
      try {
        device('location fix', fixCommand(PLATFORM, coordinates[held], FIX_OPTS));
      } catch {
        // The next tick tries again.
      }
    }, 4000);
  }

  /** Waits until `n` transition summaries arrived (or the wait ends), then listens for a quiet period; returns them as words. */
  async function collectKinds(n, waitMs = TRANSITION_WAIT_MS) {
    const all = [];
    const end = Date.now() + waitMs;
    while (all.length < n && Date.now() < end) {
      all.push(...((await cmd('gfTransitions')).events ?? []));
      if (all.length < n) await sleep(500);
    }
    await sleep(QUIET_MS);
    all.push(...((await cmd('gfTransitions')).events ?? []));
    return transitionKinds(all);
  }
  const drainAll = async () => {
    await cmd('gfTransitions');
    await cmd('gfEvents');
  };
  /** Stopped, no geofences, the device at `at`, "tg" added, then started in `mode`. Events of the setup are dropped. */
  async function prep({ at, initial = true, dwellMs = 0, mode = 'geofences' }) {
    holdPlace();
    await cmd('stop');
    await cmd('gfRemoveAll');
    await cmd('config', {
      config: { geolocation: { distanceFilter: 10, geofenceInitialTriggerEntry: initial } },
    });
    await fixAt(at);
    if (PLATFORM === 'android') {
      // A short tracked session with no geofence: its high-accuracy requests make Play services take the new place as its last
      // location, so the geofence added next starts from the right side (a stale place fires a transition for the wrong one).
      await cmd('start');
      await fixAt(at, true);
      await sleep(8000);
      await cmd('stop');
    } else await sleep(1000);
    const r = await cmd('gfGrid', { geofences: [transitionGeofence({ dwellMs })] });
    if (r.added !== 1) throw new Error('could not add the transition geofence');
    await sleep(500);
    await drainAll();
    await cmd(mode === 'location' ? 'start' : 'startGeofences');
  }
  const debug = (debugOp, action, distance, accuracy) =>
    cmd('gfDebug', {
      debugOp,
      identifier: TRANSITION_GEOFENCE.identifier,
      action,
      distance,
      accuracy,
    });
  const states = async () => {
    const l = await cmd('gfList');
    return { inside: l.inside, hits: l.hits };
  };
  const expectKinds = (t, got, want, what) => t.eq(got, want, what);

  row('10 ENTER once: moving in sends one ENTER, one hit, state inside', async (t) => {
    await prep({ at: 'B', mode: MOVE_MODE });
    expectKinds(t, await collectKinds(0, 0), [], 'before moving in');
    await moveTo('A');
    expectKinds(t, await collectKinds(1), ['geofence:ENTER'], 'moving in');
    t.eq(await states(), { inside: 1, hits: 1 }, 'inside and hits');
  });

  row(
    '11 duplicate ENTER rejected: no event, a geofence-duplicate-enter rejection, hits unchanged',
    async (t) => {
      // Continues from row 10: the geofence is inside. The injected ENTER is placed at the centre.
      await drainAll();
      const r = await debug('transition', 'ENTER', 0, 10);
      t.eq(r.ok, true, 'injection result');
      expectKinds(
        t,
        await collectKinds(1, 15000),
        ['filter:ENTER:geofence-duplicate-enter'],
        'duplicate ENTER'
      );
      t.eq(await states(), { inside: 1, hits: 1 }, 'inside and hits');
    }
  );

  row('12 poor-accuracy EXIT waits, then a clear fix confirms it with one EXIT', async (t) => {
    // The device is at B (outside); the state is made inside by an injected ENTER, then an EXIT whose fix is unclear
    // (r + 10 m, accuracy 200 m) arrives. The op answers inside the geofence worker, right after the saved pending exit.
    await prep({ at: 'B' });
    await debug('transition', 'ENTER', 0, 10);
    expectKinds(t, await collectKinds(1, 15000), ['geofence:ENTER'], 'injected ENTER');
    const early = await debug('transition', 'EXIT', R_M + 10, 200);
    t.eq(early.pending, 1, 'pending exits when the unclear EXIT settled');
    const confirm = await debug('fix', '', R_M + 600, 10);
    t.eq(confirm.pending, 0, 'pending exits after the clear fix');
    expectKinds(t, await collectKinds(1, 15000), ['geofence:EXIT'], 'EXIT after the clear fix');
    t.eq(await states(), { inside: 0, hits: 2 }, 'inside and hits');
  });

  row(
    '13 still-inside EXIT rejected: a geofence-spurious-exit rejection, no EXIT, state inside',
    async (t) => {
      await prep({ at: 'A' });
      expectKinds(t, await collectKinds(1), ['geofence:ENTER'], 'initial ENTER');
      const early = await debug('transition', 'EXIT', R_M + 10, 200);
      t.eq(early.pending, 1, 'pending exits when the unclear EXIT settled');
      await debug('fix', '', 0, 10); // a clear fix inside; the device's own fix at A may have settled it first
      expectKinds(
        t,
        await collectKinds(1, 15000),
        ['filter:EXIT:geofence-spurious-exit'],
        'unclear EXIT then inside'
      );
      t.eq(await states(), { inside: 1, hits: 1 }, 'inside and hits');
      t.eq((await debug('fix', '', 0, 10)).pending, 0, 'pending exits at the end');
    }
  );

  row('14 initial entry true: starting while inside sends one ENTER', async (t) => {
    await prep({ at: 'A', initial: true });
    expectKinds(t, await collectKinds(1), ['geofence:ENTER'], 'initial entry');
    t.eq(await states(), { inside: 1, hits: 1 }, 'inside and hits');
  });

  row(
    '15 initial entry false: starting while inside saves inside with no event and no hit',
    async (t) => {
      await prep({ at: 'A', initial: false });
      let s = await states();
      for (let waited = 0; s.inside !== 1 && waited < 45000; waited += 1500) {
        await sleep(1500);
        s = await states();
      }
      expectKinds(t, await collectKinds(0, 0), [], 'events');
      t.eq(s, { inside: 1, hits: 0 }, 'inside and hits');
    }
  );

  row('16 DWELL: ENTER, then one DWELL after the loitering delay', async (t) => {
    await prep({ at: 'B', dwellMs: 15000, mode: MOVE_MODE });
    await moveTo('A');
    const got = await collectKinds(2);
    if (PLATFORM === 'android' && got.length === 1 && got[0] === 'geofence:ENTER')
      throw new NotRunnable(
        'Play services registered the DWELL (logcat: dwell=15000ms, INSIDE_DWELL) and sent the ENTER, but the emulator delivered no DWELL in ' +
          Math.round(TRANSITION_WAIT_MS / 1000) +
          ' s (logs/m102d-dwell-android.log); row 16b checks the DWELL handling with an injected native DWELL'
      );
    expectKinds(t, got, ['geofence:ENTER', 'geofence:DWELL'], 'enter and stay');
  });

  if (PLATFORM === 'android') {
    row(
      '16b DWELL handling (Android, injected native DWELL): one DWELL event after the ENTER',
      async (t) => {
        await prep({ at: 'A', dwellMs: 15000 });
        expectKinds(t, await collectKinds(1), ['geofence:ENTER'], 'initial ENTER');
        await debug('transition', 'DWELL', 0, 10);
        expectKinds(t, await collectKinds(1, 15000), ['geofence:DWELL'], 'injected DWELL');
      }
    );
  }

  row('17 no DWELL after leaving before the loitering delay', async (t) => {
    await prep({ at: 'B', dwellMs: 40000, mode: MOVE_MODE });
    await moveTo('A');
    const entered = [];
    for (
      let end = Date.now() + TRANSITION_WAIT_MS;
      entered.length < 1 && Date.now() < end;
      await sleep(500)
    ) {
      entered.push(...transitionKinds((await cmd('gfTransitions')).events ?? []));
    }
    t.eq(entered, ['geofence:ENTER'], 'enter');
    await moveTo('B');
    const rest = [];
    for (
      let end = Date.now() + TRANSITION_WAIT_MS;
      rest.length < 1 && Date.now() < end;
      await sleep(500)
    ) {
      rest.push(...transitionKinds((await cmd('gfTransitions')).events ?? []));
    }
    await sleep(55000); // well past the delay counted from the ENTER
    rest.push(...transitionKinds((await cmd('gfTransitions')).events ?? []));
    t.eq(rest, ['geofence:EXIT'], 'after leaving: the EXIT only, no DWELL');
  });

  row('18 missed visit with journal proof: ENTER then EXIT, in that order', async (t) => {
    // The device stays at B. A clear fix inside is fed to the journal (no ENTER from the OS), then an EXIT arrives with the
    // state outside: the journal proves the visit, so the ENTER is added before the EXIT.
    await prep({ at: 'B' });
    expectKinds(t, await collectKinds(0, 0), [], 'before');
    await debug('fix', '', 0, 10);
    await debug('transition', 'EXIT', R_M + 600, 10);
    expectKinds(
      t,
      await collectKinds(2, 15000),
      ['geofence:ENTER', 'geofence:EXIT'],
      'missed visit'
    );
    t.eq(await states(), { inside: 0, hits: 2 }, 'inside and hits');
  });

  row(
    '19 missed visit without journal proof: EXIT rejected with geofence-no-path-evidence',
    async (t) => {
      await prep({ at: 'B' }); // stop() emptied the journal
      expectKinds(t, await collectKinds(0, 0), [], 'before');
      await debug('transition', 'EXIT', R_M + 600, 10);
      expectKinds(
        t,
        await collectKinds(1, 15000),
        ['filter:EXIT:geofence-no-path-evidence'],
        'EXIT with no proof'
      );
      t.eq(await states(), { inside: 0, hits: 0 }, 'inside and hits');
    }
  );

  row('20 start() and startGeofences() while inside: no second ENTER either way', async (t) => {
    await prep({ at: 'A' });
    expectKinds(t, await collectKinds(1), ['geofence:ENTER'], 'first ENTER');
    await cmd('start');
    await fixAt('A', true);
    const toLocation = (await collectKinds(0, 0)).filter((k) => k.startsWith('geofence:'));
    t.eq(toLocation, [], 'geofence events after start()');
    await cmd('startGeofences');
    const back = (await collectKinds(0, 0)).filter((k) => k.startsWith('geofence:'));
    t.eq(back, [], 'geofence events after startGeofences()');
    t.eq((await states()).inside, 1, 'still inside');
  });

  row('21 stop() then start(): inside again sends ENTER again', async (t) => {
    // Continues from row 20 (inside, tracking).
    await drainAll();
    await cmd('stop');
    t.eq((await states()).inside, 0, 'inside after stop');
    expectKinds(t, await collectKinds(0, 0), [], 'events after stop');
    await cmd('start');
    await fixAt('A', true);
    expectKinds(t, await collectKinds(1), ['geofence:ENTER'], 'ENTER after start');
    t.eq((await states()).inside, 1, 'inside after start');
  });

  row(
    `22 over capacity in geofences-only: a move over half the proximity radius re-selects (on and off both non-zero)`,
    async (t) => {
      holdPlace();
      await cmd('stop');
      await cmd('gfRemoveAll');
      await cmd('config', { config: CONFIG });
      await fixAt('A');
      if (PLATFORM === 'android') {
        await cmd('start'); // as in prep(): Play takes the place as its last location
        await fixAt('A', true);
        await sleep(8000);
        await cmd('stop');
      }
      await addFixture(t);
      await collect(0);
      markLog(); // the arming line comes with the start
      await cmd('startGeofences');
      const first = await collect(1);
      t.eq(first.length >= 1 ? first[first.length - 1].on : 0, CAP, 'geofences registered at A');
      await fixAt('C');
      const moved = [];
      // On the iPhone 11 Pro an update, when iOS sends one for the simulated move, arrives within about 5 s; a 6 min
      // wait did not bring one where none came (logs/m102d-r22-run24, run25), so the usual wait applies.
      for (
        let end = Date.now() + TRANSITION_WAIT_MS;
        moved.length < 1 && Date.now() < end;
        await sleep(1000)
      ) {
        moved.push(...((await cmd('gfEvents')).events ?? []));
      }
      if (moved.length === 0) {
        const log = readLog();
        const armed = /geofence proximity: armed/.test(log);
        // Only Android logs a wake (the proximity exit); iOS has no line for a significant-change update, and its
        // "geofence slc: on" line is written at arming, so on iOS a missing re-selection is a failure.
        const exited = /geofence proximity exit/.test(log);
        if (PLATFORM === 'android' && armed && !exited)
          throw new NotRunnable(
            'the proximity trigger is armed (log line seen) but Play services on the emulator reported no exit for a simulated move while the app held no location request (rows 10, 16 and 17 show the same in geofences-only mode: logs/m102d-matrix-android-attempt3.log)'
          );
        t.add([
          PLATFORM === 'ios'
            ? `no re-selection within ${Math.round(TRANSITION_WAIT_MS / 1000)} s of the move (armed log line ${armed ? 'seen' : 'missing'})`
            : `no re-selection after the move (armed log line ${armed ? 'seen' : 'missing'}, wake log line ${exited ? 'seen' : 'missing'})`,
        ]);
        return;
      }
      t.eq(
        moved.some((e) => e.on > 0 && e.off > 0),
        true,
        're-selection moves some geofences on and some off'
      );
      // On Android the exit line shows the proximity trigger caused it; on iOS the re-selection itself is the evidence.
      if (PLATFORM === 'android')
        t.eq(/geofence proximity exit/.test(readLog()), true, 'the wake source ran (log line)');
    }
  );

  const wanted = process.env.SUITE ?? 'all';
  const only = (process.env.ONLY ?? '').split(',').filter(Boolean);
  const selected = rows.filter(
    (r) =>
      (wanted === 'all' || r.suite === wanted) &&
      (only.length === 0 || only.some((o) => r.name.startsWith(o)))
  );
  try {
    const ping = await cmd('ping', {}, 180000);
    if (ping.platform !== PLATFORM)
      throw new Error(`the app on the channel is ${ping.platform}, not ${PLATFORM}`);
    await cmd('config', { config: CONFIG });
  } catch (e) {
    console.log(`FAIL [${PLATFORM}] the app does not answer on the command channel: ${e.message}`);
    return 1;
  }
  let failed = 0;
  let notRunnable = 0;
  for (const { name, fn } of selected) {
    const t = new Row();
    const started = Date.now();
    try {
      await fn(t);
    } catch (e) {
      if (e instanceof NotRunnable) {
        notRunnable++;
        console.log(
          `NOT-RUNNABLE [${PLATFORM}] ${name} (${Date.now() - started} ms): ${e.message}`
        );
        continue;
      }
      t.problems.push(
        'error: ' +
          (e instanceof Error
            ? e.message + (e.cause ? ` (${e.cause.code ?? e.cause.message ?? e.cause})` : '')
            : String(e))
      );
    }
    const ms = Date.now() - started;
    if (t.problems.length === 0) console.log(`PASS [${PLATFORM}] ${name} (${ms} ms)`);
    else {
      failed++;
      console.log(`FAIL [${PLATFORM}] ${name} (${ms} ms): ${t.problems.join('; ')}`);
    }
  }
  const passed = selected.length - failed - notRunnable;
  console.log(
    `\n${passed} of ${selected.length} rows passed on ${PLATFORM}` +
      (notRunnable > 0 ? ` (${notRunnable} not runnable)` : '')
  );
  return failed === 0 && passed > 0 ? 0 : 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exit(await main());
}
