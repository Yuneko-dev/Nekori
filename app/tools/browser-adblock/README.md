# Browser network filtering

Brave `adblock` 0.14.0 runs through a small JNI wrapper. Gradle's `buildBrowserAdBlock`
task builds `libnekori_adblock.so` for `reactNativeArchitectures` (armv7, arm64 and
x86_64), using the app's NDK pin and Android API 26. ELF loads use 16 KiB alignment.
JNI libraries and registry license texts are generated under `app/build/` and added
through AGP's generated-source APIs. No prebuilt binary is committed.

Install rustup and keep its Cargo proxy and Node on PATH. Run the first Gradle
build online with rustup auto-install enabled. On x64 Windows, Gradle's build
script selects the GNU host for the version in `rust-toolchain.toml` and adds
the requested Android targets. No Visual C++ linker or directory override is
needed. The selection applies only to this build. If you set `RUSTUP_TOOLCHAIN`
yourself, install that toolchain, its host linker and Android targets yourself.

From the repository root:

```sh
./gradlew :app:buildBrowserAdBlock
./gradlew :app:testDebugUnitTest --tests '*BrowserAdBlockTest'
```

Use Gradle `--offline` after crates, toolchain and targets have been cached.
Builds never download filter lists. CI installs the pinned toolchain from this
directory and runs `cargo test --locked`. For standalone tests on Windows without
MSVC, run `cargo +<version>-x86_64-pc-windows-gnu test --locked` here after
the Gradle build, using the version in `rust-toolchain.toml`.

`lists.lock.json` records source revisions and SHA-256 for the unmodified EasyList
and ABPVN snapshots in `app/src/main/assets/browser-adblock/`. The build verifies
the bytes. Update the list, hash, revision and notices together. The `.gitattributes`
file disables checkout newline conversion so hashes survive Windows checkouts.
EasyList is used under its GPLv3-or-later option; ABPVN is GPLv3. They remain
separate editable data with their full license, copyright and source notices.
The MPL-2.0 Rust engine is unmodified; Cargo.lock pins its published source/checksum.
`RUST-NOTICES.txt` includes full notices for all locked registry dependencies,
including build/host-only packages, generated from their exact registry sources.

`BrowserAdBlock.prepare(context)` loads the library and parses both lists on
Dispatchers.Default under a coroutine mutex, once per process. The Browser must
await it before the first load or handing over a popup WebView. The native engine
has `single-thread` disabled and a mutex for Chromium request callbacks. It stays
alive across window closure, so pending callbacks never use freed native state.
Initialization failure propagates to the Browser, which can report it and allow
normal loading. Request callbacks never initialize or parse lists.

`intercept(request, documentUrl)` only considers HTTP(S) subresources with a known
HTTP(S) document in the calling window. Main frames and unsupported schemes pass
through. Use the window's thread-safe navigation snapshot, never `WebView.url`
from the worker callback. Engine `should_block()` preserves exception semantics.
Blocked requests receive an empty 204; other requests return null for WebView's
normal loading. Request method is passed through, including POST subresources.

Limits: WebView exposes neither the actual resource type nor the initiating frame.
Sec-Fetch-Dest is preferred; Accept/X-Requested-With/suffixes are approximate
fallbacks. Extensionless fetch/XHR can remain `other`; nested frames are checked
against their window's top-level document. WebView only reports an initial URL for
redirects. Service workers, WebSockets and traffic outside this callback are not
covered. There is no ServiceWorkerClient, request proxy, cosmetics, scriptlet,
live list update or plugin-network hook. Popup Strict is an independent policy.

Tests cover exceptions, same-CDN chapter assets, resource/third-party scope,
actual bundled lists, concurrent checks and Kotlin eligibility/type mapping.
Device startup/filter latency, RAM, multiwindow/login behavior and false positives
require Browser integration tests; host compilation alone does not verify them.
