import { load } from 'cheerio';
import dayjs from 'dayjs';
import {
  decode as decodeHtmlEntities,
  encode as encodeHtmlEntities,
} from 'html-entities';
import { Parser } from 'htmlparser2';
import { Buffer } from 'react-native-nitro-buffer';
import NodeCrypto from 'react-native-quick-crypto';
import { decode, encode } from 'urlencode';

import { defaultCover } from './helpers/constants';
import CookieManager from './helpers/cookie';
import { fetchApi, fetchProto, fetchText } from './helpers/fetch';
import { isUrlAbsolute } from './helpers/isAbsoluteUrl';
import { getUserAgent, nativeFetchViaWebview } from './helpers/nativeHost';
import {
  bytesToUtf8,
  cbc,
  cfb,
  ctr,
  ecb,
  gcm,
  utf8ToBytes,
} from './helpers/nobleWrapper';
import {
  assertNoChallenge,
  checkResponse,
  createPluginError,
  httpError,
  isChallengeHtml,
  isPluginError,
  PluginError,
} from './helpers/pluginError';
import {
  hydratePluginStorage,
  removePluginStorageContext,
  storageModule,
} from './helpers/storage';
import { webviewModuleFor } from './helpers/webviewFetch';
import {
  NodeHtmlMarkdown,
  PostProcessResult,
  TranslatorCollection,
} from './modules/node-html-markdown';
import {
  NEKORI_API_VERSION,
  NovelStatus,
  Plugin,
  PluginContentType,
  PluginContentWarning,
} from './types';
import { FilterTypes } from './types/filterTypes';

const contentWarningValues = new Set<number>([
  PluginContentWarning.UNSPECIFIED,
  PluginContentWarning.SAFE,
  PluginContentWarning.MIXED,
  PluginContentWarning.NSFW,
]);

const contentTypeValues = new Set<string>(Object.values(PluginContentType));

const normalizePluginContentWarning = (
  contentWarning: unknown,
): PluginContentWarning => {
  return typeof contentWarning === 'number' &&
    contentWarningValues.has(contentWarning)
    ? contentWarning
    : PluginContentWarning.UNSPECIFIED;
};

const normalizePluginContentType = (
  contentType: unknown,
): PluginContentType => {
  return typeof contentType === 'string' && contentTypeValues.has(contentType)
    ? (contentType as PluginContentType)
    : PluginContentType.NOVEL;
};

const normalizeLoadedPluginMetadata = <T extends Plugin>(plugin: T): T => {
  plugin.contentWarning = normalizePluginContentWarning(plugin.contentWarning);
  plugin.contentType = normalizePluginContentType(plugin.contentType);
  return plugin;
};

/**
 * Loads and runs LNReader plugins.
 *
 * The evaluation step is LNReader's, verbatim in shape
 * (`lnreader/src/plugins/pluginManager.ts:152-196`): a plugin is a CommonJS module handed a `require`
 * closed over its own id, evaluated with the `Function` constructor. **Whether Hermes permits that at
 * all is the question this spike exists to answer** — Hermes ships without `eval` in some
 * configurations, and every LNReader plugin is fetched as source at runtime.
 */
const packages: Record<string, unknown> = {
  htmlparser2: { Parser },
  cheerio: { load },
  dayjs: dayjs,
  urlencode: { encode, decode },
  '@libs/novelStatus': { NovelStatus },
  '@libs/pluginError': {
    PluginError,
    createPluginError,
    httpError,
    checkResponse,
    isChallengeHtml,
    assertNoChallenge,
    isPluginError,
  },
  '@libs/fetch': { fetchApi, fetchText, fetchProto },
  '@libs/isAbsoluteUrl': { isUrlAbsolute },
  '@libs/filterInputs': { FilterTypes },
  '@libs/defaultCover': { defaultCover },
  '@libs/aes': { gcm },
  '@libs/utils': { utf8ToBytes, bytesToUtf8 },
};

const nekoriPackages: Record<string, unknown> = {
  'node-html-markdown': {
    NodeHtmlMarkdown,
    PostProcessResult,
    TranslatorCollection,
  },
  /**
   * @deprecated Use "@nekori/utils > NodeCrypto" instead
   */
  '@nekori/aes': {
    ctr,
    ecb,
    cbc,
    cfb,
    gcm,
  },
  '@nekori/utils': {
    Buffer,
    NodeCrypto,
    encodeHtmlEntities,
    decodeHtmlEntities,
    getUserAgent,
  },
  '@nekori/cookie': {
    set: CookieManager.set,
    get: CookieManager.get,
    setFromResponse: CookieManager.setFromResponse,
    flush: CookieManager.flush,
    removeSessionCookies: CookieManager.removeSessionCookies,
  },
  '@nekori/pluginMetadata': {
    ContentType: PluginContentType,
    ContentWarning: PluginContentWarning,
  },
  '@nekori/webview': {
    solveCloudflare: async () => false,
    solveCloudflareTurnstile: async () => {
      throw new Error('solveCloudflareTurnstile not implemented');
    },
  },
};

const plugins = new Map<string, Plugin>();

function makeRequire(runtimeKey: string): (name: string) => unknown {
  return (name: string) => {
    if (name === '@libs/storage') {
      return storageModule(runtimeKey);
    }
    if (name === '@nekori/webview') {
      return webviewModuleFor(
        nekoriPackages[name] as Record<string, unknown>,
        () => plugins.get(runtimeKey)?.site,
        nativeFetchViaWebview,
      );
    }
    const module = nekoriPackages[name] ?? packages[name];
    if (module === undefined) {
      console.warn(
        `Plugin "${runtimeKey}" tried to require unknown module "${name}"`,
      );
    }
    return module;
  };
}

export async function initPlugin(
  pluginId: string,
  rawCode: string,
  runtimeKey: string = pluginId,
  validateId: boolean = true,
): Promise<Plugin> {
  await hydratePluginStorage(pluginId, runtimeKey);
  try {
    const sourceUrl = `lnreader-plugin://${encodeURIComponent(runtimeKey)}.js`;
    const plugin = Function(
      'require',
      'module',
      `const exports = module.exports = {};
      ${rawCode};
      return exports.default;
      //# sourceURL=${sourceUrl}`,
    )(makeRequire(runtimeKey), {}) as Plugin | undefined;

    if (!plugin) {
      throw new Error(`Plugin "${pluginId}" evaluated but exported no default`);
    }
    if (validateId && plugin.id !== pluginId) {
      throw new Error(
        `Plugin id mismatch: expected "${pluginId}", got "${plugin.id}"`,
      );
    }

    if (
      plugin.minApiVersion !== undefined &&
      (!Number.isInteger(plugin.minApiVersion) ||
        plugin.minApiVersion < 1 ||
        plugin.minApiVersion > NEKORI_API_VERSION)
    ) {
      throw new Error(
        'Unsupported Nekori API version: ' + plugin.minApiVersion,
      );
    }

    if (!plugin.imageRequestInit) {
      plugin.imageRequestInit = {
        headers: { 'User-Agent': getUserAgent() },
      };
    } else {
      if (!plugin.imageRequestInit.headers) {
        plugin.imageRequestInit.headers = {};
      }

      const hasUserAgent = Object.keys(plugin.imageRequestInit.headers).some(
        header => header.toLowerCase() === 'user-agent',
      );

      if (!hasUserAgent) {
        plugin.imageRequestInit.headers['User-Agent'] = getUserAgent();
      }
    }

    const pluginNormalize = normalizeLoadedPluginMetadata(plugin);

    plugins.set(runtimeKey, pluginNormalize);
    return pluginNormalize;
  } catch (error) {
    removePluginStorageContext(runtimeKey);
    throw error;
  }
}

export function getPlugin(runtimeKey: string): Plugin {
  const plugin = plugins.get(runtimeKey);
  if (!plugin) {
    throw new Error(`Plugin "${runtimeKey}" is not loaded`);
  }
  return plugin;
}

export function resolvePluginUrl(
  runtimeKey: string,
  path: string,
  isNovel?: boolean,
): string {
  if (isUrlAbsolute(path)) {
    return path;
  }

  let plugin: Plugin;
  try {
    plugin = getPlugin(runtimeKey);
    if (plugin.resolveUrl) {
      return plugin.resolveUrl(path, isNovel);
    }
  } catch {
    return path;
  }

  return plugin.site + path;
}

export async function evaluatePlugin(
  runtimeKey: string,
  expression: string,
): Promise<unknown> {
  const plugin = getPlugin(runtimeKey);
  const result = Function(
    'plugin',
    `return (${expression});`,
  )(plugin) as unknown;
  return Promise.resolve(result);
}

export function removePlugin(runtimeKey: string): void {
  const plugin = plugins.get(runtimeKey);
  plugins.delete(runtimeKey);
  if (plugin) {
    removePluginStorageContext(runtimeKey);
  }
}
