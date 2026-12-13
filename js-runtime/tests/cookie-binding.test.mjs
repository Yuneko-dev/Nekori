import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import test from 'node:test';

const native = {};
globalThis.__nekoriCookieTestNative = native;
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier.endsWith('/specs/NativeCookieManager')) {
      return { url: 'nekori-test:cookie-native', shortCircuit: true };
    }
    return nextResolve(specifier, context);
  },
  load(url, context, nextLoad) {
    if (url === 'nekori-test:cookie-native') {
      return { format: 'module', source: 'export default globalThis.__nekoriCookieTestNative;', shortCircuit: true };
    }
    return nextLoad(url, context);
  },
});
const { nativeCookieBindings: bindings } = await import('../src/plugins/helpers/cookie.ts');
const prepared = () => ({
  url: 'https://sub.example.invalid/path', header: 'key=value; path=/',
  domain: 'sub.example.invalid', hostOnly: true, path: '/',
});

test('native preparation has no mutation and snapshots the exact commit bytes', async () => {
  const calls = [];
  const result = prepared();
  native.prepareCookieSet = async function (...args) {
    assert.equal(this, native); calls.push(['prepare', ...args]); return result;
  };
  native.setFromResponse = async function (...args) {
    assert.equal(this, native); calls.push(['commit', ...args]); return true;
  };
  const cookie = { name: 'key', value: '', maxAge: 0, httpOnly: true, sameSite: 'strict' };
  const plan = await bindings.prepareSet(result.url, cookie, true);
  assert.ok(Object.isFrozen(plan));
  assert.deepEqual(calls, [['prepare', result.url, cookie, true]]);
  result.header = 'untrusted=changed; Domain=example.invalid';
  assert.equal(await bindings.commit(plan), true);
  assert.deepEqual(calls[1], ['commit', plan.url, 'key=value; path=/']);
});

test('Set-Cookie preparation preserves a single Expires-containing string before any commit', async () => {
  const calls = [];
  native.prepareCookieSetFromResponse = async function (...args) {
    assert.equal(this, native); calls.push(args); return prepared();
  };
  const header = 'key=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/';
  const result = await bindings.prepareSetFromResponse('https://sub.example.invalid/path', header);
  assert.deepEqual(calls, [['https://sub.example.invalid/path', header]]);
  assert.equal(result.domain, 'sub.example.invalid');
});

test('reads every array entry, empty values and truthful optional domain attributes without guessing', async () => {
  const cookies = [
    { name: 'key', value: '', domain: '.example.invalid', path: '/', secure: false, httpOnly: true, hostOnly: false },
    { name: 'key', value: 'child', domain: 'sub.example.invalid', path: '/path', hostOnly: true },
    { name: 'unknown', value: 'header-only' },
  ];
  native.getAsArray = async function (url, useWebKit) {
    assert.equal(this, native); assert.equal(url, 'https://sub.example.invalid/path');
    assert.equal(useWebKit, false); return cookies;
  };
  const result = await bindings.readArray('https://sub.example.invalid/path');
  assert.equal(result.length, 3);
  assert.deepEqual(result, cookies);
  assert.ok(Object.isFrozen(result) && result.every(Object.isFrozen));
  cookies[0].domain = 'changed.invalid';
  assert.equal(result[0].domain, '.example.invalid');
  assert.deepEqual(Object.keys(result[2]).sort(), ['name', 'value']);
});

test('bad known metadata fails rather than disguising itself as a header-only read', async () => {
  native.getAsArray = async () => [{ name: 'key', value: 'private', domain: 7 }];
  await assert.rejects(bindings.readArray('https://sub.example.invalid/'), /^Error: Invalid native cookie read$/);
});

test('flush normalizes native true to void and the binding contains no global or side-fetch operation', async () => {
  native.flush = async function () { assert.equal(this, native); return true; };
  assert.equal(await bindings.flush(), undefined);
  assert.deepEqual(Object.keys(bindings).sort(), ['commit', 'flush', 'prepareSet', 'prepareSetFromResponse', 'readArray']);
  assert.ok(Object.isFrozen(bindings));
});

test('native failures never expose cookie/header/native exception contents or causes', async () => {
  native.prepareCookieSetFromResponse = async () => { throw new Error('secret-cookie=secret-token'); };
  await assert.rejects(bindings.prepareSetFromResponse('https://example.invalid/', 'secret-cookie=secret-token'), error => {
    assert.equal(error.message, 'Native cookie operation failed');
    assert.equal(error.cause, undefined);
    assert.equal(error.stack.includes('secret-token'), false);
    return true;
  });
  native.prepareCookieSet = async () => ({ ...prepared(), domain: null });
  await assert.rejects(bindings.prepareSet('https://example.invalid/', { name: 'a', value: 'b' }), /Invalid native cookie preparation/);
});
