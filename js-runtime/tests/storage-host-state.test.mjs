import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import test from 'node:test';

// This test checks the thin native adapter only. Shared journal/receipts are API-owned and require
// the later actual installed package; never substitute this factory double for integration proof.
globalThis.__nekoriStorageBindingFactory = delegates => Object.freeze({ delegates });
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier === '@nekori/api/react-native/storage') {
      return { url: 'nekori-test:storage-factory', shortCircuit: true };
    }
    return nextResolve(specifier, context);
  },
  load(url, context, nextLoad) {
    if (url === 'nekori-test:storage-factory') {
      return {
        format: 'module',
        source: 'export const createStorageBindings = globalThis.__nekoriStorageBindingFactory;',
        shortCircuit: true,
      };
    }
    return nextLoad(url, context);
  },
});
const { pluginStorageBindings: { delegates } } = await import('../src/plugins/helpers/storage.ts');

test('native snapshot/apply JSON passes through without unwrapping or double encoding hostState', async t => {
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'require');
  const snapshot = JSON.stringify({
    database: { old: 'legacy plain string' }, localStorage: '{}', sessionStorage: '{}',
    hostState: { schemaVersion: 1, active: 'A', until: false },
  });
  const calls = [];
  let acknowledge;
  const pending = new Promise(resolve => { acknowledge = resolve; });
  const native = {
    loadPluginStorage(id) { assert.equal(this, native); calls.push(['load', id]); return Promise.resolve(snapshot); },
    applyPluginStorageMutation(id, json) {
      assert.equal(this, native); calls.push(['apply', id, json]); return pending;
    },
  };
  globalThis.require = path => {
    assert.equal(path, '../../../specs/NativeHostApi');
    return { default: native };
  };
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, 'require', previous);
    else delete globalThis.require;
  });
  assert.equal(await delegates.loadPluginStorage('raw-id'), snapshot);
  const mutations = JSON.stringify([
    { type: 'set', key: 'ordinary', value: '{"created":1,"value":0}' },
    { type: 'hostState', value: null },
  ]);
  const result = delegates.applyPluginStorageMutation('raw-id', mutations);
  assert.equal(result, pending);
  assert.deepEqual(calls, [['load', 'raw-id'], ['apply', 'raw-id', mutations]]);
  acknowledge();
  assert.equal(await result, undefined);
});

test('old snapshots without hostState and native rejection remain unchanged', async t => {
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'require');
  const old = '{"database":{},"localStorage":"{}","sessionStorage":"{}"}';
  const failure = new Error('commit failed');
  globalThis.require = () => ({ default: {
    loadPluginStorage: async () => old,
    applyPluginStorageMutation: async () => { throw failure; },
  } });
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, 'require', previous);
    else delete globalThis.require;
  });
  assert.equal(await delegates.loadPluginStorage('old'), old);
  await assert.rejects(delegates.applyPluginStorageMutation('old', '[]'), error => error === failure);
  assert.deepEqual(Object.keys(delegates).sort(), ['applyPluginStorageMutation', 'loadPluginStorage']);
});
