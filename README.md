<div align="center">

<img src="./.github/assets/logo.png" alt="Nekori logo" title="Nekori logo" width="80"/>

# Nekori [App](#)

### Novel reader for LNReader plugins
A personal fork of [Tsundoku](https://github.com/tsundoku-otaku/tsundoku), built around the LNReader plugin ecosystem.

[![GitHub downloads](https://img.shields.io/github/downloads/Yuneko-dev/Nekori/total?label=downloads&labelColor=27303D&color=0D1117&logo=github&logoColor=FFFFFF&style=flat)](https://github.com/Yuneko-dev/Nekori/releases)
[![CI](https://img.shields.io/github/actions/workflow/status/Yuneko-dev/Nekori/build.yml?labelColor=27303D)](https://github.com/Yuneko-dev/Nekori/actions/workflows/build.yml)
[![License: Apache-2.0](https://img.shields.io/github/license/Yuneko-dev/Nekori?labelColor=27303D&color=0877d2)](/LICENSE)

</div>

> [!IMPORTANT]
> **Nekori does not support Kotlin extensions.** Nothing built against `tachiyomix` will load — not
> Tachiyomi's, not Mihon's, not Tsundoku's. Online content sources are **LNReader and Nekori JavaScript plugins**.
>
> So yes: this is a fork of a fork of Tachiyomi that cannot run a single Tachiyomi extension. Funny, isn't it.

> [!WARNING]
> This is a personal fork, made for my own use. It is not a community project and is not recommended for production
> use. Expect breaking changes without notice.

> [!NOTE]  
> This fork uses AI slop.

## Download

[![Nekori Stable](https://img.shields.io/github/release/Yuneko-dev/Nekori.svg?maxAge=3600&label=Stable&labelColor=06599d&color=043b69)](https://github.com/Yuneko-dev/Nekori/releases/latest)

*Requires Android 8.0 or higher and Android System WebView 138.0.7204.181 or newer.*

Nekori installs alongside Tsundoku rather than upgrading it — the application id is `app.yuneko.nekori`. Moving your
library across is a backup and a restore.

## Features

Most of this comes from Tsundoku and, before it, Mihon. Nekori keeps it rather than rebuilds it — the list below is
what the app does, not what this fork added. For the fork's own changes, see
[NEKORI_CHANGELOG.md](./NEKORI_CHANGELOG.md).

<div align="left">

**Sources**

* LNReader plugins, run by a headless React Native + Hermes runtime, against standard `fetch`.
* Nekori API 3 plugins through a reusable SDK/runtime package. LNReader and Nekori v1/v2 plugins normalize privately into the same V3 operations and data. Richer native plugin UI, permissions, new setting lifetimes and native cancellation remain TODO.
* Plugins share the app's user agent and cookie jar, so logins and Cloudflare clearances carry over.
* Install, update and remove plugins from repositories, with plugin details and install state.
* Local reading of content, including EPUB, TXT and HTML.

**Reader**

* Paged and volume novel navigation, a chapter drawer, native find in page, and a font preview in settings.
* Configurable reading margins, volume-key scroll distance and WebView network handling.
* Embedded JavaScript can be disabled independently of reader/plugin scripts. This also blocks embedded
  chapter documents (such as HTML iframes); app-managed video directives keep their own player path.
* Vertical text with right-to-left page turns for EPUB, TXT and source chapters, in any language.
  Select **Vertical text (right to left)** in the reader type settings. Uses one page per screen,
  native vertical punctuation and upright two-digit numbers; HTML can opt other short runs in with
  `<span class="tcy">12</span>` or `text-combine-upright: all`.

**Translation and AI**

* Multiple AI providers, per-provider models, custom headers and user guidelines.
* A separate engine per purpose — chapter text, entry metadata and browse titles can each use a different one.
* Chapter chunking by word or paragraph count, with optional contextual anchoring across a chunk seam.
* Parallel chunk translation under a shared requests-per-minute ceiling.
* Background pre-translation of the next chapter, and chapter summaries.

**Network**

* DNS over HTTPS and DPI bypass, applied locally.
* Domain forwarding rules, and request throttling scoped to plugin traffic so covers, trackers and translation are
  not paced by source settings.
* Optional download-only throttling reuses the same per-source settings to pace chapters instead of individual
  requests, leaving browsing and reading unpaced.

**Library**

* Tracker support: [NovelUpdates](https://www.novelupdates.com/), [NovelList](https://www.novellist.co/) and
  [RanobeDB](https://ranobedb.org/), plus the classics — [MangaBaka](https://mangabaka.org),
  [MyAnimeList](https://myanimelist.net/), [AniList](https://anilist.co/), [Kitsu](https://kitsu.app/),
  [MangaUpdates](https://mangaupdates.com), [Shikimori](https://shikimori.one), [Bangumi](https://bgm.tv/) and
  [Hikka](https://hikka.io/).
* Categories, light and dark themes, and scheduled library updates.
* Read-ahead chapter downloads for offline reading.
* Novel-only backup and restore, plus LNReader backup import.
  AI provider definitions (including custom headers and endpoints) require **Include sensitive settings** in
  backups and sync. Dedicated API keys are private too; task provider references still travel with app settings.
* WebDAV and Google Drive sync for library progress and selected settings.
* Reading statistics: session tracking, publication status and storage breakdowns, and a reading heatmap.
* Discord Rich Presence.

</div>

## Differences from Tsundoku

Tsundoku is a Mihon fork that added novel support while keeping the manga side intact. Nekori drops that side entirely:

* The manga page viewer, the native image decoder and the Fresco stack are gone.
* Kotlin extension discovery and the Shizuku extension installer are gone.
* Firebase configuration is gone, and release telemetry is disabled.
* React Native is the plugin runtime only — the reader itself is a native WebView plus Compose.

Everything else stays. The library, categories, trackers, themes, backups, downloads, statistics and the whole
settings surface are Tsundoku's, and Nekori follows upstream rather than diverging from it — this fork is a narrowing,
not a rewrite.

The full list lives in [NEKORI_CHANGELOG.md](./NEKORI_CHANGELOG.md). [CHANGELOG.md](./CHANGELOG.md) is Tsundoku's own
release record and is kept identical to upstream so it merges cleanly.

The WebView frontend is maintained in [app/tools/reader-runtime](./app/tools/reader-runtime/README.md).
Its TypeScript modules and VanJS widgets build into Android assets and a reusable `@nekori/reader`
package with declarations. The public `window.nekori` API replaces the old frontend globals while
LNReader source-data contracts and saved CSS/JS snippet bytes remain supported. Legacy offline chapter
markers are adapted in memory when loaded; downloaded files are left as stored. Gradle generates the
bundled assets from the TypeScript source.

The plugin SDK/core lives in [NekoriAPI](https://github.com/Yuneko-dev/NekoriAPI/tree/main/packages/api).
`js-runtime/package.json` pins its Git commit and package subdirectory; the lockfile records the
resolved dependency. From this repository root, install it together with the Android host:

```sh
pnpm --dir js-runtime install --frozen-lockfile
```

The allowlisted package preparation builds its ESM/declarations automatically; no sibling checkout
or separate API build is required. Its optional RN entry requires matching native dependencies;
the Android host retains its own patches and pinned RN installation. The portable core alone does
not provide a Windows/Electron host. Source links above show the package repository; use the app
manifest and lockfile for the exact revision installed by local and CI builds.
The pinned revision must be available in that repository before a clean remote install can succeed.

The shared runtime normalizes legacy plugins at load and runs one V3 operation pipeline. Android
maps its canonical results and settings/filter definitions into native models and widgets. The
host keeps native fetch, cookies, user-agent and storage bindings; pure JavaScript libraries belong
to the API package. Its public entries are the root runtime, `/plugin` SDK, `/react-native` factories
and `/react-native/storage`; legacy helper deep imports are not public APIs. The V3-only boundary
exposes frozen canonical source handles and detached metadata, not raw objects, evaluation, legacy
RPC aliases or compatibility fields. Runtime metadata is not an authored manifest: legacy identity
labels and base URLs are preserved without fabricated assets or permissions. Catalog/cache conversion,
receiver state and initial legacy page groups stay package-private; Android receives canonical
catalog/cache envelopes with separate download URLs and installed-file references. Existing raw
paths, settings keys and chapter policies remain supported. This refactor checkpoint still awaits
final native validation; package and JS host checks do not establish device compatibility.

## Contributing

[Code of conduct](./CODE_OF_CONDUCT.md) · [Contributing guide](./CONTRIBUTING.md)

This is a personal project rather than a community fork, so it does not have a dedicated Discord server or
translation project yet. Questions and bug reports are welcome in
[Discussions](https://github.com/Yuneko-dev/Nekori/discussions) or
[Issues](https://github.com/Yuneko-dev/Nekori/issues); I will try to respond as soon as I can.

### Credits

Nekori exists because of work done elsewhere:

* [Mihon](https://github.com/mihonapp/mihon) and [Tachiyomi](https://github.com/tachiyomiorg/tachiyomi) — the app this
  is descended from.
* [Tsundoku](https://github.com/tsundoku-otaku/tsundoku) — the novel support this fork is built on.
* [LNReader](https://github.com/LNReader/lnreader) — the plugin ecosystem that makes this app worth using, and the
  backup format it imports.

### Disclaimer

The developer(s) of this application does not have any affiliation with the content providers available, and this
application hosts zero content.

### License

<pre>
Copyright © 2015 Javier Tomás
Copyright © 2024 Mihon Open Source Project
Copyright © 2026 Nekori

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
</pre>
