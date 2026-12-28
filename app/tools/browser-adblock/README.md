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

Browser downloads filter data at runtime. EasyList comes from
`https://easylist.to/easylist/easylist.txt` with a four-day refresh interval.
ABPVN comes from `https://raw.githubusercontent.com/abpvn/abpvn/master/filter/abpvn.txt`
with a one-day interval. Only enabled ad blocking starts downloads.
Last good lists live in the app's private no-backup directory.
Downloads have a 12-second timeout and an 8 MiB limit per list. Basic list validation
and atomic replacement preserve the previous copy on failure. A single available
list is sufficient. EasyList uses its GPLv3-or-later option and ABPVN uses GPLv3.
Their license, copyright and source notices remain in
`app/src/main/assets/browser-adblock/`.
The MPL-2.0 Rust engine is unmodified; Cargo.lock pins its published source/checksum.
`RUST-NOTICES.txt` includes full notices for all locked registry dependencies,
including build/host-only packages, generated from their exact registry sources.

`BrowserAdBlock.prepare(context, client, appScope)` loads the library and installs
available filters, parsing on Dispatchers.Default under a coroutine mutex. With
no cached lists, the first enabled navigation waits for the initial download.
Browser checks list age when first preparing the engine in each app process.
Cached lists work immediately. An in-flight refresh can finish
after Browser closes because the engine is shared. Successful downloads rebuild the
engine. It has `single-thread` disabled and a mutex for Chromium request callbacks. It stays
alive across window closure, so pending callbacks never use freed native state.
Initialization failure or no usable filters is reported by Browser, which allows
normal loading without filtering. Refresh failures retain the last good data.
Request callbacks never download or parse lists.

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
covered. Filtering applies only to user Browser tabs and their child windows.
There is no ServiceWorkerClient, request proxy, cosmetics, scriptlet or
plugin-network hook. Popup Strict is an independent policy.

Tests cover exceptions, same-CDN chapter assets, resource/third-party scope,
concurrent checks, Kotlin eligibility/type mapping and filter-cache updates.
Device startup/filter latency, RAM, multiwindow/login behavior and false positives
require Browser integration tests; host compilation alone does not verify them.
