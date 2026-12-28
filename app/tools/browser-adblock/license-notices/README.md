# Registry notice supplements

These published crates omit their repository-level license texts. `write-notices.mjs`
adds the following unmodified upstream notices to the generated Android asset.

- `flatbuffers-25.12.19.txt`: Apache-2.0; Google FlatBuffers commit
  `7e163021e59cca4f8e1e35a7c828b5c6b7915953`, root
  [LICENSE](https://github.com/google/flatbuffers/blob/7e163021e59cca4f8e1e35a7c828b5c6b7915953/LICENSE).
  Copyright 2018 Google Inc. All rights reserved (also in the crate's source headers).
- `jni-sys-macros-0.4.1.txt`: MIT option; jni-sys workspace commit
  `64d77b7a5f119d7b55b4e2c169a4668067ff59e6`, root
  [LICENSE-MIT](https://github.com/jni-rs/jni-sys/blob/64d77b7a5f119d7b55b4e2c169a4668067ff59e6/LICENSE-MIT).
- `seahash-4.1.0.txt`: MIT; original author's shared repository root
  [LICENSE](https://github.com/ticki/tfs/blob/344ce0f56dee996f098d239ccc3515df0f6bb8ad/LICENSE).
  SeaHash was originally published from that repository's `seahash/` directory.
  The 4.1.0 crate manifest declares MIT and credits Ticki and Tom Almeida;
  its newer GitLab repository is listed in the generated notice as well.

`cesu8` includes COPYRIGHT-RUST.txt rather than LICENSE; that notice is included
from the crate itself. The full Apache-2.0 text appears with the other dependency
notices in the same generated asset.
