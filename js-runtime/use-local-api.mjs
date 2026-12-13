import {
  cpSync,
  existsSync,
  readFileSync,
  realpathSync,
  renameSync,
  writeFileSync,
} from 'node:fs';
import { dirname, isAbsolute, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

// Explicit development snapshot; package.json and the immutable release lock remain unchanged.
const runtime = dirname(fileURLToPath(import.meta.url));
const source = resolve(process.argv[2] ?? '');
const target = realpathSync(join(runtime, 'node_modules/@nekori/api'));
const packageRelative = relative(realpathSync(runtime), target);
if (isAbsolute(packageRelative) || packageRelative.startsWith('..'))
  throw new Error(
    'Installed package must resolve inside this runtime workspace',
  );
const manifest = JSON.parse(readFileSync(join(source, 'package.json'), 'utf8'));
if (
  manifest.name !== '@nekori/api' ||
  !existsSync(join(source, 'dist/index.js'))
)
  throw new Error('Pass the built NekoriAPI/packages/api directory');
if (source === target)
  throw new Error('Source must be a separate API checkout');
for (const entry of [
  'src',
  'dist',
  'package.json',
  'react-native-platform.json',
]) {
  const destination = join(target, entry);
  const temporary = destination + '.nekori-local';
  // Remove the old entry through a validated package-local path before rename, never mutate store hardlinks.
  const { rmSync } = await import('node:fs');
  if (
    !temporary.startsWith(target + '/') &&
    !temporary.startsWith(target + '\\')
  )
    throw new Error('Invalid destination');
  rmSync(temporary, { recursive: true, force: true });
  cpSync(join(source, entry), temporary, { recursive: true });
  rmSync(destination, { recursive: true, force: true });
  renameSync(temporary, destination);
}
writeFileSync(
  join(target, '.nekori-local-api.json'),
  JSON.stringify({ source, builtAt: new Date().toISOString() }),
);
console.log('Installed explicit local API snapshot:', source);
console.log(
  'Release Git pin and lockfile are unchanged; reinstall dependencies to restore them.',
);
