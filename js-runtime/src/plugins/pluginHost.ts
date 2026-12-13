import init from '@nekori/api';
import {
  createReactNativeModules,
  runtimeIdentity,
} from '@nekori/api/react-native';

import { nativeCookieBindings } from './helpers/cookie';
import { getUserAgent } from './helpers/nativeHost';
import { pluginStorageBindings } from './helpers/storage';
import { nativeWebViewBackend } from './helpers/webview';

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
  fetch: (...args) => fetch(...args),
  getUserAgent,
  modules: scope =>
    createReactNativeModules({
      ...scope,
      getUserAgent,
      cookies: nativeCookieBindings,
    }),
  storage: pluginStorageBindings,
});
