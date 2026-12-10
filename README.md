# Link Tool

Link Tool — Android app that downloads files, media and web pages from a pasted link. Yiddish UI.

## What it does

- Paste a link, tap **אַראָפּלאָדן** (Download).
- Media sites (YouTube, Facebook, Instagram, TikTok, X, Vimeo and 1000+ more) are downloaded with yt-dlp.
- Google Drive share links download the actual shared file (including the large-file confirmation flow). Google Docs / Sheets / Slides are exported (PDF / XLSX / PDF).
- Any other link is downloaded directly; a web page is saved as `.html` together with a JSON analysis (title, clean text, links, images) — and any media embedded in the page (`<video>`, `<audio>`, `<source>`, `og:video`) is downloaded too. The page scan also reads media URLs hidden in the page's raw source (JS player config), sends the page as Referer, and hands playlists (.m3u8/.mpd) to yt-dlp.
- For one pasted link the app hunts through every way in order, stopping at the first success: Google routes, yt-dlp, direct/page grab, yt-dlp on the page itself, then an in-site hunt (same-site links, scored, top 8). Success is an actual file — if no way finds one, the app says so in one clean line.
- Downloads live in the app's Downloads folder and are listed in the app with Open and Share.
- Cookies: import a `cookies.txt` in Settings to download from places that need your own login.
- The app checks for updates from this repo's GitHub Releases and can install a new version in place.

## Releases

Releases are built by the `release` workflow (workflow_dispatch) in `.github/workflows/release.yml`. It restores the signing keystore from the repo's Actions secrets (`KEYSTORE_B64`, `KEYSTORE_PASSWORD`, `KEY_PASSWORD`) and fails if they are missing, so every release is signed with the same key and installs over the previous one. The first release was bootstrapped by `.github/workflows/bootstrap.yml`, which generated a fresh keystore for this app.

## Build

Kotlin, minSdk 26, targetSdk 34, AGP 8.5.2, OkHttp 4.12.0, yt-dlp-android 0.9.0 (JitPack).
