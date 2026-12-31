# BNKHUB TV

BNKHUB TV is a free Android TV app for discovering and watching movies, series and anime with remote-control navigation. It includes built-in sources and a custom BNKHUB interface, icons and player branding.

## Features

- TV-friendly home, search, movie and series pages, and release calendar.
- Built-in sources with provider-priority autoplay and size-aware fallback.
- Player with tuned buffering, subtitles, skip-intro controls and BNKHUB branding.
- BNKHUB account sync and profile features.
- Offline downloads for supported direct MP4, MKV and WebM sources.
- In-app updates from this repository's GitHub Releases. Automatic background downloads use an unmetered connection; automatic installation depends on Android version, permissions and the app's update setting.

## Install

1. Open the [Releases](../../releases) page.
2. Download the newest BNKHUB TV APK for your device (or choose the universal APK).
3. Sideload it on Android TV using a file manager, USB drive or `adb install`.

The app checks for newer releases and displays an update prompt. Background update downloads wait for an unmetered connection to avoid consuming mobile data.

## Downloads

For supported direct video sources, open the player’s Sources panel and choose **Download playing source**. Progress, cancel/delete actions and offline playback are available in **Settings → Downloads**. HLS/DASH playlists and torrents are not supported by this download path.

## Building

Use the **Build BNKHUB APK** workflow in the Actions tab. Add a `TMDB_API_KEY` repository secret if required by the workflow, then run it on the `main` branch. The workflow publishes the universal and device-specific APK assets to a release.

The app is built with Kotlin, Jetpack Compose, TV Material 3 and Media3. It is based on the open-source [Nuvio TV](https://github.com/NuvioMedia/NuvioTV) project; original license and attribution notices are retained.

## Upstream synchronization

The **Sync Upstream** workflow checks for new source updates daily and can also be run manually from Actions. It merges upstream application changes into `main` while preserving BNKHUB-specific branding, icons, account integration and release configuration. If a merge needs manual attention, the workflow reports the conflicting files and does not force-push over custom work.

Keep custom BNKHUB changes on `main`; the source mirror branch is maintained by the sync workflow.

## License

[GNU General Public License v3.0](./LICENSE). Original copyright and attribution notices are retained as required by the license.
