import assert from 'node:assert/strict';
import { registerHooks } from 'node:module';
import test from 'node:test';

const hooks = registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier === 'react-native-nitro-buffer') {
      return nextResolve('node:buffer', context);
    }
    if (specifier === 'react-native-quick-crypto') {
      return nextResolve('node:crypto', context);
    }
    if (specifier.endsWith('/specs/NativeCookieManager')) {
      return { url: 'nekori-test:cookie-native-stub', shortCircuit: true };
    }
    return nextResolve(specifier, context);
  },
  load(url, context, nextLoad) {
    if (url === 'nekori-test:cookie-native-stub') {
      return { format: 'module', source: 'export default {};', shortCircuit: true };
    }
    return nextLoad(url, context);
  },
});

const { createPluginFetch } = await import('../src/plugins/pluginHost.ts');
hooks.deregister();

test('injects browser-friendly default headers and omits Accept-Encoding when headers are omitted', async () => {
  const calls = [];
  const wrapped = createPluginFetch(
    async (input, init) => {
      calls.push({ input, init });
      return new Response('ok');
    },
    () => 'Mozilla/5.0 Chrome/138.0.0.0 Mobile Safari/537.36',
  );

  await wrapped('https://example.invalid/novel');

  assert.equal(calls.length, 1);
  assert.equal(calls[0].input, 'https://example.invalid/novel');
  const headers = new Headers(calls[0].init?.headers);
  assert.equal(
    headers.get('User-Agent'),
    'Mozilla/5.0 Chrome/138.0.0.0 Mobile Safari/537.36',
  );
  assert.equal(headers.get('Accept'), '*/*');
  assert.equal(headers.get('Accept-Language'), '*');
  assert.equal(headers.get('Cache-Control'), 'max-age=0');
  assert.equal(headers.has('Accept-Encoding'), false);
});

test('omits User-Agent when getUserAgent returns empty string', async () => {
  let capturedInit;
  const wrapped = createPluginFetch(
    async (_input, init) => {
      capturedInit = init;
      return new Response('ok');
    },
    () => '',
  );

  await wrapped(new URL('https://example.invalid/empty-ua'));

  const headers = new Headers(capturedInit?.headers);
  assert.equal(headers.has('User-Agent'), false);
  assert.equal(headers.get('Accept'), '*/*');
  assert.equal(headers.get('Accept-Language'), '*');
  assert.equal(headers.get('Cache-Control'), 'max-age=0');
  assert.equal(headers.has('Accept-Encoding'), false);
});

test('preserves caller-supplied headers case-insensitively across Headers, tuples, and plain objects without mutating caller inputs', async () => {
  const calls = [];
  const wrapped = createPluginFetch(
    async (input, init) => {
      calls.push({ input, init });
      return new Response('ok');
    },
    () => 'Default-UA',
  );

  // Plain object + signal + method/body
  const controller = new AbortController();
  const plainHeaders = {
    'user-agent': 'Custom-UA',
    accept: 'application/json',
    'X-Custom': '1',
  };
  const plainInit = {
    method: 'POST',
    body: 'payload',
    signal: controller.signal,
    headers: plainHeaders,
  };
  await wrapped('https://example.invalid/plain', plainInit);
  assert.deepEqual(plainHeaders, {
    'user-agent': 'Custom-UA',
    accept: 'application/json',
    'X-Custom': '1',
  });
  assert.equal(plainInit.headers, plainHeaders);
  assert.equal(calls[0].init.method, 'POST');
  assert.equal(calls[0].init.body, 'payload');
  assert.equal(calls[0].init.signal, controller.signal);
  const h0 = new Headers(calls[0].init.headers);
  assert.equal(h0.get('User-Agent'), 'Custom-UA');
  assert.equal(h0.get('Accept'), 'application/json');
  assert.equal(h0.get('Accept-Language'), '*');
  assert.equal(h0.get('Cache-Control'), 'max-age=0');
  assert.equal(h0.get('X-Custom'), '1');
  assert.equal(h0.has('Accept-Encoding'), false);

  // Tuple array headers
  const tupleHeaders = [
    ['accept-language', 'vi-VN,vi;q=0.9'],
    ['CACHE-CONTROL', 'no-cache'],
  ];
  await wrapped('https://example.invalid/tuples', { headers: tupleHeaders });
  assert.equal(tupleHeaders.length, 2);
  const h1 = new Headers(calls[1].init.headers);
  assert.equal(h1.get('User-Agent'), 'Default-UA');
  assert.equal(h1.get('Accept'), '*/*');
  assert.equal(h1.get('Accept-Language'), 'vi-VN,vi;q=0.9');
  assert.equal(h1.get('Cache-Control'), 'no-cache');
  assert.equal(h1.has('Accept-Encoding'), false);

  // Headers instance
  const callerHeaders = new Headers({ 'User-Agent': 'Header-Instance-UA' });
  await wrapped('https://example.invalid/headers', { headers: callerHeaders });
  assert.equal(callerHeaders.has('Accept'), false);
  const h2 = new Headers(calls[2].init.headers);
  assert.equal(h2.get('User-Agent'), 'Header-Instance-UA');
  assert.equal(h2.get('Accept'), '*/*');
  assert.equal(h2.has('Accept-Encoding'), false);
});

test('respects Request.headers when init.headers is omitted and overrides them when init.headers is provided', async () => {
  const calls = [];
  const wrapped = createPluginFetch(
    async (input, init) => {
      calls.push({ input, init });
      return new Response('ok');
    },
    () => 'Default-UA',
  );

  const controller = new AbortController();
  const req = new Request('https://example.invalid/request', {
    headers: {
      'user-agent': 'Request-UA',
      'X-From-Request': 'yes',
    },
  });
  await wrapped(req, { signal: controller.signal });
  assert.equal(req.headers.has('Accept'), false);
  assert.equal(calls[0].input, req);
  assert.equal(calls[0].init.signal, controller.signal);
  const h0 = new Headers(calls[0].init.headers);
  assert.equal(h0.get('User-Agent'), 'Request-UA');
  assert.equal(h0.get('X-From-Request'), 'yes');
  assert.equal(h0.get('Accept'), '*/*');
  assert.equal(h0.get('Accept-Language'), '*');
  assert.equal(h0.get('Cache-Control'), 'max-age=0');
  assert.equal(h0.has('Accept-Encoding'), false);

  await wrapped(req, { headers: { 'X-Override': '1' } });
  const h1 = new Headers(calls[1].init.headers);
  assert.equal(h1.get('User-Agent'), 'Default-UA');
  assert.equal(h1.has('X-From-Request'), false);
  assert.equal(h1.get('X-Override'), '1');
  assert.equal(h1.has('Accept-Encoding'), false);
});
