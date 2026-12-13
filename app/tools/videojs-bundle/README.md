# Video.js reader bundle

Android ships Video.js 10.0.1 and patched hls.js 1.7.3 as offline classic scripts.
[player.js](src/player.js) registers upstream player, skin, HLS and DASH elements and locales.
`@nekori/reader` owns the player DOM, controls and layout CSS. Video chapters load `hls.min.js`
before `videojs.min.js`; headless downloads load only the HLS vendor before `download.js`.

## Verify or rebuild

From this directory, run `npm ci` then `npm run check`. [build.mjs](build.mjs) inspects a fresh
in-memory build for pinned versions, patch anchors, required controls, translation and registration
markers, and unwanted Cast/AirPlay/PiP/Remote Playback code. It rejects extra playback CSS and a
second hls.js. This checks generated code, not playback or equality with the tracked files.

`npm run build` rewrites `videojs.min.js` and `hls.min.js` in `app/src/main/assets/novel-reader/`.
Do not edit minified files by hand. The [HLS source patch](../hls-bundle/hls-1.7.3-nekori.patch)
documents the changes applied in the build to the npm distribution. Keep `nekoriCaptureFragments`
disabled for playback; only the download path has a sink.

## Coordinate vendor changes

The [Android reader host](../reader-runtime/README.md) compares both scripts and
[shipped-libraries.json](shipped-libraries.json) byte for byte with the installed reader. Reconcile
those three files with NekoriReader's `vendor/`, update its `sha256.json` and third-party notices,
then update the Android reader pin. The [license generator](../generate-shipped-js-licenses.mjs)
uses the existing library list if present. `npm run build` does not refresh it; inspect new inputs
with `node build.mjs --check --license-inputs <output-path>` when reviewing dependency changes.

## Media test limitation

The [media harness](test.mjs) behind `npm test` expects `../reader-runtime/dist/index.js` and
`../reader-runtime/dist/assets/download.js` and reads the old local player CSS. The current Android
host build does not produce those paths. A clean host setup alone cannot run this harness against
the pinned reader. Use the shared reader's tests and the host packaging check for their respective
coverage; neither substitutes for end-to-end playback and decoded download tests.

The harness also needs FFmpeg and ffprobe on PATH, Chrome (or `CHROMIUM_PATH`) and an existing
Playwright installation (`PLAYWRIGHT_MODULE` may point to its absolute `index.mjs` path).
