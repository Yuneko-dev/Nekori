# Cheerio bundle (legacy QuickJS tool)

This tool targeted the retired QuickJS plugin host. Current Android plugins use the
[React Native/Hermes host](../../../js-runtime/src/plugins/pluginHost.ts) and `@nekori/api`.
Neither plugin setup nor the [WebView reader build](../reader-runtime/README.md) uses this tool.

## Historical build

For reproduction only, use a disposable checkout. [build.mjs](build.mjs) writes directly to
`app/src/main/assets/js/vendor/cheerio.bundle.js`. This asset is not tracked; generating it in a
working Android checkout would add an unused file to the app's asset tree.

```sh
cd app/tools/cheerio-bundle
npm install
npm run build
```

[entry.js](entry.js) wraps Cheerio's `load(html, options, true)` as `globalThis.__realCheerio.load`.
esbuild emits a minified browser IIFE targeting ES2020 with `process` and `global` shims.
The [manifest](package.json) uses version ranges and the tool ignores its npm lockfile, so a new
install may resolve different versions from the historical build.
