import type { WebViewBackend } from '@nekori/api';

import type { Spec } from '../../../specs/NativeHostApi';

// Resolve only during a plugin operation, after the headless runtime's ready handshake.
const host = (): Spec => require('../../../specs/NativeHostApi').default;

/** Only transport belongs to the app; scripts, API and LNReader adaptation are shared. */
export const nativeWebViewBackend: WebViewBackend = {
  open: (id, options) => host().webViewOpen(id, JSON.stringify(options)),
  command: (id, command) => host().webViewCommand(id, JSON.stringify(command)),
  close: id => host().webViewClose(id),
  onClosed(id, listener) {
    const subscription = host().onWebViewClosed(event => {
      if (event.id === id) listener(event.code, event.message);
    });
    return () => subscription.remove();
  },
};
