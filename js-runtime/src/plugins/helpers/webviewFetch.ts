/**
 * `fetchPage` from `@nekori/webview`: reads a page of the plugin's own site in the app's shared
 * hidden WebView, for sites that build their text with JavaScript or sit behind a Cloudflare check
 * that passes on its own.
 */

export interface WebviewFetchOptions {
  /** Wait until an element matching this selector has text. */
  waitForSelector?: string;
  /** Give up after this long (default 30 s, at most 120 s); the page is returned with `ok: false`. */
  timeoutMs?: number;
  /** Extra wait once the page is ready (default 300 ms, at most 5 s). */
  settleMs?: number;
  /** Defaults to the app's user agent, the one `fetchApi` sends. */
  userAgent?: string;
}

export interface WebviewFetchResult {
  ok: boolean;
  url: string;
  html: string;
  title: string;
}

/** The native call: url, selector, timeout, settle, user agent, answering JSON. */
export type NativeWebviewFetch = (
  url: string,
  waitForSelector: string,
  timeoutMs: number,
  settleMs: number,
  userAgent: string,
) => Promise<string>;

const ORIGIN_PATTERN =
  /^(https?):\/\/(?:[^/?#@]*@)?(\[[^\]]+\]|[^/?#:]+)(?::(\d*))?(?=[/?#]|$)/i;

/** `scheme://host[:port]` in lower case, or undefined for anything but an http(s) URL. */
export function originOf(url: string): string | undefined {
  const match = ORIGIN_PATTERN.exec(url.trim());
  if (!match) return undefined;
  const scheme = match[1].toLowerCase();
  const host = match[2].toLowerCase();
  const port = match[3];
  const defaultPort = scheme === 'https' ? '443' : '80';
  return `${scheme}://${host}${port && port !== defaultPort ? `:${port}` : ''}`;
}

/** Throws unless `url` is http(s) and on the same origin as the plugin's `site`. */
export function validateSameOriginUrl(url: string, site?: string): string {
  if (!site) {
    throw new Error('fetchPage: plugin site is not configured');
  }
  if (typeof url !== 'string' || !url.trim()) {
    throw new Error('fetchPage: invalid URL');
  }
  const target = originOf(url);
  if (!target) {
    throw new Error(
      /^[a-z][a-z0-9+.-]*:/i.test(url.trim()) && !/^https?:/i.test(url.trim())
        ? 'fetchPage: unsupported protocol'
        : 'fetchPage: invalid URL',
    );
  }
  const siteOrigin = originOf(site);
  if (!siteOrigin) {
    throw new Error('fetchPage: plugin site is not configured');
  }
  if (target !== siteOrigin) {
    throw new Error(
      `fetchPage: cross-origin URL (${target}) is not allowed for ${siteOrigin}`,
    );
  }
  return url.trim();
}

function finiteOr(value: unknown, fallback: number): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : fallback;
}

export async function fetchPageForSite(
  url: string,
  site: string | undefined,
  options: WebviewFetchOptions | undefined,
  native: NativeWebviewFetch,
): Promise<WebviewFetchResult> {
  const target = validateSameOriginUrl(url, site);
  const raw = await native(
    target,
    typeof options?.waitForSelector === 'string' ? options.waitForSelector : '',
    finiteOr(options?.timeoutMs, 0),
    finiteOr(options?.settleMs, -1),
    typeof options?.userAgent === 'string' ? options.userAgent : '',
  );
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    throw new Error('fetchPage: malformed answer from the app');
  }
  const result = parsed as Partial<WebviewFetchResult> | null;
  if (
    !result ||
    typeof result.ok !== 'boolean' ||
    typeof result.html !== 'string'
  ) {
    throw new Error('fetchPage: malformed answer from the app');
  }
  return {
    ok: result.ok,
    url: typeof result.url === 'string' && result.url ? result.url : target,
    html: result.html,
    title: typeof result.title === 'string' ? result.title : '',
  };
}

/**
 * `@nekori/webview` as one plugin sees it: the module's other exports, plus `fetchPage` bound to
 * that plugin's site, so a plugin can only read pages of its own site.
 */
export function webviewModuleFor(
  base: Record<string, unknown>,
  site: () => string | undefined,
  native: NativeWebviewFetch,
): Record<string, unknown> {
  return {
    ...base,
    fetchPage: (url: string, options?: WebviewFetchOptions) =>
      fetchPageForSite(url, site(), options, native),
  };
}
