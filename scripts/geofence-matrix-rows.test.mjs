import test from 'node:test';
import assert from 'node:assert/strict';
import {
  CAPACITY,
  FIXTURE,
  fixCommand,
  judgeReconcileLog,
  checkEvents,
  coordinates,
  MOVED_NORTH_M,
  transitionGeofence,
  transitionKinds,
  NotRunnable,
} from './geofence-matrix-rows.mjs';

test('capacity is 96 on android and 19 on ios', () => {
  assert.deepEqual(CAPACITY, { android: 96, ios: 19 });
});

test('the fixture is 100 geofences at A and 50 at B, 150 in all', () => {
  assert.equal(FIXTURE.a.rows * FIXTURE.a.cols, 100);
  assert.equal(FIXTURE.b.rows * FIXTURE.b.cols, 50);
});

test('B is about 5 km north of A and both are over open sea near (-30, -20)', () => {
  const { A, B } = coordinates;
  const north = (B.lat - A.lat) * 111195;
  assert.ok(Math.abs(north - 5000) < 50, 'north offset ' + north);
  assert.ok(Math.abs(B.lon - A.lon) < 1e-9);
  assert.ok(Math.abs(A.lon - -30) < 0.5 && Math.abs(A.lat - -20) < 0.5);
});

test('android fix command passes lon then lat', () => {
  assert.equal(
    fixCommand('android', { lat: -20.5, lon: -30.25 }, { serial: 'emulator-5556' }),
    'adb -s emulator-5556 emu geo fix -30.25 -20.5'
  );
});

test('ios phone fix command uses devicectl with = so a minus sign is not an option', () => {
  assert.equal(
    fixCommand('ios', { lat: -20.5, lon: -30.25 }, { device: '00008030-ABC' }),
    'xcrun devicectl device simulate location coordinate --device "00008030-ABC" --latitude=-20.5 --longitude=-30.25 --quiet'
  );
});

test('ios fix command passes lat,lon in one argument so a minus sign is not an option', () => {
  assert.equal(
    fixCommand('ios', { lat: -20.5, lon: -30.25 }, { udid: 'UDID-1' }),
    'xcrun simctl location "UDID-1" set -20.5,-30.25'
  );
});

test('an event that matches the expectation has no problems', () => {
  assert.deepEqual(
    checkEvents(
      [{ on: 96, off: 0, overlap: 0, active: 96 }],
      [{ on: 96, off: 0, active: 96 }],
      'x'
    ),
    []
  );
});

test('no events at all is a failure, never a pass', () => {
  const p = checkEvents([], [{ on: 96, off: 0 }], 'row');
  assert.equal(p.length, 1);
  assert.match(p[0], /expected 1 event.*got 0/);
});

test('an extra event is a failure', () => {
  const e = { on: 96, off: 0, overlap: 0, active: 96 };
  assert.equal(checkEvents([e, e], [{ on: 96, off: 0 }], 'row').length, 1);
});

test('no events expected and none seen passes; one seen fails', () => {
  assert.deepEqual(checkEvents([], [], 'row'), []);
  assert.equal(checkEvents([{ on: 0, off: 0, overlap: 0, active: 0 }], [], 'row').length, 1);
});

test('a wrong count names the field and both numbers', () => {
  const p = checkEvents([{ on: 95, off: 0, overlap: 0, active: 95 }], [{ on: 96, off: 0 }], 'row');
  assert.match(p.join(';'), /on: expected 96, got 95/);
});

test('android reconcile log with registered=96 on=0 off=0 passes', () => {
  assert.deepEqual(
    judgeReconcileLog(
      'I WiseTracker: geofence reconcile: stored=150 registered=96 on=0 off=0',
      'android'
    ),
    { problems: [], evidence: 1 }
  );
});

test('android reconcile log with the wrong registered count fails', () => {
  const r = judgeReconcileLog('geofence reconcile: registered=95 on=0 off=0', 'android');
  assert.equal(r.problems.length > 0, true);
});

test('a reconcile line that reports on or off movement fails', () => {
  const r = judgeReconcileLog('geofence reconcile: registered=96 on=3 off=0', 'android');
  assert.equal(r.problems.length > 0, true);
});

test('no reconcile line at all is a failure (no evidence)', () => {
  const r = judgeReconcileLog('unrelated\nlines', 'android');
  assert.equal(r.evidence, 0);
  assert.equal(r.problems.length, 1);
});

test('ios needs owned=19 orphans=0', () => {
  assert.deepEqual(judgeReconcileLog('geofence launch cleanup: owned=19 orphans=0', 'ios'), {
    problems: [],
    evidence: 1,
  });
  assert.equal(judgeReconcileLog('owned=19 orphans=2', 'ios').problems.length > 0, true);
  assert.equal(judgeReconcileLog('nothing', 'ios').problems.length, 1);
});

test('C is 700 m north of A, more than half of the 1000 m proximity radius', () => {
  const north = (coordinates.C.lat - coordinates.A.lat) * 111195;
  assert.equal(MOVED_NORTH_M, 700);
  assert.ok(Math.abs(north - 700) < 1);
  assert.ok(MOVED_NORTH_M > 1000 / 2);
});

test('the transition geofence is one 100 m circle at A that asks for entry and exit', () => {
  const g = transitionGeofence();
  assert.deepEqual(
    [g.latitude, g.longitude, g.radius, g.notifyOnEntry, g.notifyOnExit, g.notifyOnDwell],
    [coordinates.A.lat, coordinates.A.lon, 100, true, true, false]
  );
  assert.equal('loiteringDelay' in g, false);
});

test('a dwell delay turns on notifyOnDwell and sets the loitering delay', () => {
  const g = transitionGeofence({ dwellMs: 15000 });
  assert.equal(g.notifyOnDwell, true);
  assert.equal(g.loiteringDelay, 15000);
});

test('transition kinds name the kind, action and reason and nothing else', () => {
  assert.deepEqual(
    transitionKinds([
      { kind: 'geofence', action: 'ENTER' },
      { kind: 'filter', action: 'EXIT', reason: 'geofence-spurious-exit' },
    ]),
    ['geofence:ENTER', 'filter:EXIT:geofence-spurious-exit']
  );
});

test('a not-runnable row is an Error subclass the runner can tell from a failure', () => {
  const e = new NotRunnable('reason');
  assert.ok(e instanceof Error && e instanceof NotRunnable);
});
