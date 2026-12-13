import assert from 'node:assert/strict';
import test from 'node:test';
import { pluginStorageBindings } from '../src/plugins/helpers/storage.ts';

const {
  flush: flushPluginStorage, hydrate: hydratePluginStorage, remove: removePluginStorageContext,
  setWebStorage: setPluginWebStorage, module: storageModule,
} = pluginStorageBindings;

test('plugin storage hydrates legacy values and retries writes in order', async (t) => {
  const batches = [];
  const host = {
    async loadPluginStorage(id) {
      assert.equal(id, 'plugin');
      return JSON.stringify({
        database: { old: 'legacy', stale: '{"created":1,"expires":2,"value":"expired"}' },
        localStorage: '{"visits":2}', sessionStorage: 'invalid',
      });
    },
    async applyPluginStorageMutation(id, payload) {
      assert.equal(id, 'plugin');
      batches.push(JSON.parse(payload));
      if (batches.length === 1) throw new Error('offline');
    },
  };
  const original = Object.getOwnPropertyDescriptor(globalThis, 'require');
  globalThis.require = (path) => {
    assert.equal(path, '../../../specs/NativeHostApi');
    return { default: host };
  };
  t.after(() => {
    if (original) Object.defineProperty(globalThis, 'require', original);
    else delete globalThis.require;
  });
  const key = 'storage';
  t.after(() => removePluginStorageContext(key));
  await hydratePluginStorage('plugin', key);
  const { storage, localStorage, sessionStorage } = storageModule(key);
  assert.deepEqual(storage.get('old', true), { created: new Date(0), value: 'legacy' });
  assert.deepEqual(localStorage.get(), { visits: '2' });
  assert.deepEqual(sessionStorage.get(), {});
  assert.equal(storage.get('stale'), undefined);
  storage.set('answer', 42);
  await assert.rejects(flushPluginStorage(key), /offline/);
  storage.set('old', null);
  await flushPluginStorage(key);
  assert.deepEqual(batches[1], [...batches[0], { type: 'delete', key: 'old' }]);
  assert.deepEqual(batches[0][0], { type: 'delete', key: 'stale' });
  assert.equal(JSON.parse(batches[0][1].value).value, 42);
  assert.deepEqual(storage.getAllKeys(), ['answer']);
  await flushPluginStorage(key);
  assert.equal(batches.length, 2);
  await setPluginWebStorage(key, { theme: 'dark' }, {});
  assert.deepEqual(localStorage.get(), { theme: 'dark' });
  assert.equal(batches.length, 2); // Journal stages the mutation until the host operation commits.
  await flushPluginStorage(key);
  assert.deepEqual(batches[2], [{ type: 'webStorage', localStorage: '{"theme":"dark"}', sessionStorage: '{}' }]);
  removePluginStorageContext(key);
  assert.throws(() => storageModule(key), /not hydrated/);
});
