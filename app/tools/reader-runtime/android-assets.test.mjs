import { strict as assert } from 'node:assert';
import { spawnSync } from 'node:child_process';
import { readFile } from 'node:fs/promises';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const host = fileURLToPath(new URL('.', import.meta.url));
const run = (...args) => spawnSync(process.execPath, ['build.mjs', ...args], { cwd: host, encoding: 'utf8' });
const packaged = name => readFile(new URL(import.meta.resolve('@nekori/reader/' + name)));

test('Android packages the shared reader without rebuilding the web bundles', async () => {
  const result = run('--android-assets', 'dist/check/assets', '--metafile', 'dist/check/metafile.json');
  assert.equal(result.status, 0, result.stderr);
  for (const name of ['reader.js', 'skeleton.js', 'download.js', 'skeleton.css', 'reader.css']) {
    const copy = await readFile(new URL('dist/check/assets/novel-reader/' + name, import.meta.url));
    assert.ok(copy.length > 0);
    assert.ok(copy.equals(await packaged(name === 'reader.css' ? 'styles.css' : name)), name);
  }
  const metafile = await readFile(new URL('dist/check/metafile.json', import.meta.url));
  assert.ok(metafile.equals(await packaged('metafile.json')));
  const modules = Object.keys(JSON.parse(metafile).inputs).filter(input => input.startsWith('node_modules/'));
  assert.ok(modules.some(input => input.startsWith('node_modules/vanjs-core/')));
  for (const source of modules) await readFile(new URL(source, import.meta.url));
});

test('rejects asset destinations outside the Android checkout', () => {
  const rejected = run('--android-assets', '../../../..');
  assert.notEqual(rejected.status, 0);
  assert.match(rejected.stderr, /stay within the Android checkout/);
});
