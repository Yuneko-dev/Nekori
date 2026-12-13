import { createStorageBindings } from '@nekori/api/react-native/storage';

import type { Spec } from '../../../specs/NativeHostApi';

// Native JSON includes optional protected hostState and a matching hostState mutation. The shared
// factory owns its journal/receipts; this adapter must neither unwrap nor double-encode that value.
export const pluginStorageBindings = createStorageBindings({
  loadPluginStorage: id =>
    (require('../../../specs/NativeHostApi').default as Spec).loadPluginStorage(
      id,
    ),
  applyPluginStorageMutation: (id, mutations) =>
    (
      require('../../../specs/NativeHostApi').default as Spec
    ).applyPluginStorageMutation(id, mutations),
});
