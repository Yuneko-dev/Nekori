/**
 * Entry point for the headless React Native runtime.
 *
 * There is no React component tree here and there never will be — the UI is Kotlin/Compose. This
 * bundle exists so plugin code can run on Hermes with npm libraries resolved by Metro.
 */
// MUST be first. React Native's polyfills — `setImmediate`, timers, `console`, error handling — are
// installed by setup-env, and `react-native/index.js` does NOT pull it in. A React Native app
// gets it because Metro's `getModulesRunBeforeMainModule` prepends it for the standard entry point;
// a bare headless bundle has to ask. Without it `setImmediate` is undefined, `startBridge()` throws
// during bundle evaluation, and the only symptom is that `ready()` never arrives.
import 'react-native/setup-env';
import './polyfills/secureRandom';
import './polyfills/nodeGlobals';
import './polyfills/textEncoding';
// Use the same URL implementation as LNReader, including writable pathname/searchParams.
import 'react-native-url-polyfill/auto';

import { AppRegistry } from 'react-native/Libraries/ReactNative/AppRegistry';

import { registerHandler, startBridge } from './bridge/nativeHost';
import { pluginRuntime } from './plugins/pluginHost';

declare const global: {
  crypto: { getRandomValues<T extends Uint8Array>(array: T): T };
};

// M0 spike handlers. Task 8 replaces these with the real plugin surface.
registerHandler('sum', args => {
  const { a, b } = args as { a: number; b: number };
  return { result: a + b };
});

registerHandler('boom', args => {
  const { message } = args as { message: string };
  throw new Error(message);
});

// Never settles. Exists so the Kotlin side can be tested for cancellation and pending-map cleanup —
// a call that is abandoned must not leak its continuation.
registerHandler('never', () => new Promise<never>(() => {}));

registerHandler('secureRandom.sample', args => {
  const { size } = args as { size: number };
  const backing = new Uint8Array(size + 8);
  const first = new Uint8Array(backing.buffer, 4, size);
  const returned = global.crypto.getRandomValues(first);
  const second = new Uint8Array(size);
  global.crypto.getRandomValues(second);
  let floatError = '';
  let quotaError = '';
  try {
    global.crypto.getRandomValues(new Float32Array(1) as never);
  } catch (error) {
    floatError = error instanceof Error ? error.name : String(error);
  }
  try {
    global.crypto.getRandomValues(new Uint8Array(65_537));
  } catch (error) {
    quotaError = error instanceof Error ? error.name : String(error);
  }
  return {
    size,
    sameObject: returned === first,
    prefixUntouched: backing.slice(0, 4).every(value => value === 0),
    suffixUntouched: backing.slice(size + 4).every(value => value === 0),
    different: first.some((value, index) => value !== second[index]),
    floatError,
    quotaError,
  };
});

// One shared allowlist and dispatcher serves native RPC and future desktop clients.
for (const method of pluginRuntime.methods) {
  registerHandler(method, (args, context) =>
    pluginRuntime.call(method, args, {
      signal: context.signal,
      ...(context.sessionId === undefined
        ? {}
        : { sessionId: context.sessionId }),
    }),
  );
}

AppRegistry.registerHeadlessTask('NekoriJsRuntime', () => async () => {
  startBridge();
  console.log('[nekori] headless JS runtime started');
  await new Promise<never>(() => {});
});

console.log('[nekori] js runtime evaluated');

export {};
