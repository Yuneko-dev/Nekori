import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, readFileSync } from 'node:fs';

// Run in the consuming package, before Gradle reads anything from node_modules.
const read = file => readFileSync(file, 'utf8');
const json = file => JSON.parse(read(file));
const offline = process.argv.includes('--offline');

function install(command, ...args) {
  if (offline) args.push('--offline');
  if (process.platform === 'win32') {
    execFileSync('cmd.exe', ['/d', '/c', command, ...args], { stdio: 'inherit' });
  } else {
    execFileSync(command, args, { stdio: 'inherit' });
  }
}

function ensureApi() {
  const spec = json('package.json').dependencies['@nekori/api'];
  const sha = /^git\+https:\/\/github\.com\/Yuneko-dev\/NekoriAPI\.git#([a-f0-9]{40})&path:\/packages\/api$/.exec(spec)?.[1];
  const matches = file => {
    if (!existsSync(file)) return false;
    const entry = read(file).match(/'@nekori\/api':\s+specifier: (\S+)\s+version: (\S+)/);
    return entry?.[1] === spec && entry[2].includes('/' + sha + '#path:/packages/api');
  };
  if (!sha || !matches('pnpm-lock.yaml'))
    throw new Error('NekoriAPI pin disagrees with js-runtime/pnpm-lock.yaml.');

  const api = 'node_modules/@nekori/api';
  if (existsSync(api + '/.nekori-local-api.json')) {
    if (process.env.CI) throw new Error('Local NekoriAPI snapshot in CI.');
    console.warn('Using the explicit use-local-api.mjs snapshot. Release pin unchanged.');
    return;
  }
  const installed = () => matches('node_modules/.pnpm/lock.yaml') &&
    existsSync(api + '/src/index.ts') && existsSync(api + '/dist/index.js') &&
    existsSync('node_modules/@react-native/gradle-plugin/package.json');
  if (installed()) return;
  console.log('Installing NekoriAPI at ' + sha);
  install('pnpm', 'install', '--frozen-lockfile');
  if (!installed())
    throw new Error('Incomplete NekoriAPI at ' + sha + '. Move js-runtime/node_modules/@nekori/api aside and retry.');
}

function ensureReader() {
  const spec = json('package.json').dependencies['@nekori/reader'];
  const sha = /^file:\.reader\/([a-f0-9]{40})\.tgz$/.exec(spec)?.[1];
  const reader = 'node_modules/@nekori/reader';
  const { packages } = json('package-lock.json');
  const lock = packages[reader];
  if (!sha || packages[''].dependencies['@nekori/reader'] !== spec ||
      lock?.resolved !== spec || !lock.integrity)
    throw new Error('NekoriReader pin disagrees with reader-runtime/package-lock.json.');
  const installed = () => {
    const file = 'node_modules/.package-lock.json';
    const pkg = existsSync(file) && json(file).packages[reader];
    return pkg?.resolved === spec && pkg.integrity === lock.integrity &&
      existsSync(reader + '/dist/assets/reader.js');
  };
  if (installed()) return;
  console.log('Installing NekoriReader at ' + sha);
  const archive = spec.slice('file:'.length);
  if (existsSync(archive) &&
      'sha512-' + createHash('sha512').update(readFileSync(archive)).digest('base64') === lock.integrity) {
    install('npm', 'ci', '--ignore-scripts');
  } else {
    if (offline) throw new Error('Missing pinned reader archive. Run Gradle once online.');
    install('npm', 'run', 'setup');
  }
  if (!installed()) throw new Error('Failed to install NekoriReader at ' + sha);
}

if (process.argv[2] === 'api') ensureApi();
else if (process.argv[2] === 'reader') ensureReader();
else throw new Error('Expected api or reader');
