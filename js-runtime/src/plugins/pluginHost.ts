import init from '@nekori/api';
import {
  createReactNativeModules,
  runtimeIdentity,
} from '@nekori/api/react-native';

import { nativeCookieBindings } from './helpers/cookie';
import { getUserAgent } from './helpers/nativeHost';
import { pluginStorageBindings } from './helpers/storage';
import { nativeWebViewBackend } from './helpers/webview';

const DEFAULT_FETCH_HEADERS: ReadonlyArray<readonly [string, string]> = [
  ['Accept', '*/*'],
  ['Accept-Language', '*'],
  ['Cache-Control', 'max-age=0'],
];

export function createPluginFetch(
  baseFetch: typeof fetch,
  readUserAgent: () => string,
): typeof fetch {
  return (input, requestInit) => {
    const baseHeaders =
      requestInit?.headers !== undefined
        ? requestInit.headers
        : typeof Request !== 'undefined' && input instanceof Request
        ? input.headers
        : undefined;
    const headers = new Headers(baseHeaders);
    if (!headers.has('User-Agent')) {
      const userAgent = readUserAgent();
      if (userAgent.trim()) {
        headers.set('User-Agent', userAgent);
      }
    }
    for (const [name, value] of DEFAULT_FETCH_HEADERS) {
      if (!headers.has(name)) {
        headers.set(name, value);
      }
    }
    // Omit Accept-Encoding so OkHttp handles transparent gzip; RN NetworkingModule does not decode deflate.
    const originalInit = requestInit ?? {};
    // Scoped fetch exposes RequestInit through getters, not enumerable properties.
    return baseFetch(
      input,
      new Proxy(
        { headers },
        {
          get: (target, key) =>
            key === 'headers' ? target.headers : Reflect.get(originalInit, key),
        },
      ),
    );
  };
}

// Platform capabilities are provided here; evaluator, SDK, module surface and adapters live in @nekori/api.
export const pluginRuntime = init({
  webview: nativeWebViewBackend,
  core: runtimeIdentity,
  capabilities: {
    documentStartJavaScript: true,
    // TODO(hostPermissions): wire a writable Advanced opt-in once the optional checks are ready.
    // Ordinary fetch/browser networking is not sandboxed by this policy.
    enforceHostPermissions: false,
  },
  // RN whatwg-fetch resolves at XHR DONE; unlike a streaming fetch, its body is already local.
  fetch: Object.assign(
    createPluginFetch((...args) => fetch(...args), getUserAgent),
    {
      responseBodyBuffered: true,
    },
  ),
  getUserAgent,
  modules: scope =>
    createReactNativeModules({
      ...scope,
      getUserAgent,
      cookies: nativeCookieBindings,
    }),
  storage: pluginStorageBindings,
});
