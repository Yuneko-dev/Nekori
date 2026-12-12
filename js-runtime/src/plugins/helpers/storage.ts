import { createStorageBindings } from '@nekori/api/react-native/storage';

import type { Spec } from '../../../specs/NativeHostApi';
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
