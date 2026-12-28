import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';

// Ship the exact registry package notices, including license alternatives and NOTICE files.
// Metadata also includes build/target-only dependencies: extra attribution is intentional.
export function writeNotices(root, assets) {
  const result = spawnSync('cargo', ['metadata', '--locked', '--offline', '--format-version=1'], {
    cwd: root, encoding: 'utf8', maxBuffer: 16 * 1024 * 1024,
  });
  if (result.error) throw result.error;
  if (result.status !== 0) throw new Error(result.stderr);
  const packages = JSON.parse(result.stdout).packages.filter(pkg => pkg.source);
  const notices = packages.sort((a, b) => a.name.localeCompare(b.name)).map(pkg => {
    const directory = path.dirname(pkg.manifest_path);
    const files = readdirSync(directory, { withFileTypes: true })
      .filter(entry => entry.isFile() && /^(licen[cs]e|copying|copyright|notice|unlicense)/i.test(entry.name))
      .map(entry => entry.name).sort();
    const vendored = path.join(root, 'license-notices', `${pkg.name}-${pkg.version}.txt`);
    const extra = existsSync(vendored) ? [`--- Upstream license omitted from crate archive ---\n${readFileSync(vendored, 'utf8')}`] : [];
    if (!files.length && !extra.length) throw new Error(`Missing license text: ${pkg.name} ${pkg.version}`);
    return [`${pkg.name} ${pkg.version}`, `License: ${pkg.license ?? pkg.license_file}`,
      `Authors: ${pkg.authors.join(', ')}`,
      `Source: ${pkg.repository ?? `https://crates.io/crates/${pkg.name}/${pkg.version}`}`,
      ...files.map(file => `--- ${file} ---\n${readFileSync(path.join(directory, file), 'utf8')}`), ...extra].join('\n');
  });
  const destination = path.join(assets, 'browser-adblock');
  mkdirSync(destination, { recursive: true });
  writeFileSync(path.join(destination, 'RUST-NOTICES.txt'), notices.join('\n\n========================================\n\n'));
}
