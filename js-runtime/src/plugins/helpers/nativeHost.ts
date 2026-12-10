import type { Spec } from '../../../specs/NativeHostApi';

function nativeHostApi(): Spec {
  return require('../../../specs/NativeHostApi').default as Spec;
}

export function getUserAgent(): string {
  return nativeHostApi().getUserAgent();
}

export function nativeFetchViaWebview(
  url: string,
  waitForSelector: string,
  timeoutMs: number,
  settleMs: number,
  userAgent: string,
): Promise<string> {
  return nativeHostApi().fetchViaWebview(
    url,
    waitForSelector,
    timeoutMs,
    settleMs,
    userAgent,
  );
}
