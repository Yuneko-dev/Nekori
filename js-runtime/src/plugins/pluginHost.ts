import init from '@nekori/api';
import {
  createReactNativeModules,
  runtimeIdentity,
} from '@nekori/api/react-native';

import CookieManager from './helpers/cookie';
import { getUserAgent } from './helpers/nativeHost';
import { pluginStorageBindings } from './helpers/storage';

// Platform capabilities are provided here; evaluator, SDK, module surface and adapters live in @nekori/api.
export const pluginRuntime = init({
  core: runtimeIdentity,
  fetch: (...args) => fetch(...args),
  getUserAgent,
  modules: createReactNativeModules({
    getUserAgent,
    cookies: CookieManager,
    fetch: (...args) => fetch(...args),
  }),
  storage: pluginStorageBindings,
});
