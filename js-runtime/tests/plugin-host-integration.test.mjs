import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import { test } from 'node:test';
import { setImmediate as tick } from 'node:timers/promises';

// Exercise src/index.ts -> command bridge -> installed SDK & real RN adapters.
// Only the native platform surfaces and the external network are replaced.
test(
  'Android host loads one production generation, not the inspection copy',
  { timeout: 10000 },
  async t => {
    const events = [],
      cookies = [],
      requests = [],
      pending = new Map();
    const stores = new Map();
    const store = id => {
      if (!stores.has(id))
        stores.set(id, {
          database: {},
          localStorage: '{}',
          sessionStorage: '{}',
        });
      return stores.get(id);
    };
    let seq = 0,
      dispatch,
      start;
    let signalReady;
    const bridgeReady = new Promise(resolve => {
      signalReady = resolve;
    });
    const host = {
      getUserAgent: () => 'Nekori-Android-bridge-test',
      loadPluginStorage: async id => JSON.stringify(store(id)),
      applyPluginStorageMutation: async (id, wire) => {
        const db = store(id);
        for (const entry of JSON.parse(wire)) {
          if (entry.type === 'hostState') db.hostState = entry.value;
          if (entry.type === 'webStorage') {
            db.localStorage = entry.localStorage;
            db.sessionStorage = entry.sessionStorage;
          }
          if (entry.type === 'set') db.database[entry.key] = entry.value;
        }
      },
      onCommand(consume) {
        dispatch = consume;
      },
      ready() {
        signalReady();
      },
      resolve(id, value) {
        pending.get(id).resolve(JSON.parse(value));
        pending.delete(id);
      },
      reject(id, message, stack) {
        pending.get(id).reject(Object.assign(new Error(message), { stack }));
        pending.delete(id);
      },
    };
    const registry = {
      registerHeadlessTask(name, task) {
        assert.equal(name, 'NekoriJsRuntime');
        start = task();
      },
    };
    const cookie = {
      async getAsArray(url) {
        cookies.push(url);
        return [];
      },
    };
    const matched = [];
    const platform = { registry, cookie, events, matched };
    const requireNative = path => {
      assert.ok(path.endsWith('/specs/NativeHostApi'));
      return { default: host };
    };
    const oldRequire = Object.getOwnPropertyDescriptor(globalThis, 'require');
    const oldCrypto = Object.getOwnPropertyDescriptor(globalThis, 'crypto');
    Object.defineProperty(globalThis, 'crypto', {
      configurable: true,
      writable: true,
      value: {},
    });
    globalThis.require = requireNative;
    globalThis.__nekoriBridgeTest = platform;
    t.mock.method(globalThis, 'fetch', async (url, init) => {
      const request = new Request(url, init);
      requests.push({
        url: request.url,
        method: request.method,
        body: await request.text(),
        contentType: request.headers.get('Content-Type'),
        hasSignal: init?.signal instanceof AbortSignal,
      });
      return new Response('ok');
    });
    const hooks = registerHooks({
      resolve(name, context, next) {
        if (name === 'react-native-nitro-buffer')
          return next('node:buffer', context);
        if (name === 'react-native-quick-crypto')
          return next('node:crypto', context);
        // Node supplies its own URL; the RN polyfill and bundle startup are exercised on-device
        // by JsRuntimeUrlTest, not by replacing Node's globals in this bridge test.
        if (
          name === 'react-native/setup-env' ||
          name === 'react-native-url-polyfill/auto'
        )
          return { url: 'data:text/javascript,export{}', shortCircuit: true };
        if (name.endsWith('/ReactNative/AppRegistry'))
          return {
            url: 'data:text/javascript,export const AppRegistry=globalThis.__nekoriBridgeTest.registry',
            shortCircuit: true,
          };
        if (name.endsWith('/specs/NativeCookieManager'))
          return {
            url: 'data:text/javascript,export default globalThis.__nekoriBridgeTest.cookie',
            shortCircuit: true,
          };
        return next(name, context);
      },
    });
    t.after(() => {
      hooks.deregister();
      if (oldRequire) Object.defineProperty(globalThis, 'require', oldRequire);
      else delete globalThis.require;
      if (oldCrypto) Object.defineProperty(globalThis, 'crypto', oldCrypto);
      else delete globalThis.crypto;
      delete globalThis.__nekoriBridgeTest;
    });
    await import('../src/index.ts');
    void start();
    await bridgeReady;
    const call = (method, fields = {}, sessionId) =>
      new Promise((resolve, reject) => {
        const id = String(++seq);
        pending.set(id, { resolve, reject });
        dispatch({
          kind: 'invoke',
          id,
          method,
          args: JSON.stringify({ id: 'sample', key: 'sample', ...fields }),
          sessionId,
        });
      });
    const source = `
    const { definePlugin, NekoriEvents } = require('@nekori/api/plugin');
    const cookie = require('@nekori/cookie');
    const log = value => globalThis.__nekoriBridgeTest.events.push(value);
    module.exports.default = definePlugin({
      id:'sample', apiVersion:3, name:'Sample', lang:'English', version:'3.0.0',
      baseUrl:'https://base.invalid', assets:{icon:'icon.png'}, hostPermissions:[],
      async resolveBaseUrl(){ log('resolve'); return 'https://active.invalid'; },
      rateLimits({ settings, baseUrl }) {
        if (settings.choice !== 'off' || baseUrl !== 'https://active.invalid') throw new Error('Wrong load snapshot');
        return [{ permits: 2, match: url => {
          globalThis.__nekoriBridgeTest.matched.push(url.pathname);
          return 2;
        }}];
      },
      renderHomepage(){return [{type:'popular'}]},
      getFilters(){return [{type:'text', key:'lookup', label:'Lookup', defaultValue:'', autocomplete:true}]},
      getSettings(){return [
        {type:'text', key:'choice', label:'Choice', defaultValue:'off', persistence:'session'},
        {type:'text', key:'lookup', label:'Lookup', defaultValue:'', autocomplete:true, requiresRestart:true}
      ]},
      details(){return {title:'Test', path:'a', layout:'flat', chapters:[]}},
      async chapter({ctx,path}){
        if(path === 'deny') await cookie.get('https://other.invalid/');
        await cookie.get('https://base.invalid/');
        await cookie.get(ctx.baseUrl+'/');
        const form = Object.create({ method: 'POST' }, {
          body: { value: 'aid=42' },
          headers: { value: { 'Content-Type': 'application/x-www-form-urlencoded' } },
        });
        await ctx.fetch('https://other.invalid/a', form);
        await ctx.fetch('https://other.invalid/b', {
          method: 'POST',
          body: 'aid=84',
          headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        });
        return {state:'ready', html:'<p>Test</p>', origin:'https://other.invalid', injectDocumentStartJavaScript:'void 0'};
      }
    }, events => {
      events.handle(NekoriEvents.HomepageAction, () => ({ items:[], hasNextPage:false }));
      events.handle(NekoriEvents.InputAutocomplete, ({kind,query}) => [{label:kind+':'+query,value:'found'}]);
      events.on(NekoriEvents.Ready, ({ctx}) => { log('ready:'+ctx.baseUrl); });
    });
  `;
    const first = { code: source, language: 'English', artifactId: 'one' };
    await call('plugin.load', {
      key: 'inspect:sample',
      code: source,
      language: 'English',
    });
    await call('plugin.unload', { key: 'inspect:sample' });
    assert.deepEqual(events, []);
    await call('host.activationCommit', {
      ...first,
      expectedArtifactId: null,
      transitionId: 'install',
    });
    await call('plugin.load', first);
    await tick();
    assert.deepEqual(events, ['resolve', 'ready:https://active.invalid']);
    await t.test(
      'installed SDK accepts current autocomplete for filters and settings',
      async () => {
        for (const kind of ['filter', 'setting']) {
          const result = await call('plugin.filterSuggestions', {
            kind,
            filterKey: 'lookup',
            query: 'word',
          });
          assert.deepEqual(result, {
            suggestions: [{ label: kind + ':word', value: 'found' }],
          });
        }
      },
    );
    const { sessionId } = await call('host.sessionBegin');
    await call(
      'plugin.settingSet',
      { storageKey: 'choice', value: 'on' },
      sessionId,
    );
    assert.equal(
      (await call('plugin.settings', {}, sessionId)).values.choice,
      'on',
    );
    const settings = await call('plugin.settings');
    assert.equal(settings.values.choice, 'off');
    assert.equal(
      settings.definitions.find(field => field.key === 'lookup')
        .requiresRestart,
      true,
    );
    await call('plugin.settingSet', { storageKey: 'lookup', value: 'saved' });
    assert.equal(await call('host.settingsReset', {}, sessionId), null);
    assert.deepEqual(
      (await call('plugin.settings', {}, sessionId)).values,
      settings.values,
    );
    await call('host.sessionEnd', { sessionId });
    // Advanced currently locks permission controls off. An undeclared cookie/document origin
    // must work through the actual installed package, just as it does for older plugins.
    await call('plugin.chapter', { path: 'deny', work: 'a' });
    const chapter = await call('plugin.chapter', { path: 'ok', work: 'a' });
    assert.equal(chapter.origin, 'https://other.invalid');
    assert.equal(chapter.injectDocumentStartJavaScript, 'void 0');
    assert.deepEqual(cookies, [
      'https://other.invalid/',
      'https://base.invalid/',
      'https://active.invalid/',
      'https://base.invalid/',
      'https://active.invalid/',
    ]);
    const expectedPair = [
      { url: 'https://other.invalid/a', body: 'aid=42' },
      { url: 'https://other.invalid/b', body: 'aid=84' },
    ].map(request => ({
      ...request,
      method: 'POST',
      contentType: 'application/x-www-form-urlencoded',
      hasSignal: true,
    }));
    assert.deepEqual(requests, [...expectedPair, ...expectedPair]);
    assert.deepEqual(matched, ['/a', '/b', '/a', '/b']);
    const second = {
      ...first,
      code: source.replace('3.0.0', '3.0.1'),
      artifactId: 'two',
    };
    await call('host.activationCommit', {
      ...second,
      expectedArtifactId: 'one',
      transitionId: 'update',
    });
    await call('plugin.load', second);
    await tick();
    assert.deepEqual(
      events,
      Array(2).fill(['resolve', 'ready:https://active.invalid']).flat(),
    );
    await call('plugin.unload');
    // A fresh production load after the runtime discarded the previous generation.
    await call('plugin.load', second);
    await call('plugin.load', second);
    await tick();
    assert.deepEqual(
      events,
      Array(3).fill(['resolve', 'ready:https://active.invalid']).flat(),
    );
    await call('plugin.unload');
    // A rejected candidate retired the old runtime. Reattaching the restored
    // artifact must reinitialize that generation, not report the candidate Ready.
    await call('plugin.load', second);
    await tick();
    events.length = 0;
    await assert.rejects(
      call('host.activationCommit', {
        ...second,
        code: second.code.replace(
          "return 'https://active.invalid';",
          "throw new Error('Rejected candidate');",
        ),
        artifactId: 'three',
        expectedArtifactId: 'two',
        transitionId: 'rejected',
      }),
      /Rejected candidate/,
    );
    await call('plugin.load', second);
    await call('plugin.load', second);
    await tick();
    assert.deepEqual(events, [
      'resolve',
      'resolve',
      'ready:https://active.invalid',
    ]);
    await call('plugin.unload');
    // The former Android helper wrote immediately. The shared journal stages this
    // mutation; a completed bridge call must still have durably flushed it.
    const legacy = { id: 'legacy', key: 'legacy' };
    await call('plugin.load', {
      ...legacy,
      code: `
        const { fetchApi } = require('@libs/fetch');
        const { createPluginError, PluginError } = require('@libs/pluginError');
        module.exports.default = {
          id:'legacy', name:'Legacy', site:'https://base.invalid', version:'1', webStorageUtilized:true,
          async parseChapter(path) {
            if (path === 'limited') throw createPluginError(PluginError.RateLimited);
            if (path === 'forbidden') throw createPluginError(PluginError.RateLimited, { status: 403 });
            return await (await fetchApi('https://legacy.invalid/chapter')).text();
          },
        };
      `,
    });
    assert.equal((await call('plugin.chapter', { ...legacy, path: 'ok', work: 'a' })).html, 'ok');
    assert.equal(requests.at(-1).url, 'https://legacy.invalid/chapter');
    assert.deepEqual(matched, ['/a', '/b', '/a', '/b']);
    for (const [path, status] of [['limited', 429], ['forbidden', 403]]) {
      await assert.rejects(call('plugin.chapter', { ...legacy, path, work: 'a' }), error => {
        const meta = JSON.parse(error.stack.split('\n')[0].slice('[NekoriPluginError:'.length, -1));
        assert.equal(meta.status, status);
        assert.equal(typeof meta.code, 'string');
        return true;
      });
    }
    await call('host.documentStorageSet', {
      ...legacy,
      localStorage: { theme: 'dark' },
      sessionStorage: { tab: '3' },
    });
    const db = store(legacy.id);
    assert.deepEqual(JSON.parse(db.localStorage), { theme: 'dark' });
    assert.deepEqual(JSON.parse(db.sessionStorage), { tab: '3' });
    await call('plugin.unload', legacy);
  },
);
