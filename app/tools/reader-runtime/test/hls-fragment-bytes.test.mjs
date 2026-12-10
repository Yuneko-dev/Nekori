import test from 'node:test';
import assert from 'node:assert/strict';
import { boxType, sameBytes, toBytes } from '../src/media/hls-fragment-bytes.ts';

test('fragment comparison and MP4 detection respect typed-array view boundaries', () => {
  const fragment = Uint8Array.of(99, 0, 0, 0, 8, 109, 111, 111, 102, 99).subarray(1, 9);
  const copy = toBytes(fragment.slice().buffer);
  assert.equal(boxType(toBytes(fragment)), 'moof');
  assert.equal(sameBytes(fragment, copy), true);
  copy[7]++;
  assert.equal(sameBytes(fragment, copy), false);
  assert.equal(sameBytes(fragment, fragment.subarray(1)), false);
  assert.equal(sameBytes(undefined, null), false);
});
