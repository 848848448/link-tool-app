# Link Tool

Link Tool — Android app that downloads files, media and web pages from a pasted link. Yiddish UI.

## What it does

- Paste a link, tap **אַראָפּלאָדן** (Download).
- Media sites (YouTube, Facebook, Instagram, TikTok, X, Vimeo, archive.org, SoundCloud, Bandcamp, Audiomack, YouTube Music and more) are recognised as media links. In v1.0.0 the yt-dlp engine itself is BLOCKED (see below) — those links still go through the page-grab and in-site hunt, which find direct media files on many of those pages.
- Google Drive share links download the actual shared file (including the large-file confirmation flow). Google Docs / Sheets / Slides are exported (PDF / XLSX / PDF).
- Any other link is downloaded directly; a web page is saved as `.html` together with a JSON analysis (title, clean text, links, images) — and any media embedded in the page (`<video>`, `<audio>`, `<source>`, `og:video`) is downloaded too. The page scan also reads media URLs hidden in the page's raw source (JS player config), sends the page as Referer, and hands playlists (.m3u8/.mpd) to the media engine.
- For one pasted link the app hunts through every way in order, stopping at the first success: Google routes, media engine, direct/page grab, media engine on the page itself, then an in-site hunt (same-site links, scored, top 8). Success is an actual file — if no way finds one, the app says so in one clean line.
- Downloads live in the app's Downloads folder and are listed in the app with Open and Share.
- Cookies: import a `cookies.txt` in Settings to download from places that need your own login.
- File downloads use a 60-second stall timeout (time between bytes), not a total cap, so a slow large file can keep trickling while a stalled connection gives up and lets the chain retry.

## Self-update

Like every app in this family, Link Tool updates itself from this repo's GitHub Releases:

- On launch it fetches `version.json` from the latest release and compares `version_code` with its own (at most once a day).
- When a newer version exists it shows a Yiddish update prompt; on approval it downloads the new APK from the release and installs it in place — every release is signed with the same key (see Releases).
- The "קאָנטראָלירן דערהייַנטיקונגען" button checks for updates manually at any time.
- If the check fails (no network, no release yet), the app just continues normally — it never fails silently into a broken state.

## yt-dlp route — blocked in v1.0.0

The planned media engine was the ytdlp-android library (`com.github.yausername.ytdlp-android:ytdlp-android:0.9.0`), but that repo was deleted from GitHub and JitPack answers 401 Unauthorized for its coordinates (proven by the v1.0.0 bootstrap build failing on that exact URL). The forks found (`mshahzaibkci-dev/ytdlp-android`, `mohad12211/Android-ytdlp`) are full downloader apps, not libraries, so no JitPack/Maven coordinate resolves for them either. The engine is stubbed in `MediaEngine.kt` with the planned design (best single-file format `best[ext=mp4]/best`, no ffmpeg/merge, QuickJS runtime, weekly self-update) ready to wire in when a usable library exists.

## Releases

Releases are built by the `release` workflow (workflow_dispatch) in `.github/workflows/release.yml`. It restores the signing keystore from the repo's Actions secrets (`KEYSTORE_B64`, `KEYSTORE_PASSWORD`, `KEY_PASSWORD`) and fails if they are missing, so every release is signed with the same key and installs over the previous one. The first release was bootstrapped by `.github/workflows/bootstrap.yml`, which generated a fresh keystore for this app.

## Build

Kotlin, minSdk 26, targetSdk 34, AGP 8.5.2, OkHttp 4.12.0. No yt-dlp library in v1.0.0 (blocked — see above).
