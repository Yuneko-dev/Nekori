import assert from 'node:assert/strict';
import test from 'node:test';
import {
  createCommandDispatcher, registerHandler, registerTextHandler, startBridge,
} from '../src/bridge/nativeHost.ts';

const settled = () => new Promise(resolve => setImmediate(resolve));
const deferred = () => {
  let resolve;
  let reject;
  const promise = new Promise((yes, no) => { resolve = yes; reject = no; });
  return { promise, resolve, reject };
};
function harness() {
  const resolved = [];
  const rejected = [];
  const dispatch = createCommandDispatcher({
    resolve: (...args) => resolved.push(args),
    reject: (...args) => rejected.push(args),
  });
  const invoke = (id, method, args = '{}', sessionId) => dispatch({
    kind: 'invoke', id, method, args, ...(sessionId === undefined ? {} : { sessionId }),
  });
  return { dispatch, invoke, resolved, rejected, cancel: id => dispatch({ kind: 'cancel', id }) };
}

test('forwards an exact decimal id, signal and session outside parsed authored arguments', async () => {
  const h = harness();
  let context;
  registerHandler('test.context', (args, ctx) => {
    assert.deepEqual(args, { id: 'source', path: '/raw//path#x' });
    context = ctx;
    return { ok: true };
  });
  h.invoke('9007199254740993', 'test.context', '{"id":"source","path":"/raw//path#x"}', ' workflow ');
  await settled();
  assert.equal(context.requestId, '9007199254740993');
  assert.equal(context.sessionId, ' workflow ');
  assert.equal(context.signal.aborted, false);
  assert.ok(Object.isFrozen(context));
  assert.deepEqual(h.resolved, [['9007199254740993', '{"ok":true}']]);
  h.cancel('9007199254740993'); // Completed id is not retained as a tombstone.
  assert.equal(context.signal.aborted, false);
});

test('registers ownership before synchronous handler bootstrap can cancel reentrantly', async () => {
  const h = harness();
  registerHandler('test.reentrant', (_args, ctx) => {
    h.cancel(ctx.requestId);
    assert.equal(ctx.signal.aborted, true);
    return 'late';
  });
  h.invoke('1', 'test.reentrant');
  await settled();
  assert.deepEqual(h.resolved, []);
  assert.deepEqual(h.rejected, []);
});

test('cancel during a deferred handler aborts only its own signal and suppresses caught-abort success', async () => {
  const h = harness();
  const pause = deferred();
  const contexts = new Map();
  let finalized = 0;
  registerHandler('test.pending', async ({ key }, ctx) => {
    contexts.set(key, ctx);
    try {
      if (key === 'a') await pause.promise;
      return key;
    } finally {
      finalized++;
    }
  });
  h.invoke('1', 'test.pending', '{"key":"a"}');
  h.invoke('2', 'test.pending', '{"key":"b"}');
  h.cancel('1');
  h.cancel('1');
  h.cancel('999');
  assert.equal(contexts.get('a').signal.aborted, true);
  assert.equal(contexts.get('b').signal.aborted, false);
  pause.resolve();
  await settled();
  assert.equal(finalized, 2);
  assert.deepEqual(h.resolved, [['2', '"b"']]);
  assert.deepEqual(h.rejected, []);
});

test('late rejection is observed and an old finally cannot remove a newer record', async () => {
  const h = harness();
  const old = deferred();
  const current = deferred();
  let calls = 0;
  registerHandler('test.identity', () => ++calls === 1 ? old.promise : current.promise);
  h.invoke('1', 'test.identity');
  h.cancel('1');
  // Native never reuses IDs; the identity guard must still survive this adversarial transport.
  h.invoke('1', 'test.identity');
  old.reject(new Error('old failure'));
  await settled();
  current.resolve('current');
  await settled();
  assert.deepEqual(h.resolved, [['1', '"current"']]);
  assert.deepEqual(h.rejected, []);
});

test('active duplicate admission cannot dispatch twice or reject the original waiter', async t => {
  t.mock.method(console, 'error', () => {});
  const h = harness();
  const pause = deferred();
  let calls = 0;
  registerHandler('test.duplicate', () => { calls++; return pause.promise; });
  h.invoke('1', 'test.duplicate');
  h.invoke('1', 'test.duplicate');
  assert.equal(calls, 1);
  assert.deepEqual(h.rejected, []);
  pause.resolve(42);
  await settled();
  assert.deepEqual(h.resolved, [['1', '42']]);
});

test('unknown methods, bad JSON and text contract failures reject loudly; context reaches text handlers', async () => {
  const h = harness();
  registerHandler('test.parse', () => 'unreachable');
  registerTextHandler('test.text', (args, ctx) => {
    assert.equal(args, undefined);
    assert.equal(ctx.requestId, '3');
    assert.equal(ctx.sessionId, undefined);
    return 'raw text';
  });
  registerTextHandler('test.badtext', () => 5);
  h.invoke('1', 'plugin.cancel');
  h.invoke('2', 'test.parse', '{');
  h.invoke('3', 'test.text', '');
  h.invoke('4', 'test.badtext');
  await settled();
  assert.deepEqual(h.resolved, [['3', 'raw text']]);
  assert.deepEqual(h.rejected.map(([id]) => id).sort(), ['1', '2', '4']);
  assert.match(h.rejected.find(([id]) => id === '1')[1], /No handler registered/);
});

test('preserves normal plugin error metadata separately from cancellation control', async () => {
  const h = harness();
  registerHandler('test.pluginerror', () => {
    throw Object.assign(new Error('rate limited'), { code: '429', status: 429, url: 'https://example.invalid/' });
  });
  h.invoke('1', 'test.pluginerror');
  await settled();
  assert.equal(h.rejected[0][1], 'rate limited');
  assert.match(h.rejected[0][2], /^\[NekoriPluginError:.*"status":429/);
});

test('serializes only explicit finite status without interpreting error codes', async () => {
  const h = harness();
  registerHandler('test.rateLimit', ({status}) => {
    throw Object.assign(new Error('Slow down'), { code: 'rate-limited', status });
  });
  h.invoke('1', 'test.rateLimit');
  h.invoke('2', 'test.rateLimit', JSON.stringify({ status: 403 }));
  registerHandler('test.invalidStatus', () => {
    throw Object.assign(new Error('Slow down'), { code: 'rate-limited', status: Infinity });
  });
  h.invoke('3', 'test.invalidStatus');
  await settled();
  assert.equal(h.rejected.length, 3);
  for (const [id, message, stack] of h.rejected) {
    const meta = JSON.parse(stack.split('\n')[0].slice('[NekoriPluginError:'.length, -1));
    assert.equal(message, 'Slow down');
    assert.equal(meta.code, 'rate-limited');
    assert.equal(meta.status, id === '2' ? 403 : undefined);
  }
});

test('invalid control/id does not cancel another invocation and diagnostics do not echo payloads', async t => {
  const messages = [];
  t.mock.method(console, 'error', value => messages.push(value));
  const h = harness();
  const pause = deferred();
  let context;
  registerHandler('test.validation', (_args, ctx) => { context = ctx; return pause.promise; });
  h.invoke('1', 'test.validation');
  h.dispatch({ kind: 'cancel', id: '1', args: 'secret' });
  h.dispatch({ kind: 'invoke', id: '9223372036854775808', method: 'secret', args: '{}' });
  h.dispatch({ kind: 'cancel', id: '0' });
  assert.equal(context.signal.aborted, false);
  assert.equal(messages.some(value => value.includes('secret')), false);
  h.cancel('1');
  pause.resolve(null);
  await settled();
  assert.deepEqual(h.resolved, []);
});

test('native lookup stays lazy and ready follows subscription', async t => {
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'require');
  let subscribed;
  let ready = false;
  globalThis.require = path => {
    assert.equal(path, '../../specs/NativeHostApi');
    return { default: {
      onCommand(listener) { subscribed = listener; },
      ready() { assert.equal(typeof subscribed, 'function'); ready = true; },
      resolve() {}, reject() {},
    } };
  };
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, 'require', previous);
    else delete globalThis.require;
  });
  startBridge();
  assert.equal(ready, false);
  await settled();
  assert.equal(ready, true);
});
