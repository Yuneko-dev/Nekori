import { PluginError } from '@nekori/api/plugin';

import type { JsCommand, Spec } from '../../specs/NativeHostApi';

export type HandlerContext = Readonly<{
  requestId: string;
  signal: AbortSignal;
  sessionId?: string;
}>;

export type Handler = (
  args: unknown,
  context: HandlerContext,
) => unknown | Promise<unknown>;

type EncodedHandler = (
  args: unknown,
  context: HandlerContext,
) => string | Promise<string>;

const handlers = new Map<string, EncodedHandler>();

export function registerHandler(method: string, handler: Handler): void {
  handlers.set(method, async (args, context) =>
    JSON.stringify((await handler(args, context)) ?? null),
  );
}

export function registerTextHandler(method: string, handler: Handler): void {
  handlers.set(method, async (args, context) => {
    const result = await handler(args, context);
    if (typeof result !== 'string') {
      throw new TypeError(`Handler "${method}" did not return text`);
    }
    return result;
  });
}

/**
 * Resolved lazily, never at module scope.
 *
 * `TurboModuleRegistry.getEnforcing` runs when `specs/NativeHostApi` is first evaluated. Importing it
 * at the top of the bundle means that happens *during* bundle evaluation, before the TurboModule
 * registry is populated, and React Native aborts the process with
 * "[runtime not ready]: 'NativeHostApi' could not be found".
 */
function nativeHostApi(): Spec {
  return require('../../specs/NativeHostApi').default as Spec;
}

function encodeRejectionStack(error: unknown): string {
  const stack = error instanceof Error ? error.stack ?? '' : '';
  if (!error || typeof error !== 'object') {
    return stack;
  }
  const { code, status, url } = error as {
    code?: unknown;
    status?: unknown;
    url?: unknown;
  };
  const hasCode = typeof code === 'string' && code.length > 0;
  // Older plugins may supply only the SDK error code. Preserve an explicit status.
  const httpStatus =
    typeof status === 'number' && Number.isFinite(status)
      ? status
      : code === PluginError.RateLimited
      ? 429
      : undefined;
  const hasUrl = typeof url === 'string' && url.length > 0;
  if (!hasCode && httpStatus === undefined && !hasUrl) {
    return stack;
  }
  const meta = JSON.stringify({
    code: hasCode ? code : undefined,
    status: httpStatus,
    url: hasUrl ? url : undefined,
  });
  return stack
    ? `[NekoriPluginError:${meta}]\n${stack}`
    : `[NekoriPluginError:${meta}]`;
}

/** Pure transport seam; no native module is resolved until startBridge subscribes. */
export function createCommandDispatcher(
  api: Pick<Spec, 'resolve' | 'reject'>,
): (command: JsCommand) => void {
  const inFlight = new Map<string, AbortController>();
  const reportFailure = () => {
    console.error('[nekori] invalid or failed bridge control');
  };

  return command => {
    const { id } = command;
    // Never round a Long through Number, or retain a cancellation history/tombstone map.
    if (
      typeof id !== 'string' ||
      !/^[1-9][0-9]*$/.test(id) ||
      id.length > 19 ||
      (id.length === 19 && id > '9223372036854775807')
    ) {
      reportFailure();
      return;
    }
    if (command.kind === 'cancel') {
      if (
        command.method !== undefined ||
        command.args !== undefined ||
        command.sessionId !== undefined
      ) {
        reportFailure();
        return;
      }
      const controller = inFlight.get(id);
      if (controller) {
        inFlight.delete(id);
        controller.abort();
      }
      return;
    }
    if (command.kind !== 'invoke' || inFlight.has(id)) {
      // A duplicate cannot reject using its shared id: that would settle the original waiter.
      reportFailure();
      return;
    }

    const controller = new AbortController();
    inFlight.set(id, controller); // Before handler bootstrap, JSON parsing or the first await.
    const ownsResult = () =>
      inFlight.get(id) === controller && !controller.signal.aborted;
    const run = async () => {
      try {
        const { method, args, sessionId } = command;
        if (
          typeof method !== 'string' ||
          method.length === 0 ||
          typeof args !== 'string' ||
          (sessionId !== undefined &&
            (typeof sessionId !== 'string' || sessionId.trim().length === 0))
        ) {
          throw new TypeError('Invalid bridge invocation');
        }
        const context: HandlerContext = Object.freeze({
          requestId: id,
          signal: controller.signal,
          ...(sessionId === undefined ? {} : { sessionId }),
        });
        const handler = handlers.get(method);
        if (!handler) throw new Error(`No handler registered for "${method}"`);
        const payload = await handler(
          args === '' ? undefined : JSON.parse(args),
          context,
        );
        if (ownsResult()) api.resolve(id, payload);
      } catch (error) {
        if (ownsResult()) {
          api.reject(
            id,
            error instanceof Error ? error.message : String(error),
            encodeRejectionStack(error),
          );
        }
      } finally {
        if (inFlight.get(id) === controller) inFlight.delete(id);
      }
    };
    // The handler/finalizer remains observed even after native stops waiting. This is not drain.
    void run().catch(reportFailure);
  };
}

/**
 * Subscribes to commands and tells Kotlin it is safe to send them.
 *
 * Runs from `setImmediate`, so it executes after the bundle has finished evaluating and the React
 * Native instance is initialised — the earliest point at which the TurboModule can be resolved.
 * Kotlin does not guess at that timing: it waits for `ready()`.
 */
export function startBridge(): void {
  setImmediate(() => {
    try {
      const api = nativeHostApi();
      api.onCommand(createCommandDispatcher(api));
      api.ready();
    } catch (error) {
      // Nothing can be reported through the bridge — this *is* the bridge failing to come up. Kotlin
      // sees it as the ready() timeout, so leave a line saying what actually happened.
      console.error('[nekori] bridge bootstrap failed', error);
    }
  });
}
