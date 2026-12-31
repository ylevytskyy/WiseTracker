import {
  GeofenceEventLog,
  TransitionEventLog,
  summarizeGeofenceList,
  summarizeGeofenceStates,
} from '../matrixGeofence';

describe('summarizeGeofenceList', () => {
  it('counts the stored geofences and reports allZero when no entry state or hit is set', () => {
    const list = [
      { identifier: 'x', entryState: 0, hits: 0 },
      { identifier: 'y', entryState: 0, hits: 0 },
    ];
    expect(summarizeGeofenceList(list)).toEqual({ count: 2, allZero: true });
  });

  it('reports allZero false when one is inside', () => {
    const list = [
      { identifier: 'x', entryState: 0, hits: 0 },
      { identifier: 'y', entryState: 1, hits: 0 },
    ];
    expect(summarizeGeofenceList(list)).toEqual({ count: 2, allZero: false });
  });

  it('reports allZero false when one has hits', () => {
    expect(summarizeGeofenceList([{ identifier: 'x', entryState: 0, hits: 3 }])).toEqual({
      count: 1,
      allZero: false,
    });
  });

  it('never returns an identifier or coordinate', () => {
    const out = summarizeGeofenceList([
      { identifier: 'secret-id', entryState: 0, hits: 0, latitude: -20.123, longitude: -30.456 },
    ]);
    expect(JSON.stringify(out)).not.toMatch(/secret-id|20\.123|30\.456/);
  });
});

describe('GeofenceEventLog', () => {
  const on = (...ids: string[]) => ids.map((identifier) => ({ identifier }));

  it('drains nothing when no event arrived', () => {
    expect(new GeofenceEventLog().drain()).toEqual({ events: [] });
  });

  it('reports on, off, overlap and the active-set size per event', () => {
    const log = new GeofenceEventLog();
    log.push({ on: on('a', 'b', 'c'), off: [] });
    log.push({ on: on('d', 'a'), off: ['b', 'a'] });
    expect(log.drain()).toEqual({
      events: [
        { on: 3, off: 0, overlap: 0, active: 3 },
        // active: {a,b,c} minus {b,a} = {c}, plus {d,a} = {c,d,a}
        { on: 2, off: 2, overlap: 1, active: 3 },
      ],
    });
  });

  it('empties the buffer on drain but keeps the active set for the next event', () => {
    const log = new GeofenceEventLog();
    log.push({ on: on('a', 'b'), off: [] });
    log.drain();
    expect(log.drain()).toEqual({ events: [] });
    log.push({ on: [], off: ['a'] });
    expect(log.drain()).toEqual({ events: [{ on: 0, off: 1, overlap: 0, active: 1 }] });
  });

  it('reports an empty event as zeros with the active set cleared by its off list', () => {
    const log = new GeofenceEventLog();
    log.push({ on: on('a'), off: [] });
    log.push({ on: [], off: ['a'] });
    expect(log.drain().events[1]).toEqual({ on: 0, off: 1, overlap: 0, active: 0 });
  });

  it('survives a malformed event without throwing', () => {
    const log = new GeofenceEventLog();
    log.push({} as never);
    expect(log.drain()).toEqual({ events: [{ on: 0, off: 0, overlap: 0, active: 0 }] });
  });

  it('never returns identifiers', () => {
    const log = new GeofenceEventLog();
    log.push({ on: on('secret-id'), off: [] });
    expect(JSON.stringify(log.drain())).not.toContain('secret-id');
  });
});

describe('summarizeGeofenceStates', () => {
  it('counts the geofences inside and the hits', () => {
    expect(
      summarizeGeofenceStates([
        { entryState: 1, hits: 2 },
        { entryState: 0, hits: 1 },
        { entryState: 1, hits: 0 },
      ])
    ).toEqual({ inside: 2, hits: 3 });
  });

  it('is zero for an empty list and ignores missing fields', () => {
    expect(summarizeGeofenceStates([])).toEqual({ inside: 0, hits: 0 });
    expect(summarizeGeofenceStates([{}])).toEqual({ inside: 0, hits: 0 });
  });
});

describe('TransitionEventLog', () => {
  it('drains nothing when no event arrived', () => {
    expect(new TransitionEventLog().drain()).toEqual({ events: [] });
  });

  it('keeps the order of geofence events and geofence rejections as kind and action or reason only', () => {
    const log = new TransitionEventLog();
    log.pushGeofence({
      identifier: 'secret-id',
      action: 'ENTER',
      location: { coords: { latitude: -20.123 } },
    });
    log.pushFilter({
      identifier: 'secret-id',
      action: 'EXIT',
      reason: 'geofence-spurious-exit',
      location: { coords: { latitude: -20.123 } },
    });
    log.pushGeofence({ action: 'DWELL' });
    const out = log.drain();
    expect(out).toEqual({
      events: [
        { kind: 'geofence', action: 'ENTER' },
        { kind: 'filter', action: 'EXIT', reason: 'geofence-spurious-exit' },
        { kind: 'geofence', action: 'DWELL' },
      ],
    });
    expect(JSON.stringify(out)).not.toMatch(/secret-id|20\.123/);
    expect(log.drain()).toEqual({ events: [] });
  });

  it('ignores a filter event that is not a geofence rejection', () => {
    const log = new TransitionEventLog();
    log.pushFilter({ reason: 'accuracy', accuracy: 900 });
    expect(log.drain()).toEqual({ events: [] });
  });

  it('maps an unknown action or reason to a fixed word instead of echoing it', () => {
    const log = new TransitionEventLog();
    log.pushGeofence({ action: 'weird\nvalue' });
    log.pushFilter({ action: 'ENTER', reason: 'geofence-x y' });
    expect(log.drain()).toEqual({
      events: [
        { kind: 'geofence', action: 'OTHER' },
        { kind: 'filter', action: 'ENTER', reason: 'other' },
      ],
    });
  });
});
