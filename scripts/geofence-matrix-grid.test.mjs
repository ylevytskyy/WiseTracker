import test from 'node:test';
import assert from 'node:assert/strict';
import { gridGeofences } from './geofence-matrix-grid.mjs';

const M_PER_DEG_LAT = 111195; // mean earth radius 6371 km: independent reference
const spec = (prefix, rows = 10, cols = 10) => ({
  rows,
  cols,
  spacingM: 100,
  radius: 50,
  centre: { lat: -20, lon: -30 },
  prefix,
});
const grid = gridGeofences(spec('a'));

test('makes rows x cols geofences with distinct identifiers and the given radius', () => {
  assert.equal(grid.length, 100);
  assert.equal(new Set(grid.map((g) => g.identifier)).size, 100);
  assert.ok(grid.every((g) => g.radius === 50));
});

test('different prefixes give distinct identifiers', () => {
  assert.notEqual(gridGeofences(spec('b', 1, 1))[0].identifier, grid[0].identifier);
});

test('neighbours are spacingM apart north-south and the grid is centred', () => {
  const lats = [...new Set(grid.map((g) => g.latitude))].sort((x, y) => x - y);
  assert.equal(lats.length, 10);
  assert.ok(Math.abs((lats[1] - lats[0]) * M_PER_DEG_LAT - 100) < 0.5);
  assert.ok(Math.abs((lats[0] + lats[9]) / 2 - -20) < 1e-9);
});

test('neighbours are spacingM apart east-west, scaled by cos(latitude)', () => {
  const lons = [...new Set(grid.map((g) => g.longitude))].sort((x, y) => x - y);
  const m = (lons[1] - lons[0]) * M_PER_DEG_LAT * Math.cos((20 * Math.PI) / 180);
  assert.ok(Math.abs(m - 100) < 0.5);
  assert.ok(Math.abs((lons[0] + lons[9]) / 2 - -30) < 1e-9);
});

test('entry and exit notifications are on', () => {
  assert.equal(grid[0].notifyOnEntry, true);
  assert.equal(grid[0].notifyOnExit, true);
});
