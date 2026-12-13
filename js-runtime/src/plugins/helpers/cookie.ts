// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Preeternal

import CookieManagerNative, {
  type Cookie,
  type Cookies,
  type CookieSameSite,
  type CookieSnapshot,
  type PreparedCookieWrite,
} from '../../../specs/NativeCookieManager';

export type IOSCookieStore = 'foundation' | 'webKit' | 'both';

export type RemoveSessionCookiesOptions = {
  iosCookieStore?: IOSCookieStore;
};

/** Host-only injected boundary. The package supplies policy/generation ownership, not this adapter. */
export interface NativeCookieBindings {
  readArray(
    url: string,
    useWebKit?: boolean,
  ): Promise<readonly CookieSnapshot[]>;
  prepareSet(
    url: string,
    cookie: Cookie,
    useWebKit?: boolean,
  ): Promise<Readonly<PreparedCookieWrite>>;
  prepareSetFromResponse(
    url: string,
    header: string,
  ): Promise<Readonly<PreparedCookieWrite>>;
  commit(prepared: Readonly<PreparedCookieWrite>): Promise<boolean>;
  flush(): Promise<void>;
}

async function safeNativeCall<T>(call: () => Promise<T>): Promise<T> {
  try {
    return await call();
  } catch {
    // Native parser/provider exceptions can contain entire authored headers. Do not attach a cause.
    throw new Error('Native cookie operation failed');
  }
}

function snapshotPrepared(
  value: PreparedCookieWrite,
): Readonly<PreparedCookieWrite> {
  const { url, header, domain, hostOnly, path } = value;
  if (
    typeof url !== 'string' ||
    typeof header !== 'string' ||
    typeof domain !== 'string' ||
    !domain ||
    typeof hostOnly !== 'boolean' ||
    typeof path !== 'string'
  ) {
    throw new Error('Invalid native cookie preparation');
  }
  return Object.freeze({ url, header, domain, hostOnly, path });
}

export const nativeCookieBindings: NativeCookieBindings = Object.freeze({
  async readArray(url: string, useWebKit = false) {
    const cookies = await safeNativeCall(() =>
      CookieManagerNative.getAsArray(url, useWebKit),
    );
    return Object.freeze(
      cookies.map(cookie => {
        const { name, value } = cookie;
        if (typeof name !== 'string' || typeof value !== 'string') {
          throw new Error('Invalid native cookie read');
        }
        const snapshot: CookieSnapshot = { name, value };
        for (const key of ['domain', 'path', 'expires', 'version'] as const) {
          const attribute = cookie[key];
          if (attribute !== undefined && attribute !== null) {
            if (
              typeof attribute !== 'string' ||
              (key === 'domain' && !attribute)
            ) {
              throw new Error('Invalid native cookie read');
            }
            snapshot[key] = attribute;
          }
        }
        for (const key of ['secure', 'httpOnly', 'hostOnly'] as const) {
          const attribute = cookie[key];
          if (attribute !== undefined && attribute !== null) {
            if (typeof attribute !== 'boolean') {
              throw new Error('Invalid native cookie read');
            }
            snapshot[key] = attribute;
          }
        }
        const sameSite = cookie.sameSite;
        if (sameSite !== undefined && sameSite !== null) {
          if (!['lax', 'strict', 'none'].includes(sameSite)) {
            throw new Error('Invalid native cookie read');
          }
          snapshot.sameSite = sameSite;
        }
        return Object.freeze(snapshot);
      }),
    );
  },
  async prepareSet(url: string, cookie: Cookie, useWebKit = false) {
    return snapshotPrepared(
      await safeNativeCall(() =>
        CookieManagerNative.prepareCookieSet(url, cookie, useWebKit),
      ),
    );
  },
  async prepareSetFromResponse(url: string, header: string) {
    return snapshotPrepared(
      await safeNativeCall(() =>
        CookieManagerNative.prepareCookieSetFromResponse(url, header),
      ),
    );
  },
  async commit(prepared: Readonly<PreparedCookieWrite>) {
    const { url, header } = prepared;
    return safeNativeCall(() =>
      CookieManagerNative.setFromResponse(url, header),
    );
  },
  async flush() {
    await safeNativeCall(() => CookieManagerNative.flush());
  },
});

const removeSessionCookies = (
  options: RemoveSessionCookiesOptions = {},
): Promise<boolean> => {
  switch (options.iosCookieStore ?? 'both') {
    case 'foundation':
      return CookieManagerNative.removeSessionCookies(true, false);
    case 'webKit':
      return CookieManagerNative.removeSessionCookies(false, true);
    case 'both':
      return CookieManagerNative.removeSessionCookies(true, true);
    default:
      return Promise.reject(
        new Error('iosCookieStore must be "foundation", "webKit", or "both"'),
      );
  }
};

const CookieManager = {
  getAll: (useWebKit = false) => CookieManagerNative.getAll(useWebKit),
  getAllAsArray: (useWebKit = false) =>
    CookieManagerNative.getAllAsArray(useWebKit),
  clearAll: (useWebKit = false) => CookieManagerNative.clearAll(useWebKit),
  clearAllStores: () => CookieManagerNative.clearAllStores(),
  get: (url: string, useWebKit = false) =>
    CookieManagerNative.getCookies(url, useWebKit),
  getAsArray: (url: string, useWebKit = false) =>
    CookieManagerNative.getAsArray(url, useWebKit),
  getCookieHeader: (url: string, useWebKit = false) =>
    CookieManagerNative.getCookieHeader(url, useWebKit),
  set: (url: string, cookie: Cookie, useWebKit = false) =>
    CookieManagerNative.setCookie(url, cookie, useWebKit),
  clearByName: (url: string, name: string, useWebKit = false) =>
    CookieManagerNative.clearByName(url, name, useWebKit),
  // Upstream guards this with `Platform.OS === 'android'`. This runtime only ever runs on Android,
  // and the guard was the sole reason to import from the `react-native` barrel — which costs the
  // bundle every RN component. See the note in specs/NativeHostApi.ts.
  flush: () => CookieManagerNative.flush(),
  removeSessionCookies,
  setFromResponse: (url: string, cookie: string) =>
    CookieManagerNative.setFromResponse(url, cookie),
  /**
   * @deprecated Make the request with `fetch`/Axios and then call `get()`.
   * This upstream-compatible method performs its own GET request.
   */
  getFromResponse: (url: string) => CookieManagerNative.getFromResponse(url),
};

export type { Cookie, Cookies, CookieSameSite };
export default CookieManager;
