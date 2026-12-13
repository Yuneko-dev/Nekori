# Android DevTools (Lite)

The final Reader overflow action (below Chapter summary) opens the genuine Chii
DevTools Frontend. The ordinary browser WebView has no embedded debugger action.
Split mode resizes the native Reader pane, including its chrome, and DevTools into
separate parts of the window. Drag the handle between 10% and 90%, use Layers to
switch to overlay (Reader stays full size), and Swap to put DevTools above/below
the Reader. The same frontend/session survives resize, mode changes, swapping and
rotation. The handle also supports accessible progress adjustment.
The compact toolbar is 28dp high with 16dp icons, matching the frontend's controls.
The keyboard icon at its left toggles two rows of extra keys: Escape, slash, minus,
Home, Up, End, Page Up / Tab, Ctrl, Alt, Left, Down, Right, Page Down.
Ctrl and Alt apply to the next key, then release automatically (including their selected UI).
Tap again to cancel; hiding the panel releases both.
Extra keys and modified Android keyboard input go only to the frontend WebView.
Repeating the menu action while open is a no-op. The original DevTools toolbar Close
button or Android Back ends the session and restores the full Reader; the menu can
then reopen it. There is no custom title or floating launcher. Only en-US is bundled.
Device emulation, screencast, throttling and Chromium Issues descriptions are excluded.
The retained panels are Elements, Console, Sources (Page/Snippets) and Application.
Network, Elements Layout and their commands/preferences are removed from the source
and tree-shaken from the distribution. Shared resource models and Application's
Cache Storage preview remain available.
Settings retains supported frontend Preferences and Shortcuts. Eruda is not included.
Chrome remote debugging, a remote server and runtime asset downloads are unnecessary.

The inspected document receives Chobitsu on demand. A fresh, random session nonce
binds an Android WebMessagePort to that document. A separate WebView hosts the packaged
frontend directly at `https://nekori.devtools`, without an iframe or postMessage host
wrapper. The upstream EmbeddedConnection uses `__chiiNativeTransport` when present;
only the exact-origin main frame can use the native relay. The normal iframe demo
continues to use the original postMessage connection.
The frontend WebView blocks all requests outside its packaged asset subtree.
Closing DevTools, document navigation or target detachment ends the connection.
The inspected page remains loaded, and the reader's `window.nekori` bridge is untouched.
Chobitsu 1.8.6 has no teardown API: its wrappers, observers and captured data remain
in the document until reload. Closing disconnects the native transport and destroys
the frontend; reopening reuses the backend to avoid double wrapping. Reload the target
page to remove Chobitsu completely.

Console, DOM/CSS, Sources Page/Snippets and supported browser storage use Chobitsu's
real CDP implementation. Engine breakpoints remain unsupported.

## Building and updating the frontend

[dist.lock.json](dist.lock.json) records the frontend repository and a full **dist commit SHA**.
Its `commit` pins a published distribution; updates require changing this lock explicitly.
Android asset preparation fails before accessing Git when this pin is absent or invalid.
There is no latest-version or checked-in-asset fallback. A `chii` source SHA is not
a dist SHA and is rejected if it is outside dist history.

After the frontend publishes a clean release to `dist`, update `commit` in the lock.
The distribution's `manifest.json` separately records `sourceRevision` and must report
`sourceDirty: false`. Do not use that source revision as the distribution pin. No frontend
source checkout or depot_tools is needed to build Nekori. Git and Node must be on PATH.
The shared [Gradle task](../../build.gradle.kts) `:app:prepareDevToolsAssets` invokes
[prepare-assets.mjs](prepare-assets.mjs) and [import-assets.mjs](import-assets.mjs) to:

1. Clone only `dist`, initially at depth 1, without tags or source branches.
2. Deepen only dist history if needed to locate an older pin; check out that exact
   commit detached. Never fetch an arbitrary SHA from another branch.
3. Verify the clean-build marker, required assets, paths and SHA-256 manifest before
   replacing generated assets. Disable Git newline conversion to preserve their bytes.
4. Put frontend, Chobitsu, manifest and licenses in
   `app/build/generated/assets/devtools/devtools-lite/`. Gradle packages them and
   generates the license list from that same manifest for every variant.

The reusable Git cache is under `.gradle/devtools-dist/`. A cached pin can build
offline. Both the cache and generated assets are ignored by Git. Only the native
`android.html` and `target.js` hosts remain in `app/src/main/assets/devtools-lite/`;
the imported copies have been removed and that directory ignores other assets.
Frontend dependency notices are maintained in its `scripts/chii/THIRD-PARTY-NOTICES.txt`
and published with the distribution. Runtime still loads packaged assets entirely offline.

## Verification

From the Android repository root, run the fixture checks without a published repository:

```sh
node --test app/tools/devtools-lite/check-assets.test.mjs
node app/tools/devtools-lite/test-dist.mjs
```

The first command checks locale, license, exclusion and digest failures against synthetic
assets. The second uses local Git fixtures to check pin enforcement, old pins, dist-only object
downloads, wrong-branch rejection, offline reuse, stale-file removal and corrupt hashes.
It prints a temporary lock usable with `-PdevToolsLockFile=ABSOLUTE_TEST_LOCK_PATH`
to verify the real Gradle preparation task. That explicit override is for local
verification; it does not alter the checked-in lock. Fixture assets are not a usable UI.

With the Android project's Gradle prerequisites installed, check the real distribution
(use `.\gradlew.bat` on Windows):

```sh
./gradlew :app:prepareDevToolsAssets
node app/tools/devtools-lite/check-assets.mjs
```

[check-assets.mjs](check-assets.mjs) checks manifest digests, excluded asset paths, the
en-US-only locale directory, `target.js` syntax and nonempty notices. The [JS license
generator](../generate-shipped-js-licenses.mjs) also calls it. These checks do not open the UI.

For native changes, compile `:app:compileDebugKotlin` and `:app:compileDebugAndroidTestKotlin`.
Device verification with a real frontend covers offline connectivity and isolation
(`DevToolsLiteTest`), menus, resizing, rotation and teardown (`DevToolsLiteMenuTest`),
console typing and IME focus (`DevToolsLiteInputTest`), and key routing and modifier
release (`DevToolsKeyPanelTest`). See the [instrumentation tests](../../src/androidTest/java/eu/kanade/tachiyomi/ui/webview/).
