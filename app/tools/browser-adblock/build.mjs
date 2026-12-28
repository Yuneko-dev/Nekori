import { execFileSync, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { copyFileSync, mkdirSync, readFileSync, rmSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { writeNotices } from './write-notices.mjs';

const root = fileURLToPath(new URL('.', import.meta.url));
const { values } = parseArgs({ options: {
  ndk: { type: 'string' }, abis: { type: 'string' }, jni: { type: 'string' },
  assets: { type: 'string' }, target: { type: 'string' }, offline: { type: 'boolean' },
} });
for (const key of ['ndk', 'abis', 'jni', 'assets', 'target']) {
  if (!values[key]) throw new Error(`Missing --${key}`);
}
const targets = {
  'armeabi-v7a': ['armv7-linux-androideabi', 'armv7a-linux-androideabi'],
  'arm64-v8a': ['aarch64-linux-android', 'aarch64-linux-android'],
  x86_64: ['x86_64-linux-android', 'x86_64-linux-android'],
};
const host = { win32: 'windows-x86_64', linux: 'linux-x86_64', darwin: 'darwin-x86_64' }[process.platform];
if (!host) throw new Error(`Unsupported NDK host ${process.platform}`);
const toolchain = path.join(values.ndk, 'toolchains/llvm/prebuilt', host, 'bin');
const lock = JSON.parse(readFileSync(path.join(root, 'lists.lock.json'), 'utf8'));
for (const list of lock.lists) {
  const bytes = readFileSync(path.join(root, '../../src/main/assets/browser-adblock', list.file));
  if (createHash('sha256').update(bytes).digest('hex') !== list.sha256) {
    throw new Error(`Filter snapshot hash mismatch: ${list.file}`);
  }
}
const selectedAbis = values.abis.split(',');
for (const abi of selectedAbis) {
  if (!targets[abi]) throw new Error(`Unsupported Browser ABI: ${abi}`);
}
// Cargo's --offline does not cover rustup. Keep toolchain selection local to this build,
// including the cargo metadata call that generates license notices.
if (values.offline) process.env.RUSTUP_AUTO_INSTALL = '0';
const windowsGnu = process.platform === 'win32' && !process.env.RUSTUP_TOOLCHAIN;
if (windowsGnu) {
  // Rust build scripts run on the host. The GNU host includes its own linker.
  const pin = readFileSync(path.join(root, 'rust-toolchain.toml'), 'utf8');
  const channel = pin.match(/^channel\s*=\s*"([^"]+)"/m)?.[1];
  if (!channel) throw new Error('Missing channel in rust-toolchain.toml');
  process.env.RUSTUP_TOOLCHAIN = `${channel}-x86_64-pc-windows-gnu`;
}
const env = { ...process.env, CARGO_TARGET_DIR: path.resolve(values.target) };
// A narrower reactNativeArchitectures override must not retain a previous build's SOs.
for (const abi of Object.keys(targets).filter(abi => !selectedAbis.includes(abi))) {
  rmSync(path.join(values.jni, abi, 'libnekori_adblock.so'), { force: true });
}
// License metadata includes target/host-only crates too. Populate the entire lockfile
// cache before its offline read, including on a fresh Linux Android build.
const fetch = spawnSync('cargo', ['fetch', '--locked', ...(values.offline ? ['--offline'] : [])], {
  cwd: root, env, stdio: 'inherit',
});
if (fetch.error) throw fetch.error;
if (fetch.status !== 0) throw new Error(`Cargo fetch failed: ${fetch.status}`);
// The cargo proxy has now provisioned the host. RUSTUP_TOOLCHAIN bypasses the TOML targets.
if (windowsGnu && process.env.RUSTUP_AUTO_INSTALL !== '0') {
  execFileSync('rustup', ['target', 'add', ...selectedAbis.map(abi => targets[abi][0])], {
    cwd: root, stdio: 'inherit',
  });
}
for (const abi of selectedAbis) {
  const [triple, clangTriple] = targets[abi];
  const key = triple.toUpperCase().replaceAll('-', '_');
  // Invoke clang.exe directly: no .cmd launcher, shell quoting or cargo-ndk dependency.
  env[`CARGO_TARGET_${key}_LINKER`] = path.join(toolchain, process.platform === 'win32' ? 'clang.exe' : 'clang');
  env[`CARGO_TARGET_${key}_RUSTFLAGS`] = `-C link-arg=--target=${clangTriple}26 -C link-arg=-Wl,-z,max-page-size=16384`;
  const args = ['build', '--locked', '--release', '--target', triple];
  if (values.offline) args.push('--offline');
  const result = spawnSync('cargo', args, { cwd: root, env, stdio: 'inherit' });
  if (result.error) throw result.error;
  if (result.status !== 0) throw new Error(`Cargo failed for ${abi}: ${result.status}`);
  const destination = path.join(values.jni, abi);
  mkdirSync(destination, { recursive: true });
  copyFileSync(path.join(values.target, triple, 'release/libnekori_adblock.so'), path.join(destination, 'libnekori_adblock.so'));
}
writeNotices(root, values.assets);
