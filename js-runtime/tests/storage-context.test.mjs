import assert from 'node:assert/strict';
import test from 'node:test';
import { pluginStorageBindings } from '../src/plugins/helpers/storage.ts';

const {
  flush: flushPluginStorage, get: getPluginStorageValue, hydrate: hydratePluginStorage,
  remove: removePluginStorageContext, set: setPluginStorageValue, module: storageModule,
} = pluginStorageBindings;

test('inspection and production contexts for the same plugin keep independent pending writes', async (t) => {
  const batches = [];
  const host = {
    async loadPluginStorage() {
      return JSON.stringify({ database: {}, localStorage: '{}', sessionStorage: '{}' });
    },
    async applyPluginStorageMutation(id, payload) {
      batches.push([id, JSON.parse(payload)]);
    },
  };
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'require');
  globalThis.require = () => ({ default: host });
  const live = 'fixture';
  const candidate = 'inspect:fixture';
  t.after(() => {
    for (const key of [live, candidate]) removePluginStorageContext(key);
    if (previous) Object.defineProperty(globalThis, 'require', previous);
    else delete globalThis.require;
  });

  await hydratePluginStorage(live, live);
  await hydratePluginStorage(live, candidate);
  const draft = storageModule(candidate).storage;
  draft.set('setting', 'candidate');
  await setPluginStorageValue(live, 'setting', 'installed');
  assert.equal(getPluginStorageValue(candidate, 'setting'), 'candidate');
  draft.clearAll();
  removePluginStorageContext(candidate);
  await flushPluginStorage(candidate);
  assert.equal(getPluginStorageValue(live, 'setting'), 'installed');
  assert.equal(batches.length, 1);
  const [[owner, mutations]] = batches;
  assert.equal(owner, live);
  assert.equal(mutations.length, 1);
  assert.equal(mutations[0].key, 'setting');
  assert.equal(JSON.parse(mutations[0].value).value, 'installed');
});

test('a dated value expires exactly at its deadline and is deleted only once', async (t) => {
  const mutations = [];
  const host = {
    async loadPluginStorage() {
      return JSON.stringify({ database: {}, localStorage: '{}', sessionStorage: '{}' });
    },
    async applyPluginStorageMutation(id, payload) {
      mutations.push(...JSON.parse(payload));
    },
  };
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'require');
  globalThis.require = () => ({ default: host });
  t.after(() => {
    removePluginStorageContext('ttl');
    if (previous) Object.defineProperty(globalThis, 'require', previous);
    else delete globalThis.require;
  });
  let now = 100;
  t.mock.method(Date, 'now', () => now);
  await hydratePluginStorage('ttl', 'ttl');
  const { storage } = storageModule('ttl');
  storage.set('token', false, new Date(102));
  now = 101;
  assert.deepEqual(storage.get('token', true), {
    created: new Date(100), expires: new Date(102), value: false,
  });
  now = 102;
  assert.equal(storage.get('token'), undefined);
  assert.equal(storage.get('token'), undefined);
  await flushPluginStorage('ttl');
  assert.deepEqual(mutations.map(m => [m.type, m.key]), [['set', 'token'], ['delete', 'token']]);
});
