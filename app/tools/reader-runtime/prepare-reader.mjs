import { execFileSync } from 'node:child_process';
import { copyFile, mkdir, mkdtemp, readFile, realpath, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

// GitHub source archives omit the built reader. Pack exactly the commit named
// by the dependency; npm ci then validates the tarball against package-lock.
const host = fileURLToPath(new URL('.', import.meta.url));
const manifest = JSON.parse(await readFile(path.join(host, 'package.json'), 'utf8'));
const spec = manifest.dependencies['@nekori/reader'];
const sha = /^file:\.reader\/([\da-f]{40})\.tgz$/.exec(spec)?.[1];
if (!sha || !process.env.npm_execpath) throw new Error('Expected a pinned reader; use npm run setup');

const base = await realpath(tmpdir());
const cwd = await mkdtemp(path.join(base, 'nekori-reader-'));
const git = (...args) => execFileSync('git', args, { cwd, encoding: 'utf8' }).trim();
const npm = (...args) => execFileSync(process.execPath, [process.env.npm_execpath, ...args], {
  cwd,
  stdio: 'inherit',
});
try {
  git('init', '--quiet');
  git('fetch', '--no-tags', '--depth=1', 'https://github.com/Yuneko-dev/NekoriReader.git', sha);
  git('checkout', '--quiet', '--detach', 'FETCH_HEAD');
  if (git('rev-parse', 'HEAD') !== sha) throw new Error('Unexpected reader revision');
  npm('ci', '--ignore-scripts');
  npm('run', 'build');
  npm('pack', '--ignore-scripts', '--silent');
  const { version } = JSON.parse(await readFile(path.join(cwd, 'package.json'), 'utf8'));
  const destination = path.join(host, spec.slice('file:'.length));
  await mkdir(path.dirname(destination), { recursive: true });
  await copyFile(path.join(cwd, 'nekori-reader-' + version + '.tgz'), destination);
} finally {
  if (await realpath(cwd) === cwd && path.dirname(cwd) === base)
    await rm(cwd, { recursive: true, force: true });
}
