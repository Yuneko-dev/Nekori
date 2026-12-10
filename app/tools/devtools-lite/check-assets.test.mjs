import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';

const checker = fileURLToPath(new URL('./check-assets.mjs', import.meta.url));
const locale = 'front_end/core/i18n/locales/en-US.json';

for (const [name, mutate, diagnostic] of [
  ['valid distribution', () => {}, /PASS:/],
  ['extra locale outside manifest', put => put(locale.replace('en-US', 'vi'), '{}', false), /vi\.json/],
  ['empty third-party notice with matching digest', put => put('THIRD-PARTY-NOTICES.txt', ''), /THIRD-PARTY-NOTICES/],
  ['packaged device asset', put => put('front_end/emulated_devices/device.png', 'image'), /must not be shipped/],
  ['packaged issue description', put => put('front_end/models/issues_manager/descriptions/example.md', 'issue'), /must not be shipped/],
  ['modified file after hashing', put => put(locale, 'changed', false), /en-US\.json/],
]) {
  test(name, t => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'nekori-dist-'));
    t.after(() => fs.rmSync(dir, {recursive: true, force: true}));
    const files = {};
    const put = (file, contents, listed = true) => {
      const target = path.join(dir, file);
      fs.mkdirSync(path.dirname(target), {recursive: true});
      fs.writeFileSync(target, contents);
      if (listed) files[file] = createHash('sha256').update(contents).digest('hex');
    };
    put(locale, '{}');
    for (const file of ['LICENSE', 'vendor/chobitsu-LICENSE', 'THIRD-PARTY-NOTICES.txt']) put(file, 'license');
    mutate(put);
    fs.writeFileSync(path.join(dir, 'manifest.json'), JSON.stringify({files}));
    const result = spawnSync(process.execPath, [checker, dir], {encoding: 'utf8'});
    assert.ifError(result.error);
    assert.equal(result.status, name === 'valid distribution' ? 0 : 1);
    assert.match(result.stdout + result.stderr, diagnostic);
  });
}
