import test from 'node:test';
import assert from 'node:assert/strict';
import { withholdSeed } from './http-matrix-guard.mjs';

test('a line without the seed passes through unchanged', () => {
  assert.deepEqual(withholdSeed('FAIL row: expected 1, got 2', 'abc123'), {
    text: 'FAIL row: expected 1, got 2',
    leaked: false,
  });
});

test('a line holding the seed is withheld and flagged', () => {
  const out = withholdSeed('got "wtm-abc123-p-new"', 'abc123');
  assert.equal(out.leaked, true);
  assert.equal(out.text.includes('abc123'), false);
});

test('an empty seed never flags anything', () => {
  assert.deepEqual(withholdSeed('anything', ''), { text: 'anything', leaked: false });
});
