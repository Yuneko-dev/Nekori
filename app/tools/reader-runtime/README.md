# Android reader host

The Android WebView assets now come from the shared `@nekori/reader` package; Android does **not** compile the old in-tree TypeScript sources. Author, lint and test reader code in NekoriReader. Electron installs the same package, not an Android `dist` snapshot.

Use Node 24, npm and Git. Run `npm run setup` here to fetch the exact NekoriReader SHA in `package.json`, build it in a temporary checkout and install its archive with the integrity check in `package-lock.json`. No sibling checkout is required. Run `npm run check` to test Android packaging, or `npm run browser` for the optional local background fixture. The full reader browser suite runs in NekoriReader.

To update the reader, replace the SHA in the dependency, run `npm run pack:reader` and `npm install --package-lock-only --ignore-scripts`, then compare the integrity with the Electron host. Commit the manifest and lockfile, not the generated `.reader/` archive.

Gradle invokes `build.mjs` with variant output directories. It copies the package's three scripts and two stylesheets, preserves the reader dependency metafile for AboutLibraries, and checks Android's existing HLS and Video.js files and license metadata against the packaged versions. Mismatches fail the build instead of shipping mixed versions or duplicate assets.
