# Contributing to Nekori

Use the [issue forms](https://github.com/Yuneko-dev/Nekori/issues/new/choose) for app bugs and feature
requests. Include the build channel, exact version and steps to reproduce. For reader issues, include
the WebView version and reading mode. Remove private data from logs and screenshots before posting.
Report problems specific to a single source to its plugin maintainer.

If you're working on [an open issue](https://github.com/Yuneko-dev/Nekori/issues), comment there so others
know. You don't need an assignment. Keep changes focused, explain how you tested them and include
screenshots for UI changes. Review the [code of conduct](./CODE_OF_CONDUCT.md).

## Local setup

Use Git, [Android Studio](https://developer.android.com/studio) and the Gradle wrapper with
[JDK 21](./.github/.java-version). Install Android SDK Platform 37 and NDK `29.0.14206865`
as specified in the [version catalog](./gradle/mihon.versions.toml). For device tests, see
the [Android and WebView requirements](./README.md#download).

Install [rustup](https://rustup.rs/) for the Browser's offline Brave adblock JNI engine.
Gradle builds every ABI in `reactNativeArchitectures` using the pinned Rust toolchain,
locked crates and the Android NDK. See the [native build guide](./app/tools/browser-adblock/README.md)
for setup, tests and license notices. Browser downloads filter lists when ad blocking is first needed.

Install [Node.js 24](./js-runtime/.nvmrc) with npm and [pnpm 10.33.0](./js-runtime/package.json).
Gradle checks the installed NekoriAPI revision before loading React Native and checks NekoriReader
before building reader assets. Missing or stale packages are installed at the exact locked revisions.
To prepare them manually, run these commands from the repository root.

```sh
pnpm --dir js-runtime install --frozen-lockfile
npm --prefix app/tools/reader-runtime run setup
```

Gradle resolves the React Native plugin from `js-runtime/node_modules` during configuration.
Keep Node, Git, npm and pnpm on `PATH`. A clean install requires access to the pinned revisions below.
No sibling checkout is needed. A local commit in a sibling repository alone is not enough for CI.

- **Plugin host:** [NekoriAPI](https://github.com/Yuneko-dev/NekoriAPI) owns the SDK, plugin contracts,
  JavaScript helpers and legacy adapters. pnpm prepares `@nekori/api` from `packages/api` at the
  commit in the [manifest](./js-runtime/package.json) and [lockfile](./js-runtime/pnpm-lock.yaml).
  Allow its build script. Keep Android bindings and native dependency patches in `js-runtime`.
- **Reader:** `setup` fetches the [NekoriReader](https://github.com/Yuneko-dev/NekoriReader) commit
  in the [host manifest](./app/tools/reader-runtime/package.json), builds and packs it, then runs
  `npm ci` to check the archive against the lockfile. A bare `npm ci` skips that preparation.
  Change the shared TypeScript reader in NekoriReader, not the old in-tree copy.
- **DevTools (Lite):** Gradle prepares the [pinned distribution](./app/tools/devtools-lite/dist.lock.json).
  See the [asset guide](./app/tools/devtools-lite/README.md) when updating the pin.

## Automated checks

Run the checks relevant to your changes from the root. On Windows, use `.\gradlew.bat` in place of `./gradlew`.

```sh
./gradlew spotlessCheck --continue
./gradlew testDebugUnitTest verifySqlDelightMigration --continue
pnpm --dir js-runtime run check
pnpm --dir js-runtime run test
npm --prefix app/tools/reader-runtime run check
node app/tools/devtools-lite/test-dist.mjs
```

- [Kotlin checks](./.github/workflows/kotlin-checks.yml) gate the [PR/main build](./.github/workflows/build.yml)
  and [tagged releases](./.github/workflows/release.yml). Use `./gradlew spotlessApply` to apply formatting.
  Run migration verification whenever changing `.sq` or `.sqm` files.
- [JS runtime checks](./.github/workflows/js-runtime-checks.yml) run type checking, ESLint, Prettier
  and host tests independently. Locally, `check` covers the first three; run `test` separately.
- [Reader checks](./.github/workflows/reader-checks.yml) verify the packaged reader assets and DevTools
  preparation. `npm --prefix app/tools/reader-runtime run browser` is an optional Chromium background
  check. The shared browser suite runs in NekoriReader. See the [reader guide](./app/tools/reader-runtime/README.md).

The JS and reader workflows run separately on relevant PRs, pushes to `main`, `v*` tags and manual dispatch.
Host tests do not replace Android device testing.

## Release notes and translations

Describe user-facing changes once under **Unreleased** in [NEKORI_CHANGELOG.md](./NEKORI_CHANGELOG.md).
Keep published sections intact. [CHANGELOG.md](./CHANGELOG.md) is reserved for upstream syncs.

See the [translation guide](./i18n/README.md) for shared Mihon strings, Nekori-specific resources and XML checks.

## Google Drive sync (developers)

Google Drive sync uses the hidden `appDataFolder` and is unavailable without an OAuth client ID.
WebDAV does not need Google credentials. For Drive testing, set the following in gitignored
`local.properties` or use the environment variables below. These values are compiled into the app.

```properties
google.drive.client.id=YOUR_CLIENT_ID.apps.googleusercontent.com
# Optional — Android OAuth clients often have no secret
google.drive.client.secret=
```

Or `GOOGLE_DRIVE_CLIENT_ID` / `GOOGLE_DRIVE_CLIENT_SECRET`.

### Creating OAuth credentials

1. [Google Cloud Console](https://console.cloud.google.com) → enable **Google Drive API**.
2. Configure the OAuth consent screen; add scopes
   `https://www.googleapis.com/auth/drive.file` and `https://www.googleapis.com/auth/drive.appdata`.
3. Create an **Android** OAuth client ID:
   - Package name must match the variant you install (debug from Android Studio is
      `app.yuneko.nekori.dev`; nightly is `app.yuneko.nekori.nightly`; release is `app.yuneko.nekori`).
   - SHA-1 of the keystore that signs that build (debug keystore for local installs).
   - Under Advanced settings, enable **Custom URI scheme**.
4. Put the client ID in `local.properties` and rebuild.

The app’s redirect URI is derived from the client ID as
`com.googleusercontent.apps.<clientIdWithoutSuffix>:/oauth2redirect`.

See the [sync attribution and limitations](./app/src/main/java/eu/kanade/tachiyomi/data/sync/ATTRIBUTION.md).

## Forks

Follow the [license](./LICENSE). Change the name, icon and [application ID](./app/build.gradle.kts).
Omit `-Penable-updater` from fork builds or point the [update checker](./app/src/main/java/eu/kanade/tachiyomi/data/updater/AppUpdateChecker.kt)
at your own releases. Telemetry is off by default; opting in requires your own Firebase configuration.
