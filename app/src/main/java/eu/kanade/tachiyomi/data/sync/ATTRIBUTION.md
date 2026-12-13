# Sync feature attribution

Nekori inherits cross-device library sync (WebDAV and Google Drive) from
[Tsundoku PR #437](https://github.com/tsundoku-otaku/tsundoku/pull/437).
The implementation is substantially derived from [Komikku](https://github.com/komikku-app/komikku)
(`eu.kanade.tachiyomi.data.sync` and related settings / preferences),
Copyright © Komikku contributors.

Komikku is licensed under the Apache License, Version 2.0.
See the repository [LICENSE](../../../../../../../../../LICENSE) for the same license used by Tsundoku and Nekori.

## Tsundoku adaptations

- SyncYomi service omitted; only WebDAV and Google Drive are supported.
- Google Drive OAuth client ID/secret are supplied at build time via
  gitignored `local.properties` (or environment variables), not a committed
  `client_secrets.json` asset.
- OAuth redirect uses Google’s Android custom-scheme form
  `com.googleusercontent.apps.<clientIdWithoutSuffix>:/oauth2redirect` so it does not
  collide with Komikku’s `eu.kanade.google.oauth` handler when both apps are
  installed.

## Related packages

Derived or adapted settings/preferences also appear under:

- `eu.kanade.domain.sync`
- `eu.kanade.presentation.more.settings.screen.data` (sync settings UI)
- `eu.kanade.tachiyomi.ui.setting.track.GoogleDriveLoginActivity`

## Nekori integration

Nekori keeps the inherited merge rules and cloud transports. It adapts source initialization,
incognito handling, identity and resources for the JavaScript plugin host. Drive is unavailable
without a configured OAuth client ID; see the [developer setup](../../../../../../../../../CONTRIBUTING.md#google-drive-sync-developers).

* Sync uses novel-only backup records, including progress and selected settings. It does not transfer
  plugin files, local books, downloads or saved translations.
* [SyncManager](./SyncManager.kt) includes selected JavaScript repository records in its backup, but
  [SyncService](./service/SyncService.kt) omits them when rebuilding the merged backup. Keep a separate
  copy of repository URLs when moving devices.
* Sensitive settings are off by default. This excludes AI provider definitions and translation keys,
  but WebDAV connection details are ordinary app preferences. Keep sync data private.
