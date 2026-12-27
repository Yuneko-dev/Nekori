import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import {
  copyFileSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const ensure = fileURLToPath(
  new URL('../../scripts/ensure-nekori.mjs', import.meta.url),
);
for (const [key, host, lock] of [
  ['api', '../', 'pnpm-lock.yaml'],
  ['reader', '../../app/tools/reader-runtime/', 'package-lock.json'],
]) {
  test(`Gradle refuses an unlocked Nekori ${key} pin before installing`, t => {
    const cwd = mkdtempSync(join(tmpdir(), 'nekori-pin-'));
    t.after(() => rmSync(cwd, { recursive: true, force: true }));
    const root = new URL(host, import.meta.url);
    const manifest = JSON.parse(
      readFileSync(new URL('package.json', root), 'utf8'),
    );
    const name = '@nekori/' + key;
    manifest.dependencies[name] = manifest.dependencies[name].replace(
      /[a-f0-9]{40}/,
      '0'.repeat(40),
    );
    writeFileSync(join(cwd, 'package.json'), JSON.stringify(manifest));
    copyFileSync(new URL(lock, root), join(cwd, lock));
    const result = spawnSync(process.execPath, [ensure, key, '--offline'], {
      cwd,
      encoding: 'utf8',
    });
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, /pin disagrees/);
    assert.equal(result.stdout, '');
  });
}
