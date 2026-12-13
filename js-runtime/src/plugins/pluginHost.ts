import init from '@nekori/api';
import {
  createReactNativeModules,
  runtimeIdentity,
} from '@nekori/api/react-native';

import { nativeCookieBindings } from './helpers/cookie';
import { getUserAgent } from './helpers/nativeHost';
import { pluginStorageBindings } from './helpers/storage';

// Platform capabilities are provided here; evaluator, SDK, module surface and adapters live in @nekori/api.
export const pluginRuntime = init({
  core: runtimeIdentity,
  capabilities: { documentStartJavaScript: true },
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
