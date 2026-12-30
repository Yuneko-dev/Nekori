# Nekori Changelog

User-facing changes in Nekori releases, including adopted upstream improvements, are documented here.

`CHANGELOG.md` is Tsundoku's own release record and is kept byte-identical to upstream so it can be
merged without conflict — Nekori release notes belong here.

Each release describes the final changes since the previous release, not individual development
commits. List new and removed features once; fold fixes made while developing a new feature into its
feature entry. Reserve `Fixed` for bugs affecting previously released functionality.

The format is a modified version of [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).
- `Added` - for new features.
- `Changed` - for changes in existing functionality.
- `Improved` - for enhancement or optimization in existing functionality.
- `Removed` - for now removed features.
- `Fixed` - for any bug fixes.
- `Other` - for technical stuff.

## [Unreleased]

### Fixed

- Novel Info now hides category names when you remove a novel from the library.

## [v0.2.0] - 2026-12-29

> [!TIP]
> **TL;DR:**
> - NekoriAPI V3 with backward-compatible plugin support and improved plugin management.
> - Built-in browser with ad blocking, popup blocking, and plugin WebView tabs.
> - Multiple AI API keys with rotation and failover.
> - Improved novel reader, TTS, translation, EPUB support, and chapter preloading.
> - Enhanced library management, search, filters, migration, and backup/restore.
> - Improved performance, stability, and numerous bug fixes.

### Added
- Add multiple API keys per AI provider. Rotate on every request or switch only when a key is rejected or reaches a limit.
- Choose when to preload the next reader chapter, respecting source restrictions on prefetching.
- Set a TTS sleep timer by listening time or number of chapters.
- Optionally pause TTS when another app takes audio focus or headphones are unplugged.
- Recall up to 10 searches submitted in Global Search. History stays on this device and skips searches with no sources or any incognito source.
- Sort the library with the configured AI provider: suggest categories for all, selected or uncategorized novels and review them before anything moves, rank novels by a wish in your own words, or give them mood tags for search and the tag filter.
- Show optional chapter thumbnails beside chapter titles, with a per-entry display setting and source-provided aspect ratios. Keep thumbnail changes through chapter refresh and backups.
- Support Nekori API 3 plugins alongside LNReader and Nekori v1/v2 plugins. Plugins without an icon use the default source icon. Add native homepage actions, search filters, plugin settings and request cancellation. Plugins can use Android WebView through `@nekori/webview` and the LNReader `fetchViaWebview` adapter. Plugins can render supplied HTML with a base URL. LNReader hidden reads stay on the source site and can extract matching content from HTTP error pages. Interactive requests offer Open in the foreground Browser and wait for the user to view the page within the task's existing deadline. Leaving Browser hides plugin pages, while closing a plugin tab cancels its task.
- Add Browser under More with separate user and plugin tab groups, Google search, HTTP(S) address entry, site icons and per-tab desktop mode. Long-press a link to open it in a new or background tab, copy it or share it. Closing Browser asks before discarding multiple user tabs. Keep Browser content aligned with the keyboard without an extra bottom gap. Add optional Strict popup blocking and EasyList/ABPVN ad blocking for user tabs and their child windows. Download filters on first use and refresh stale copies in the background when the engine starts. Set the simultaneous plugin-page limit in Browse → Extensions settings, including hidden reads, with a default of four.
- Keep other sources and downloaded chapters usable when a source fails. Allow retrying failed filter loads or requests, show progress while filters and settings load, and make long checkbox groups collapsible and searchable.
- Show repository details, applicable 18+ warnings and confirmed orphaned status in Extensions. Label non-novel content types in Extensions and Sources, and ask before uninstalling a plugin.
- Reader themes expose `--nekori-reader-background` and `--nekori-reader-text` with matching JavaScript color keys; existing theme snippets remain compatible.
- Support LNReader's `@libs/pluginError` helper module in the JS plugin runtime, propagate structured plugin error metadata across the bridge, and retry rate-limited (`429`) novel chapter-text downloads once after 3500 ms.
- Let V3 plugins optionally declare request limits for `ctx.fetch` through the shared API. Apply the first matching URL rule per loaded plugin; dynamic rules use initial effective settings and the resolved base URL, with an app restart required to apply changes. Legacy plugins and unmatched requests remain unpaced.
- Reset a source’s settings to their defaults without changing shared domain forwarding rules. Show which plugin settings require an app restart. Use consistent text, tag and number dialogs with inline feedback. Display whole numbers without trailing decimals and explain numeric limits in settings and search filters.
- Add chapter-number range filtering and parallel chapter scanning to entry chapter search, while retaining RE2/J regex safety and full match expansion.
- Save optional search text with browse filter presets, preserving filters and query ownership through source initialization in both dialogs and quick chips. Manual source migration supports editable search text, plugin filters and presets, retrying failed source setup, and keeping source session settings when opening entry details.
- Search within long browse filter groups while keeping selected options visible.
- Allow selecting duplicate entries and updating their categories directly from the possible-duplicates dialog.
- Add an optional classic TTS notification with paragraph progress, leaving media controls available to music players.
- Add an optional Find and Replace pass on translated chapter text, controlled from the reader and Translation settings [#15](https://github.com/Yuneko-dev/Nekori/issues/15).
- Add an option to hide infinite-scroll chapter separators, preserving normal paragraph spacing and outer reading margins.
- Add a standalone novel-reader setting to hide the native WebView scrollbar without hiding the reader's progress slider.
- Credit Tsundoku and Mihon in the About screen.
- Support favorite browse filter presets with drag-and-drop reordering, star toggling, and duplicate preset warnings, plus a selection action bar with Select All and Invert Selection controls.
- Display distinct `Mixed` and `NSFW` content warning labels in Extensions and extension details.
- Support DeepSeek's `thinking` toggle in translation provider settings while hiding the inapplicable Reasoning Effort selector.
- Add a `Skip` version option to app update prompts.

### Changed
- Keep optional `hostPermissions` controls off for compatibility with existing plugins. Advanced settings shows a read-only, disabled switch describing the limited API/origin checks and their incomplete network coverage.
- Move the shared plugin SDK, runtime and legacy adapters to `@nekori/api` in NekoriAPI. Android uses the API 3 contract for all plugins while preserving older plugins' paths, settings keys, chapter groups and reading policies.
- Package the Android WebView reader from the pinned `@nekori/reader` distribution shared with the Electron developer client.
- Increase the scrolling speed of app bar subtitles.
- Add scrolling to the next unread chapter in the displayed list, with an Appearance setting to place chapter-list scroll actions in the overflow menu; toolbar icons are the default.
- Show a localized chapter-number fallback for blank chapter names across chapter lists, updates, search, reader labels, and downloads; invalid numbers keep the generic chapter label.
- Keep the reader's text-selection toolbar and system bars visible in immersive mode, except during video fullscreen.
- Move the Translate and Select browse actions into the source toolbar overflow menu.
- Apply the `Show NSFW sources` preference reactively for JS plugins across Extensions, Sources, and Global Search without requiring an app restart.
- Limit Kitsu tracker search results to light novels only.
- Place `MangaBaka` first in the tracker list.
- Move library update concurrency to **Library → Global update** and bulk import controls to **Advanced**.

### Improved
- Update independent plugins in parallel. During migration, Nekori activates each plugin before copying it and its reader scripts and styles into separate folders under `plugins`, verifies each copy, and shows “Finishing the update”. It keeps the original folder as `old.lnreader_plugins` and reports failed plugin IDs and their actual error messages in a text file opened from a notification. Add spacing between repository URLs and their enable switches.
- Allow up to three minutes for plugin calls that may wait for a source's request quota. Cache work details, chapter lists and chapter text for one minute from the time each result is stored.
- Reduce release APK size by removing obsolete Android extension code and unused libraries. The Browse badge now counts available JS plugin updates.
- Reuse a bounded set of local EPUB readers and ZIP entry indexes within each chapter search or word count, preserving the selected chapter scope and avoiding repeated archive scans.
- Reopen novel reader settings on the last used tab within the current app session.
- Bound synchronous find-and-replace work with shared, finite worker capacity; report skipped rules, defer optional translation when containment skips rules, and disclose affected chapters in original EPUB export notifications.
- Resume interrupted background translations only from checkpoints matching their source, chunk boundary, recipe and forced-task ownership, while retaining the previous completed translation until replacement succeeds. Keep queued work active across handoffs, count only confirmed translation temporary-file deletions, surface cleanup failures, and preserve known translation status when storage reports a read failure.
- Retry transient TTS chapter-preparation failures after a cooldown without creating a second read-ahead owner; optional translation failures keep the prepared page ready instead of retrying preparation.
- Keep reader role and feedback error colors current across theme changes, preserve authored CSS, and retain TTS highlight alpha.
- Keep download-index invalidation and disk writes ordered, retain the last usable index when enumeration reports a failure, bound automatic scan retries, and add downloaded novels without unnecessary full-tree rescans.
- Keep submitted Library searches paired with their own metadata and chapter matches, avoid waiting for chapter-name results on explicit non-chapter searches, and avoid repeated category rows from duplicate memberships.
- Refresh metadata from favorite rows independently of Library aggregates, and avoid invalid range-selection anchors.
- Paginate Gemini model discovery and filter Gemini and OpenAI model lists to chat and `generateContent`-capable models.
- Enable SQLite WAL mode with concurrent readers, harden Cloudflare challenge handling with per-host locking and isolated WebView scripts, and surface crashed WebView recovery prompts.
- Improve chapter recognition for Volume, Part, Roman numeral, and bonus numbering, and preserve existing tracking links and history grouping during backup restores.
- Improve Settings search group highlighting, Glance updates widget rendering, and scrollable tab badge layout.

### Removed
- Remove tracking settings for unsupported APK extensions. Existing tracking records are preserved.
- Remove Quick Migrate, including direct source swaps, the Manga/Novel target picker and its background jobs. Standard source migration with Copy/Migrate remains available.
- Remove Android per-host HTTP throttling, source overrides and throttle maintenance controls, download chapter pacing, library update staggering and browse-page delays. Tracker and translation limits and domain forwarding remain unchanged.

### Fixed
- Use the plugin’s work links for CSV exports and Browse mass import. Keep the original path if resolution fails.
- Release completed imported plugin fetch request listeners without breaking cancellation.
- Keep exact tag keys in case-sensitive library filtering.
- Preserve selected library titles when batch translation cannot queue chapters, and explain why.
- Keep the library Last Read order correct when reading history is reset or removed.
- Discard Reader commands that time out before the WebView is ready.
- Serve valid plugin chapter and details cache hits without waiting for unrelated requests.
- Clear retired plugin workflow caches even if the runtime rejects or times out while closing the session.
- Prevent incomplete chapter ZIPs from appearing as finished downloads. Keep temporary files for retry if ZIP verification or renaming fails.
- Keep Library updates limited to the selected novels across retries. If the saved selection is missing or incomplete, prompt you to select the novels again.
- Align the chapter filter icon with the download icons and make the chapter header a single accessible button.
- Preserve readable exception names in release error messages and use common class-name formatting for JavaScript failures.
- Keep missing app-owned reader URLs from falling through to network requests or browser navigation.
- Recognize EPUB3 table-of-contents navigation with multiple type tokens and prefer sections containing a chapter list.
- Report an AI provider that does not answer in time as a timeout instead of a network error.
- Recognize image Accept headers regardless of letter case when applying existing plugin image request settings.
- Display and enter reader typography and margin values in their actual units instead of scaled integers.
- Reveal loaded chapters in the vertical viewport when using scrolling mode, while retaining paged and vertical-reading navigation.
- Read and export chapters and images from single-file local novels without changing saved paths or confusing filenames with surrounding whitespace, and keep explicit EPUB chapter links from being replaced by unrelated table-of-contents entries.
- Preserve SVG fragment targets and picture, body and document anchors when reading or exporting EPUB chapters; avoid premature chapter completion or next-chapter loading, hidden reader controls, and removed chapter images when preserved IDs overlap reader UI IDs.
- Close local text and image file streams after reading them.
- Prevent concurrent storage lookups from creating duplicate managed folders, and check or delete local novel files off the UI thread. In Browse, validate the confirmed local entry before deletion, retain Library membership when entry deletion fails, report partial cleanup, and stop canceled batches after the current item's cleanup attempt.
- Report invalid JS plugin browse and detail responses instead of silently showing empty results; retain valid browse rows and let pagination retry after a failed next-page probe.
- Extract pasted mass-import URLs with quoting and punctuation support without re-splitting saved URL records during split, resume or retry; retain compatibility with previously queued inputs, recover complete staged input after reported storage-write failures, and keep replay failures available for retry.
- Keep duplicate scans and bulk actions coordinated, limit listing selection to matched groups, explain hidden-entry limits, retain retryable selections when requested cleanup or removal fails, and preserve pending cleanup input when scheduling reports a failure.
- Keep duplicate-analysis filter changes idle until Start Analysis is pressed.
- Limit Novels-tab Library refreshes to novels and suppress duplicate manual refresh submissions.
- Preserve saved reading percentages when opening text chapters from search, replay submitted chapter searches after initialization, and use the displayed search text when changing search options.
- Save page selections made while the reader restores a chapter, even when the reader stays open.
- Keep reading progress attached to the correct chapter during navigation, show the failed chapter's title, and keep load errors available for explicit retry without marking them read.
- Reprocess chapter headings when changing the reader's hide-title setting so the current chapter updates immediately.
- Reject wholly blank translation chunks instead of saving empty text as a completed translation.
- Keep pending TTS session state from surviving a terminal chapter-load failure.
- Preserve draft filter values when migration filter dialogs are canceled or reset, and reject empty category names without trimming authored whitespace.
- Restore novel backup memberships to a same-name Novel category before falling back to legacy All, never to Manga.
- Show the saved novel cover in individual new-chapter notifications.
- Let users keep saved translations when manually marking chapters as read, independently of the setting that removes chapter downloads.
- Display the default book cover drawable instead of the broken-image error icon when a novel cover is null, missing, or an LNReader/Nekori unavailable-cover placeholder, without extracting placeholder colors for cover-based themes.
- Follow the system 12/24-hour preference for the novel status bar clock.
- Treat local novel chapters as already on device during translation, hide inapplicable download/delete actions on local novels, and confirm bulk downloaded-chapter translations with accurate queued counts.
- Apply multi-entry category updates atomically and report save failures instead of updating the library cache on failed writes.
- Reload the active chapter cleanly when toggling media blocking (preserving playing or paused TTS), keep in-flight chapter loads intact when TTS stops, open tapped external chapter links in the browser, and prioritize `id` targets over named anchors across all reading layouts while ignoring anchor jumps in edit mode.
- Resolve relative links, lazy sources and `srcset` candidates against `<base>` before removing it, strip `meta[http-equiv]` redirects even with scripts enabled, and preserve HTML structure via a safelist fallback when chapter markup fails to settle.
- Prioritize reader image prefetches for the latest scheduled chapter, sweep expired stale cache files on startup, and serialize chapter reloads atomically across navigation changes.
- Allow paged-reader swipes to start on inline images while keeping image zoom dialogs and interactive controls separate from page navigation.
- Restore the saved custom reader background when reopening the reader (#17)
- Reuse matching categories when restoring backups, preserve their local settings, and avoid duplicate categories or novel-category links.
- Keep chapters opened from search results unread until actual completion, including scrolling, TTS and video playback, without forcing completion for ordinary TTS sessions.
- Reject editing on loading/error documents, retry downloaded chapters locally when possible, and retain replaced reader loaders until their active streams finish.
- Share chapter loads safely between reader callers and let surviving waiters recover when the load owner is canceled.
- Publish cached reader assets atomically, keep canceled writers from erasing newer images, and limit concurrent image prefetches.
- Load native lazy chapter images eagerly and sanitize embedded scripts, handlers and executable links according to reader settings, while retaining enabled CSS/JS and media policies.
- Preserve custom update intervals when loading novels through resident, paged and reactive library queries.
- Restore JS source filter presets by filter names and types, preserving selected options and group items after reordering.
- Exclude credential-bearing AI provider definitions and legacy translation secrets from ordinary backups and sync; keep saved credentials when restoring blank values.
- Recount paged-reader layouts when existing chapter text nodes change.
- Keep a delayed layout refresh from undoing page turns or anchor navigation after showing reader feedback.
- Prevent checkpoint chapters from saving reading progress or being automatically marked as read.
- Align the statistics time bar for novels outside the library with the other novel rows.
- Serve reader chapter images from a dedicated `img.nekori.reader` host with path traversal guards, cross-site redirect header stripping, HTML error-page rejection, and improved EPUB CSS `url()` and lazy/`srcset` image handling.
- Fix AniList, MangaBaka, Shikimori, MangaUpdates, Hikka, and MyAnimeList tracker token refresh, rate limits, UTC date handling, API updates, and `id:` search queries.
- Fix queued-download cleanup on chapter sync, excluded-category download retention when marking chapters read, duplicate read-chapter deletion, and excluded-scanlator chapter loading in the reader.
- Confirm before removing entries when unfavoriting, compute missing chapter counts lazily, synchronize library update counts, and prune stale download indicators in Updates.

### Other
- Synced with upstream Tsundoku through commit `0f4f1fa3` (Tsundoku v0.4.0).

## [v0.1.3] - 2026-10-23

> [!WARNING]
> **Breaking Change:** This release introduces a breaking change that drops backward compatibility with Tsundoku / LNReader `snippetJS` and `snippetCSS`. Existing user snippets will stop working and need to be updated, and LNReader plugins using `customJS` / `customCSS` will also be affected. Don't worry though - I've checked beforehand and only 2 official plugins actually use `customCSS`, and they only style chapter HTML elements without modifying the reader itself, so the impact should be minimal.

### Added
- Add per-novel CSS/JavaScript snippets and drag reordering for snippets and find-and-replace rules.
- Add per-novel translation and summary Guidelines: inherit Global, None, shared Guidelines or custom text from reader long-press menus.
- Add a 0–60 second minimum reading session duration in Tracking settings to skip short sessions.
- Add novel-only cross-device sync through WebDAV and Google Drive, with selectable data, automatic triggers and scheduling. Ported from Tsundoku PR `#437` / Komikku. Google Drive is unavailable in builds without an OAuth client ID.
- Add DevTools (Lite) to the Reader overflow menu. Works offline without Chrome remote debugging.
- Add Import EPUB to the local source menu.
- Add cover-based themes for novel details and reader controls, with nine palette styles and smooth transitions. Inspired by Reikai and Komikku.
- Add an "Allow lonely lines" switch to both novel reader settings screens to reduce empty space in paged reading.
- Show chapter word counts in the reading status bar.
- Add download-only throttling: pace chapter downloads with the existing per-source delay, jitter and burst settings while browsing, reading and other HTTP traffic stay unpaced [#11](https://github.com/Yuneko-dev/Nekori/issues/11)

### Changed
- Combine font selection and management in one screen with font-name previews and a Default option that respects source fonts or falls back to the device font; use a compact shared font picker in reader settings. Source code and UI based on [Reikai](https://github.com/unseensnick/Reikai).
- Refactored the `ReaderWebView` JS API in TypeScript, removing hard-to-maintain backward compatibility code.
- Update video playback from Video.js 10 RC2 to stable 10.0.1.

### Improved
- Remember novel information translation checkboxes across novels and app restarts when Save is pressed; Cancel keeps the previous choices.
- Dock the floating TTS control to either edge and remember its position per site.

### Fixed
- Keep infinite scroll loading subsequent chapters while TTS is active, including short chapters.
- Preserve original descriptions and personal notes when saving translated novel information; make saving translated tags to notes independent of saving genres, and clarify the information translation menu and description save option.
- Distribute reading status bar elements across the available width while retaining minimum gaps, and count displayed chapter text after translation instead of the original source text.
- Remove redundant bottom padding in the novel reader, including paged mode with the reading status bar enabled [#10](https://github.com/Yuneko-dev/Nekori/issues/10)
- Distinguish Stable, Nightly and Debug/Benchmark launcher icons by ring shape when Android themed icons are enabled.
- Animate opening and returning from Find and replace and Custom background in reader settings.
- Keep TTS on the displayed chapter after toggling translation with infinite scroll.
- Preload and pre-translate the next TTS chapter at the configured threshold, including in the background with highlighting disabled; reuse in-flight preparation during chapter handoff.
- Align expand/collapse buttons with result arrows in chapter search.
- Show custom reader backgrounds behind the system bars and reading status bar while reserving safe space for text.
- Allow the last extension repository card to scroll clear of the Add button so its actions remain accessible.

### Other
- Back up scoped reader settings, preserve local data on invalid restore, and remove per-novel settings after database cleanup.
- Add CI checks for Kotlin style, unit tests and database migrations, JS runtime typing/lint/style and chapter contracts, and reader typing/lint/style with Node tests; keep Chromium acceptance tests opt-in outside Ubuntu CI.
- Align plugin filter TypeScript contracts with LNReader's value-map refactor (`f18f497a`) and Nekori-plugins, preserving the existing JSON format.

## [v0.1.2] - 2026-10-05

### Added
- Add multilingual vertical reading with right-to-left navigation and upright short numbers.
- Added custom novel reader backgrounds with bundled defaults, local image/SVG import, thumbnail selection, rename/delete management, multiple display modes, positioning, opacity, and blur controls [#9](https://github.com/Yuneko-dev/Nekori/issues/9)
- Search downloaded and local chapters with case-sensitive, whole-word, and RE2 regex matching, including jump-to-excerpt navigation.
- Word count statistics and length distribution tiers for downloaded and local novels.

### Changed
- Localize Discord Rich Presence activity, buttons and login errors.
- Changed Nekori's official website domain and updated related source files and GitHub Actions workflows accordingly.

### Fixed
- Prevent long selected font names from squeezing the reader settings label.

## [v0.1.1] - 2026-09-27

### Added
- Add an option to invert volume keys in paged novel reading, available in both reader settings and the in-reader controls.

### Changed
- Use a shared, theme-independent Catppuccin Frappé palette for publication status and storage statistics; exclude available space from the storage bar and legend.
- Show volume names without an added prefix in the Novel Details section picker; keep page labels for paged novels.

### Improved
- Separate E-Ink, automatic page turning or scrolling, and volume-key controls with clear section headings in the in-reader settings.
- Expand the reader chapter drawer to include all chapters already in the filtered reader list, with labeled dividers between pages or volumes. Preserve chapter order and scroll targets without fetching unloaded pages, and avoid rescanning the chapter list for the current position while scrolling.
- Clean decorative symbols and separator-only lines from TTS input without changing displayed text; preserve numeric punctuation and keep paragraph selection/highlighting aligned.
- Group advanced reader switches above a divider, place find-and-replace immediately below the divider and before CSS/JS snippets with the active rule count, and keep a disabled search icon in empty rule tabs.

### Fixed
- Fix invisible Android system bars and overlapping reader content when fullscreen is disabled.
- Fix out-of-memory crashes when checking and restoring large LNReader v1/v2 backups: count library metadata with streaming JSON and restore one novel at a time instead of retaining every chapter in memory [#8](https://github.com/Yuneko-dev/Nekori/issues/8)
- Read LNReader ZIPs through the document provider's file descriptor so unused cover/download payloads can be skipped without decompression on seekable files, with a stream fallback for providers without descriptors.
- Fix misleading LNReader import progress: show indeterminate progress while scanning metadata and use the actual novel-file total during restore. Label downloaded chapter counts explicitly in the completion message.
- Preserve LNReader import cancellation, reject malformed preflight JSON and category metadata, clean temporary archives on validation failure, and wait for source initialization before restoring.
- Fix archive stream reads with nonzero buffer offsets and zero-length reads.
- Prevent a crash when automatic next-chapter translation fails, including while reading offline [#7](https://github.com/Yuneko-dev/Nekori/issues/7)

## [v0.1.0] - 2026-09-20

> Finally, the app’s first minor release is here! It may be a little heavier now, but performance should be slightly better… probably.

### Added
- Added global and per-novel find-and-replace rule management, with search, reordering and bulk actions.

### Changed
- Update video playback to Video.js 10 RC2 and HLS.js 1.7.3.

### Improved
- Run plugin crypto and Buffer operations through native Quick Crypto and Nitro Buffer.

### Removed
- 32-bit x86 APKs; x86_64 remains supported.

### Fixed
- Find-and-replace tests now match reader behavior for case sensitivity and escaped replacement characters.
- Retry from the reader error screen clears the chapter cache and fetches fresh source content.

## [v0.0.10] - 2026-09-15

> Just another patch release, still no minor update ;-;

### Added
- Add support for [Nekori-plugins API v1](https://github.com/Yuneko-dev/Nekori-plugins)

### Fixed
- Restore the saved reading position reliably when reopening chapters in paged mode.
- Reader font settings show a loading label instead of briefly displaying the saved font URI.
- TTS media controls appear when playback starts, including from the reader overlay, and remain available while automatically loading the next chapter in the background [#4](https://github.com/Yuneko-dev/Nekori/issues/4)

## [v0.0.9] - 2026-09-09

### Added
- Paged novel reading with automatic, single-page and double-page layouts, reading direction and page-turn effects.
- Customizable reader toolbar actions for chapter search, reload and summary.
- Optional reading-mode and tap-zone hints when opening the reader.
- TTS notification controls support paragraph-based progress and seeking.
- Chapter load errors offer Retry and Copy actions.

### Changed
- Global novel-reader settings use standard preference rows and expose rotation, chapter skipping, tap zones, scrollbars and E-Ink controls; TTS highlight colors include preset swatches and a custom picker.
- Settings preview uses the actual reader, without saving sample history or progress.
- Font selection offers sample previews, consistent built-in choices, unavailable-font indicators and direct deletion; Google Fonts search covers the full catalog.
- AI connection testing verifies a text response from the selected model; provider settings clarify locked endpoints and simplify model selection.

### Removed
- The AI provider temperature setting and temperature parameter in generation requests.

### Fixed
- Vertical reading progress saves the settled position, including 0% after returning to the chapter start; loading and error banners no longer distort chapter progress.
- Failed automatic chapter loads keep the current content on screen.
- Refreshing novel metadata preserves custom fields and memo data, and bulk refreshes update the Library consistently.
- EPUB chapter titles omit redundant book headings while preserving volume and section distinctions.
- Update checks for sources with paginated chapter lists discover new chapters without reloading every page.
- TTS highlighting no longer shifts paragraph layout, and Android TTS releases the reader activity correctly.
- Translation progress no longer appears nearly complete too early during slow parallel requests.

## [v0.0.8] - 2026-08-31

### Added
- Text-to-speech settings now provide shared engine and voice pickers in both global novel-reader settings and the in-reader TTS panel, plus the existing background-playback control.
- Download menus now include an All option that queues every chapter regardless of read state or active chapter filters.

### Changed
- TikTok TTS is now an explicitly labeled online, unstable engine choice instead of a separate experimental toggle.

### Fixed
- Android 11 and newer can discover third-party TTS services such as MultiTTS, and a failed Android TTS initialization can be retried without reopening the reader.

## [v0.0.7] - 2026-08-28

### Added
- Novel reader tap zones now include a medium center zone and an adjustable full-width zone at the top or bottom of the screen.
- Browse sources can now be filtered by plugin name or language using the same search toolbar as extensions.

### Changed
- Plugin details now keep uninstall and website actions side by side; Website opens the plugin site in the in-app WebView instead of Android app information.
- Paragraph auto-split now runs once in the shared content pipeline, using the reader's HTML/plain-text classification before translation instead of repeating a heuristic in each page loader.

### Improved
- Browse, search, filters, plugin settings and runtime metadata now use typed bridge calls instead of compiling a new JavaScript expression for every request.

### Fixed
- Extension version rows no longer inherit a stray leading separator from previously composed metadata.
- Auto-split now preserves TXT whitespace and paragraph breaks, handles inline-only HTML correctly, leaves embedded script/style bodies untouched, and keeps paragraph nodes when TXT chapters are prepended or appended by infinite scroll.
- NovelUpdates tracker requests now use the shared application User-Agent instead of a hardcoded Firefox User-Agent, keeping tracker requests aligned with the app's WebView fingerprint for Cloudflare handling.
- NovelUpdates notes responses with a trailing zero suffix no longer trigger a regex error, restoring chapter-progress reads and updates during tracking.

### Removed
- Redundant `JS` badges and `(JS)` suffixes from user-facing source and extension labels; internal source identity remains unchanged.

### Other
- Recorded Tsundoku through commit `18a0f3c44`, adopting its tap-zone and auto-split changes while retaining Nekori's WebView-only reader and forced JS chapter-cache invalidation.
- Recorded Tsundoku through commit `ad3077439` without importing its legacy QuickJS shim or Kotlin-extension APK deeplink resolver; JS import-domain support remains deferred until plugin metadata declares domains explicitly.

## [v0.0.6] - 2026-08-27

### Changed
- Most read now keeps library novels as individual entries and combines removed novels into one non-interactive placeholder with their total reading time.
- Discord Rich Presence now uses the shared Settings layout and controls while retaining its profile banner, avatar card and logged-out empty state.
- Discord Rich Presence now lets users appear online, idle or in DnD mode, with idle remaining the default, and uses the default EPUB cover when no public online cover is available instead of uploading local covers to Litterbox.

### Fixed
- JS plugin repositories are now checked when the app opens, and newer installed plugins trigger an extension update notification without treating repository downgrades as updates.

### Other
- Synced Tsundoku through commit `2a4ce852f`, adopting upstream memo preservation for download/batch fetch while retaining Nekori's unified AI provider, UserGuidelines and LlmGenerator architecture instead of restoring obsolete per-engine prompt settings.

## [v0.0.5] - 2026-08-26

### Added
- Novel details and all-local Library selections now expose an explicit local-novel file-deletion option that also removes each successfully deleted entry from the Library.
- Daily reading-session details now show novel covers; covers open novel details and session rows reopen the recorded chapter.
- Library filters can now hide and disable the Tags and Extensions filter tabs independently, while preserving their selections for the next time each filter is enabled.

### Changed
- The library Tags filter now uses balanced Material 3 segmented controls, chips and actions.
- Progress bars in the Most read list now compare each novel's reading time with the top-ranked novel instead of showing chapter completion.
- The Most read list can now expand to every title with recorded reading time instead of stopping at the top 20.
- Storage statistics now appear below tracking statistics.

### Fixed
- Deleting a single-file local novel now removes its actual file instead of failing because deletion only looked for a directory.
- Infinite scrolling now keeps the title, current chapter and chapter summaries aligned with the visible content in both directions, even after native page state has been recycled.
- Expand/collapse arrows in Updates groups now line up with chapter download buttons.

## [v0.0.4] - 2026-08-25

### Added
- Optional progress banners show library updates and backup restores in the app, including LNReader imports.

### Changed
- Updates stay organized by date. Multiple chapters from the same novel and day collapse into one expandable row with unread feedback and group selection; single-chapter updates remain regular rows.
- Reading heatmap colors now scale against the busiest day in the selected year, making activity differences easier to see.
- The headless plugin runtime now uses React Native 0.87 and its bundled Hermes compiler.

### Removed
- The separate cross-date "Group by novel" view and its Updates toolbar toggle; the date view now handles repeated novel updates directly.

### Fixed
- Expand/collapse arrows in Updates groups now line up with chapter download buttons.
- Sliders and wheel pickers now provide a haptic tick at every available mark.
- Long-press actions now vibrate once instead of twice.
- Plugins without a site value now fall back to `about:blank` instead of an invalid empty address.


## [v0.0.1] & [v0.0.2] & [v0.0.3] - 2026-08-23

### Added

#### JS plugin runtime
- Headless React Native + Hermes runtime hosting LNReader plugins, behind a Kotlin facade with a typed Kotlin↔JS command bridge.
- Plugins run against standard `fetch`, sharing the app's user agent and cookie jar.
- Plugin modules aligned with LNReader, including web compatibility, plugin assets, storage, filters and settings.
- Novel extension management: install, update, delete, repository handling, plugin details and install state.
- Plugin identity and metadata derived from the installed code by the runtime rather than by parsing source text.
- A Settings → Advanced action to restart the app process and recover a stuck JS engine.
- The native Open Source Licenses screen now includes JavaScript packages actually shipped by the Hermes and WebView bundles.

#### Reader
- Paged and volume novel navigation.
- Native find in page, chapter drawer, and a font preview in settings.
- LNReader web interactions and loading skeleton.
- Fullscreen embedded video, later moved onto a bundled Video.js v10 with DASH and Widevine support.
- External subtitles attached by plugins.
- A prompt to resume a video, with the next episode offered on finish.
- Configurable reading margins, volume-key scroll distance, WebView network handling and WebView remote debugging.
- WebView and share actions in the novel bottom bar.
- One `reader.error` API so in-page failures reach the user instead of dying in the console.

#### Text to speech
- TikTok TTS engine.
- MediaSession media notification with transport controls and the novel cover.

#### Translation and AI
- AI provider workflow: multiple providers, per-provider models, custom headers, user guidelines.
- A per-purpose engine choice, so chapter text, entry metadata and browse titles can each use a different engine.
- Chapter chunking by word count or paragraph count, with contextual anchoring for consistency across a chunk seam.
- Parallel chunk translation with a shared requests-per-minute ceiling.
- Background pre-translation of the next chapter.
- Chapter summaries, on a task-neutral LLM client with Settings → AI as the hub.

#### Statistics
- Advanced novel reading insights, reading session tracking and a control to disable it.
- Publication status breakdown, storage usage breakdown and a reading heatmap.

#### Downloads and network
- Video chapter downloads, with embedded image progress and a label for downloaded video chapters.
- HLS streamed straight to MP4 through the hls.js remuxer.
- Local-aware DoH and DPI bypass.
- Domain forwarding rules, applied to resolved plugin URLs and mass import.
- Request throttling scoped to JS plugin traffic, so covers, trackers and translation are not paced by source settings.

#### Elsewhere
- Discord rich presence.
- Novel-only backup and restore overhaul, plus LNReader backup import, including local novels and an
  opt-in for novels whose plugin the backup cannot identify.
- Novel structures and reading sessions in the database.
- Quick filter preset chips in Browse.
- Vietnamese translations for the fork's own strings.

### Changed
- **Rebranded from Tsundoku to Nekori.** `applicationId` is `app.yuneko.nekori`, so this installs alongside Tsundoku rather than upgrading it — moving data across is a backup and restore. Discord's OAuth callback moved to `nekori://discord-auth`. CI, the in-app updater and repository links point at `Yuneko-dev/Nekori`.
- Contextual anchoring is off by default. It only matters once a chapter is split, and it costs the chapter its parallelism because a chunk cannot start before the one ahead of it finishes.
- Duplicate detection rebuilt on Material 3; the duplicate-URL mode was dropped.
- The statistics interface choice moved into settings.
- The reader is native WebView plus Compose; React Native is the plugin runtime only.

### Removed
- The manga page viewer, the native image decoder and the Fresco stack.
- Legacy Kotlin extension discovery, and the Shizuku extension installer.
- Obsolete manga download preferences.
- Firebase configuration, with release telemetry disabled.
- The FOSS build. Upstream needs it because the regular build ships Firebase and F-Droid will not take
  that; this fork dropped Firebase, so the two builds were the same app under two package names, built
  twice on every release.
- The preview build. It and the nightly build came off the same branch with the same `r{commit count}`
  versioning and the same signing, differing only in cadence, and preview's recipe lived in a second
  repository that had to mirror every change to the main one. Nightly is the only unstable channel now,
  which also collapses `isPreviewBuildType` into `isNightlyBuildType`.

### Fixed

#### Reader
- Chapter reload actually repaints the viewer, and a forced reload outlives the plugin chapter-text cache.
- Duplicate anchors scoped to the current chapter.
- Video chapters offset by the measured header height.
- Gesture classification owned by the DOM, and `navigationModeNovel` governing the novel tap zones.
- Inline error auto-dismiss starts when the error becomes visible, not when it is created.
- The image modal hides when closed instead of leaving a broken-image icon.
- A race when loading a chapter, one-shot chapter titles, chapter spacing, EPUB navigation and novel metadata.
- EPUB export now streams chapters, reports throttled novel/chapter progress with cancellation, keeps canonical source ordering, safely bundles multiple EPUBs, and honors the independent EPUB/ZIP compression settings.
- Infinite scroll appends past a run of chapters shorter than the viewport.
- Local novel reading, chapter images, and novel themes aligned with video styling.

#### Plugins and sources
- Raw plugin paths preserved: a path is opaque source identity, not a URL to normalize.
- JS source registration awaited before background work starts.
- Installed plugin code version verified against the repository entry.
- Repository files honoured and `.js` filenames preserved through SAF.
- A plugin rescan forced when a JS repository is toggled.
- Unavailable plugin modules tolerated so a plugin probing for an optional helper still loads.
- JS plugin incognito restored, and the app user agent used consistently in WebView.
- JS plugin repositories now validate absolute HTTP(S) URLs and LNReader manifests before persistence, keep
  actionable failures in the add dialog, confirm deep-link additions, and leave backup/LNReader restore
  network-optional.

#### Translation
- LLM output aligned by paragraph index rather than by position alone.
- Request timeout honoured by every engine.
- Cancelling a chapter no longer kills the queue for the rest of the process.
- AI requests paced before they are issued rather than inside them, so a low limit no longer turns throttling into timeouts.

#### Tracking
- The `mihon://` callback scheme restored, so Bangumi and Shikimori can log in again. Those two still use mihon's OAuth client ids, so their registered redirect is mihon's and cannot move.

#### Elsewhere
- The download cache stops re-indexing the whole downloads tree on every cold start.
- Found chapter directories keyed by chapter id.
- The novel queue sampled instead of debounced.
- Migration background jobs survive a cold start and a resume.
- The last-read sort stays fresh after reading.
- The full app language list restored.
- Deletion targets in duplicate detection materialized in chunks.
- Missing-cover scanning skipped for EPUBs.
- Video progress saved more accurately, and downloaded video MP4 remuxing repaired.

### Other
- A downloaded chapter archive is opened once rather than per read.
- Fresco native libraries dropped from the APK, and the react-native barrel import removed from the JS runtime.
- Chapter text returned directly from the runtime instead of round-tripping.
- JavaScript stack traces preserved across the bridge.
- Automatic video conversion setting.
- Dead novel-irrelevant legacy UI, preference accessors, and resources pruned without changing novel behavior or database/backup compatibility.

## Upstream Sync

Nekori tracks Tsundoku through commit `3cbd993ba634a00813e0c192bea3aab52bc11d83` as of 2026-09-08.
The reader fixes are adapted to Nekori's existing pagination and navigation.

Upstream changes from Tsundoku are tracked in [CHANGELOG.md](./CHANGELOG.md).
