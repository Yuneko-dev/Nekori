import { copyFile, mkdir, readFile, stat } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';

const root = fileURLToPath(new URL('../../../', import.meta.url));
const resolveAsset = name => fileURLToPath(import.meta.resolve('@nekori/reader/' + name));
const { values } = parseArgs({
  options: { 'android-assets': { type: 'string' }, metafile: { type: 'string' } },
});
function output(file) {
  const full = path.resolve(file);
  const relative = path.relative(root, full);
  if (!relative || relative.startsWith('..') || path.isAbsolute(relative))
    throw new Error('Reader output must stay within the Android checkout');
  return full;
}
const destination = output(path.join(values['android-assets'] ?? 'dist', 'novel-reader'));
const metafile = output(values.metafile ?? 'dist/reader-metafile.json');

// Native code already ships these large vendor files. Refuse a mixed reader release.
for (const [name, native] of [
  ['hls.min.js', 'app/src/main/assets/novel-reader/hls.min.js'],
  ['videojs.min.js', 'app/src/main/assets/novel-reader/videojs.min.js'],
  ['shipped-libraries.json', 'app/tools/videojs-bundle/shipped-libraries.json'],
]) {
  const packaged = await readFile(resolveAsset('vendor/' + name));
  if (!packaged.equals(await readFile(path.join(root, native))))
    throw new Error('Android and @nekori/reader disagree on ' + name);
}

const outputs = [
  ['reader.js', 'reader.js'],
  ['download.js', 'download.js'],
  ['skeleton.js', 'skeleton.js'],
  ['styles.css', 'reader.css'],
  ['skeleton.css', 'skeleton.css'],
].map(([name, target]) => [resolveAsset(name), path.join(destination, target)]);
outputs.push([resolveAsset('metafile.json'), metafile]);
for (const [source] of outputs) {
  const file = await stat(source);
  if (!file.isFile() || !file.size) throw new Error('Invalid reader asset: ' + source);
}
await mkdir(destination, { recursive: true });
await mkdir(path.dirname(metafile), { recursive: true });
await Promise.all(outputs.map(([source, target]) => copyFile(source, target)));
