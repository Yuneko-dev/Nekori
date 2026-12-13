// SPDX-License-Identifier: MIT
// Copyright (c) 2026 Preeternal

import { type TurboModule } from 'react-native';
// Deep import — see the note in NativeHostApi.ts.
import * as TurboModuleRegistry from 'react-native/Libraries/TurboModule/TurboModuleRegistry';

export type CookieSameSite = 'lax' | 'strict' | 'none';

export type Cookie = {
  name: string;
  value: string;
  path?: string;
  domain?: string;
  version?: string;
  expires?: string;
  secure?: boolean;
  httpOnly?: boolean;
  sameSite?: CookieSameSite;
  maxAge?: number;
};

/** Read attributes are optional: header-only providers know only name/value. */
export type CookieSnapshot = {
  name: string;
  value: string;
  domain?: string;
  path?: string;
  version?: string;
  expires?: string;
  secure?: boolean;
  httpOnly?: boolean;
  sameSite?: CookieSameSite;
  hostOnly?: boolean;
};

export type PreparedCookieWrite = {
  url: string;
  header: string;
  domain: string;
  hostOnly: boolean;
  path: string;
};

export type Cookies = Record<string, CookieSnapshot>;

export interface Spec extends TurboModule {
  setCookie(url: string, cookie: Cookie, useWebKit?: boolean): Promise<boolean>;
  setFromResponse(url: string, cookie: string): Promise<boolean>;
  prepareCookieSet(
    url: string,
    cookie: Cookie,
    useWebKit?: boolean,
  ): Promise<PreparedCookieWrite>;
  prepareCookieSetFromResponse(
    url: string,
    header: string,
  ): Promise<PreparedCookieWrite>;
  getCookies(url: string, useWebKit?: boolean): Promise<Cookies>;
  getAsArray(
    url: string,
    useWebKit?: boolean,
  ): Promise<ReadonlyArray<CookieSnapshot>>;
  getCookieHeader(url: string, useWebKit?: boolean): Promise<string>;
  /**
   * @deprecated Make the request with `fetch`/Axios and then call `get()`.
   * The native name is retained for upstream API compatibility.
   */
  getFromResponse(url: string): Promise<Cookies>;
  clearAll(useWebKit?: boolean): Promise<boolean>;
  clearAllStores(): Promise<boolean>;
  flush(): Promise<void>;
  removeSessionCookies(
    iosClearFoundation: boolean,
    iosClearWebKit: boolean,
  ): Promise<boolean>;
  getAll(useWebKit?: boolean): Promise<Cookies>;
  getAllAsArray(useWebKit?: boolean): Promise<ReadonlyArray<Cookie>>;
  clearByName(url: string, name: string, useWebKit?: boolean): Promise<boolean>;
}

export default TurboModuleRegistry.getEnforcing<Spec>('CookieManager');
