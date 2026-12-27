# Android reader host

This directory installs `@nekori/reader` and packages its exports for Android WebView. Author and
test the TypeScript reader in **NekoriReader**. The older `src/`, `test/` and suite runners here
are not inputs to the Android asset build or the current npm test scripts. For the API and ESM
embedding example, see the installed package's `README.md` or the pinned NekoriReader revision.

## Prepare and check

Use Node 24, npm and Git. Run these commands from the Android repository root for manual setup.

```sh
npm --prefix app/tools/reader-runtime run setup
npm --prefix app/tools/reader-runtime run check
```

[prepare-reader.mjs](prepare-reader.mjs) reads `file:.reader/<40-character-sha>.tgz` from
[package.json](package.json), fetches that GitHub commit into a temporary checkout, verifies HEAD,
installs its locked dependencies, builds and packs it. `setup` then runs `npm ci --ignore-scripts`
here to verify the archive against [package-lock.json](package-lock.json) and install the host.
Gradle runs `ensureReaderRuntime` before packaging. It compares the installed revision and integrity
with the lockfile and reuses a matching archive when reinstalling. If the archive is missing or
stale, Gradle runs `setup` online. A fresh checkout needs network access. No sibling checkout is used.

- `npm run check` (also `npm test`) runs [android-assets.test.mjs](android-assets.test.mjs):
  byte comparisons under `dist/check/`, dependency input resolution including VanJS, and output
  path rejection. Run these shorter commands from this directory.
- Optional `npm run browser` runs only the [background fixture](../reader-background-test.mjs)
  against the installed reader and CSS. It uses Playwright's `chrome` channel (installed Chrome)
  and synthetic images. Run the full browser suite in NekoriReader.

## Asset and document contracts

[Gradle](../../build.gradle.kts) runs `build<Variant>ReaderRuntime` on the installed package.
[build.mjs](build.mjs) writes `reader.js`, `download.js`, `skeleton.js`, `styles.css` renamed to
`reader.css`, and `skeleton.css` under `app/build/generated/assets/reader-runtime/<variant>/novel-reader/`.
The separate `app/build/generated/reader-runtime/<variant>/reader-metafile.json` feeds
[JS license generation](../generate-shipped-js-licenses.mjs). Standalone `npm run build` defaults
to `dist/novel-reader/` and `dist/reader-metafile.json` here.

Before copying, the script compares `hls.min.js`, `videojs.min.js` and `shipped-libraries.json`
byte for byte with the package's vendor exports. Android ships the existing media assets once.
If the check fails, reconcile the [vendor build](../videojs-bundle/README.md) and the reader pin.

[NovelReaderBridge](../../src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/text/webview/NovelReaderBridge.kt)
requires WebView 138.0.7204.181 or newer with Web Message Listener support. Each document gets a
fresh ID and protocol v1 transport. [NovelWebViewDocumentBuilder](../../src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/text/webview/NovelWebViewDocumentBuilder.kt)
places `#nekori-reader-config` before `reader.js` and loads HLS then Video.js for video chapters.
Source scripts use `window.nekori`. The [headless downloader](../../src/main/java/eu/kanade/tachiyomi/data/download/video/VideoChapterDownloader.kt)
loads HLS and `download.js` instead.

## Update the pin

Replace the SHA in the `@nekori/reader` dependency with a published NekoriReader commit. From this
directory, regenerate the archive and lock entry, then verify a clean host install:

```sh
npm run pack:reader
npm install --package-lock-only --ignore-scripts
npm ci --ignore-scripts
npm run check
```

Review the resolved filename and integrity alongside the Electron consumer. Keep the manifest and
lockfile together; `.reader/`, `node_modules/` and `dist/` are generated.
