# CinemaOS (Android TV App)

CinemaOS for Android TV is a free app for watching movies, TV shows and anime on your television, designed for remote-control navigation. It ships with built-in sources, so there is nothing to configure before you start watching.

## Features

- Movies, shows and anime with a TV-friendly home screen and website-style episode lists.
- Built-in sources with provider-priority autoplay and size-aware fallback on slow links.
- Player with tuned buffering, a gradient loader, skip intro/segments and CinemaOS player icons.
- CinemaOS account sync: sign in by scanning a QR code (or via the website) to share watch history and watchlist with [cinemaos.tech](https://cinemaos.me); anime progress syncs via Kitsu.
- In-app updates delivered from this repository's GitHub Releases.

## Downloads

For supported direct MP4, MKV and WebM sources, open the player’s Sources panel and choose **Download playing source**. Progress, cancel/delete actions and offline playback are available in **Settings → Downloads**. Android continues transfers in the background. HLS/DASH playlists and torrents are not supported by this download path.

## Install

1. Open the [Releases](../../releases) page of this repository.
2. Download the latest APK (arm64-v8a for most TV boxes and sticks; the universal APK works everywhere).
3. Sideload it on your Android TV, for example with a USB drive, a file manager app or `adb install`.

After the first install, the app notifies you when a new release is available.

## Building

APKs are built by the manual GitHub Actions workflow [`build-apk.yml`](.github/workflows/build-apk.yml):

1. Add a `TMDB_API_KEY` repository secret (Settings, Secrets and variables, Actions).
2. Open the Actions tab, choose **Build APK** and click **Run workflow** on the `cinemaos` branch.
3. Download the universal and per-ABI APKs from the workflow artifacts or release.

The app is built with Kotlin, Jetpack Compose, TV Material 3 and Media3.

## Credits

CinemaOS is based on the open-source [Nuvio](https://github.com/NuvioMedia/NuvioTV) project. Thanks to its authors and contributors.

## License

[GNU General Public License v3.0](./LICENSE). Original copyright and attribution notices are retained as required by the license.

---

## Upstream Synchronization

This private repository is based on [`cinema-os/CinemaOS-TV-App`](https://github.com/cinema-os/CinemaOS-TV-App) and uses an automated GitHub Actions workflow to stay updated while keeping custom changes safe.

### How Synchronization Works

- **Two-branch strategy:**
  - `cinemaos` — pure, unmodified mirror of `upstream/cinemaos` plus all upstream tags. Only fast-forwarded; never edited directly and never force-pushed.
  - `main` — default branch containing this sync workflow, documentation, and all your custom development commits.
- **Automated workflow ([`sync-upstream.yml`](.github/workflows/sync-upstream.yml)):**
  - Runs automatically once every day at **04:00 UTC** (`schedule`) and supports manual runs (`workflow_dispatch`).
  - Fetches new commits and tags from `upstream/cinemaos`.
  - Fast-forwards the `cinemaos` mirror branch and pushes missing tags (without `--force`).
  - Merges new upstream commits into `main` using `git merge --no-ff` **only** when upstream has commits not yet in `main` (no empty or unnecessary commits).
  - If a merge conflict occurs, it runs `git merge --abort`, never overwrites your code or force-pushes, prints the conflicting files in the workflow summary, and opens/updates a GitHub Issue labeled `sync-conflict`.
- **Permissions & workflow files note:**
  - By default, the workflow uses the built-in `GITHUB_TOKEN` (`contents: write`, `issues: write`) with no hardcoded secrets.
  - Because GitHub blocks `GITHUB_TOKEN` from updating files under `.github/workflows/`, if upstream ever modifies `.github/workflows/build-apk.yml`, the job will report that clearly and skip overwriting. To automate workflow-file updates as well, you may optionally add a fine-grained PAT repository secret named `SYNC_PAT` with **Contents: Read and write** and **Workflows: Read and write** permissions.

### How to Manually Trigger Synchronization

1. Open the **Actions** tab in this repository.
2. Select **Sync Upstream** from the left sidebar.
3. Click **Run workflow** (on branch `main`).
4. Optionally check **dry_run** to test whether upstream updates merge cleanly without pushing any changes.

Or using GitHub CLI:

```bash
gh workflow run sync-upstream.yml --ref main
# Test only (no pushes):
gh workflow run sync-upstream.yml --ref main -f dry_run=true
```

### How to Update Your Custom Version

Make all your custom commits and features on `main` (or feature branches merged into `main`) — **do not commit directly to `cinemaos`**.

```bash
git checkout main
git pull origin main
# make your changes...
git add .
git commit -m "feat: my custom feature"
git push origin main
```

To pull upstream changes locally before the daily schedule runs:

```bash
git fetch origin
git fetch upstream
git checkout main
git merge upstream/cinemaos
git push origin main
```

### How to Resolve Merge Conflicts

When automatic synchronization detects a conflict, it aborts the merge and opens an Issue labeled `sync-conflict` listing the affected files. To resolve:

```bash
git fetch origin
git fetch upstream
git checkout main
git pull origin main
git merge upstream/cinemaos
```

1. Open each conflicting file and keep the desired changes.
2. Stage and complete the merge:
   ```bash
   git add .
   git commit
   git push origin main
   ```
3. The next **Sync Upstream** run will confirm everything is in sync and automatically close the open `sync-conflict` issue.

### How to Check Synchronization Status

- **Actions tab:** Review recent runs of **Sync Upstream** and open the run summary for commit counts, dry-run results, and conflict reports.
- **Issues tab:** Check for any open issue labeled `sync-conflict` (none means sync is healthy).
- **Locally:**
  ```bash
  git fetch origin upstream
  git log --oneline origin/cinemaos..upstream/cinemaos   # commits missing from mirror
  git log --oneline origin/main..upstream/cinemaos       # upstream commits not yet merged into main
  ```
