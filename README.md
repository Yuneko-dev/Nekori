<div align="center">

<img src="./.github/assets/logo.png" alt="Nekori logo" title="Nekori logo" width="80"/>

# Nekori

An Android novel reader for local books and LNReader or Nekori JavaScript plugins.
A personal fork of [Tsundoku](https://github.com/tsundoku-otaku/tsundoku).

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

Requires Android 8.0 or higher. The reader needs Android System WebView **138.0.7204.181** or newer
with web messaging support.

Stable (`app.yuneko.nekori`) installs alongside Tsundoku. [Nightly builds](https://github.com/Yuneko-dev/Nekori-nightly/releases)
use `app.yuneko.nekori.nightly` and have their own library.

## Getting started

* **Local books:** Open the local source in Browse to import an EPUB. The local source also reads TXT and HTML files.
* **Online sources:** Add a JavaScript plugin repository under **Extension stores**, then install a plugin
  in **Browse → Extensions** and open it in **Sources**. Plugins run code in the app. Only install plugins
  you trust; the `hostPermissions` switch in Advanced settings is currently off and unavailable.
* **Moving from Tsundoku:** Restore a `.tachibk` backup to bring over novel entries and selected settings.
  Reinstall compatible plugins or use **Copy** or **Migrate** to match entries to another source.
  Keep a separate copy of local books, downloads and translations. Native backups don't include these files or plugin code.

## Features

This list describes the current source tree, including unreleased work. See the
[Nekori changelog](./NEKORI_CHANGELOG.md) for changes by release.

<div align="left">

**Sources**

* Nekori API 3 plugins and compatibility with LNReader and Nekori v1/v2 plugins.
* Native controls for plugin homepages, search filters and settings. Save filter presets with optional search text.
* Plugin updates, repository details, content type labels and optional chapter thumbnails where provided.
* Plugins can use the app's user agent and cookies, standard `fetch` and a dedicated Android WebView.

**Browser**

* Open **Internal browser** from **More** or **Open in WebView**. Enter an HTTP(S) address or
  submit a search to Google. Tap the site address to edit the full URL. Search text stays on the
  device until you submit it. Long-press a link to open it in a new or background tab, copy it or
  share it. Desktop mode applies to one tab and its pop-ups. Closing Browser discards its user
  tabs and asks for confirmation when two or more would close.
* Plugin pages appear in a separate tab group. A plugin's interaction request offers **Open** without
  switching screens automatically. The plugin can still read and control its page while you view it.
  Leaving Browser hides the page, while closing its plugin tab cancels that task.
* Optional Strict mode blocks website popups and offers **Open** or **Deny** for captured links.
  Ad blocking downloads EasyList and ABPVN when first needed, then uses private cached copies and
  checks them on first use after app startup. It refreshes EasyList after four days and ABPVN
  after one day in the background.
  Either list works on its own. If both are unavailable, Browser warns you and continues without
  filtering. Turning off ad blocking prevents new downloads. These controls apply
  only to user tabs and their child windows, with no separate cookie profile or saved browsing session.
* Set the simultaneous plugin WebView limit in **Browse → Extensions**, from 1 to 8, with a default
  of 4. Hidden plugin reads also count. Lowering the limit affects new pages.

**Reader**

* Scroll continuously or turn pages. Browse chapter lists by volume or source page, and open the chapter drawer while reading.
* Find text in the current page, or search across local and downloaded chapters by text, pattern and chapter range.
* Text-to-speech with paragraph highlighting, voice selection and background playback controls.
* Custom fonts, backgrounds, margins, tap zones, volume-key scrolling and per-novel CSS and JavaScript snippets.
* Image and video chapters in the WebView reader. Direct video and supported HLS streams can be downloaded;
  DASH, DRM and iframe playback are online only.
* Embedded JavaScript can be disabled independently of reader/plugin scripts. This also blocks embedded
  chapter documents (such as HTML iframes); app-managed video directives keep their own player path.
* Vertical text with right-to-left page turns for EPUB, TXT and source chapters, in any language.
  Select **Vertical text (right to left)** in the reader type settings. Uses one page per screen,
  native vertical punctuation and upright two-digit numbers; HTML can opt other short runs in with
  `<span class="tcy">12</span>` or `text-combine-upright: all`.

**Translation and AI**

* Multiple AI providers, per-provider models, custom headers and per-novel guidelines for translation and summaries.
* Paste multiple API keys for each AI provider, one per line. Nekori skips blank lines and duplicates.
  Round robin is the default, or choose to switch keys only after key rejection, rate limits or quota errors.
  Key rotation preserves the shared request-per-minute limit and existing retry budget for translation and summaries.
  For OpenAI-compatible providers, a custom `Authorization` header takes precedence over these keys.
* A separate engine per purpose — chapter text, entry metadata and browse titles can each use a different one.
* Split chapters by word or paragraph count. Translate chunks in parallel, or use the previous translation
  for context and process chunks in order. AI requests share a rate limit.
* Background pre-translation of the next chapter, and chapter summaries.
* Library sorting: category suggestions to review and apply, rankings by a wish in your own words, and mood tags.

**Network**

* DNS over HTTPS and DPI bypass for requests routed through the app's network client. Ordinary WebView traffic
  does not automatically use those settings.
* Domain forwarding rules. Trackers and translation retain their own request limits.
* Optional V3 plugin-defined request limits for `ctx.fetch`, shared across that loaded plugin's operations.
  The first matching URL rule applies; unmatched requests and legacy plugins are unpaced. Restart the app
  to apply changes to settings used by a plugin's dynamic rules. Other request paths have no pacing guarantee.

**Library**

* Tracker support: [NovelUpdates](https://www.novelupdates.com/), [NovelList](https://www.novellist.co/) and
  [RanobeDB](https://ranobedb.org/), plus the classics — [MangaBaka](https://mangabaka.org),
  [MyAnimeList](https://myanimelist.net/), [AniList](https://anilist.co/), [Kitsu](https://kitsu.app/),
  [MangaUpdates](https://mangaupdates.com), [Shikimori](https://shikimori.one), [Bangumi](https://bgm.tv/) and
  [Hikka](https://hikka.io/).
* Categories, light and dark themes, scheduled updates, bulk URL import and duplicate detection by title.
* Configure update concurrency in **Library → Global update** and bulk import controls in **Advanced**.
* Read-ahead downloads and EPUB export from local or downloaded chapters.
* Novel-only backup and restore, plus a separate importer for LNReader backups from version 2.0.2 or newer.
* Sync progress and selected settings via WebDAV or, in builds configured with an OAuth client ID, Google Drive.
  Keep backups and sync data private. AI provider definitions and translation API keys require **Include sensitive settings**,
  but WebDAV credentials can be included with ordinary app settings.
* Reading statistics: session tracking, publication status and storage breakdowns, and a reading heatmap.
* Discord Rich Presence.

</div>

## Differences from Tsundoku

Tsundoku added novel support to Mihon. Nekori retains some inherited manga models and database names for
upstream compatibility, but only supports the novel library and reader:

* The manga page viewer, the native image decoder and the Fresco stack are gone.
* Kotlin extension discovery and the Shizuku extension installer are gone.
* Telemetry is off by default, including in normal release builds.
* React Native is the plugin runtime only — the reader itself is a native WebView plus Compose.

[CHANGELOG.md](./CHANGELOG.md) records Tsundoku releases at the last upstream sync. It includes changes
that Nekori does not adopt.

## Shared components

* [NekoriAPI](https://github.com/Yuneko-dev/NekoriAPI) supplies `@nekori/api`, the plugin SDK and runtime.
  It adapts older plugins to API 3. The [Android plugin host](./js-runtime/package.json) runs on headless
  React Native and Hermes and provides networking, cookies, storage and WebView access.
* [NekoriReader](https://github.com/Yuneko-dev/NekoriReader) supplies `@nekori/reader`, the WebView frontend.
  The [Android reader host](./app/tools/reader-runtime/README.md) packages its scripts and styles.
  [DevTools (Lite)](./app/tools/devtools-lite/README.md) is bundled separately for offline inspection.

## Contributing

[Code of conduct](./CODE_OF_CONDUCT.md) · [Contributing guide](./CONTRIBUTING.md)

See the [website](https://nekori.yuneko.dev/) for guides. Report app bugs and request features in
[Issues](https://github.com/Yuneko-dev/Nekori/issues). Contact the plugin maintainer for problems specific
to one source. Nekori has no dedicated Discord server or translation project.

### Credits

Nekori exists because of work done elsewhere:

* [Mihon](https://github.com/mihonapp/mihon) and [Tachiyomi](https://github.com/tachiyomiorg/tachiyomi) — the app this
  is descended from.
* [Tsundoku](https://github.com/tsundoku-otaku/tsundoku) — the novel support this fork is built on.
* [LNReader](https://github.com/LNReader/lnreader) — the plugin ecosystem that makes this app worth using, and the
  backup format it imports.

### Disclaimer

Nekori hosts no books. Its developers are not affiliated with third-party content providers.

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
