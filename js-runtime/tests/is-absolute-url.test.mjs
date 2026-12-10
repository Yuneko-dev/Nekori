import test from 'node:test';
import assert from 'node:assert/strict';
import { isUrlAbsolute } from '../src/plugins/helpers/isAbsoluteUrl.ts';

test('plugin URL classification distinguishes network references from opaque chapter paths', () => {
  for (const path of ['//cdn.example/book', 'https://source.example/chapter#part']) {
    assert.equal(isUrlAbsolute(path), true, path);
  }
  for (const path of ['', '/series/book.1', 'series/https://source.example/book', 'http://localhost/book', 'series.part://chapter']) {
    assert.equal(isUrlAbsolute(path), false, path);
  }
});
