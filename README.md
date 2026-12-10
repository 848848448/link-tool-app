# Link Tool

Link Tool — Android app that downloads files, media and web pages from a pasted link. Yiddish UI.

## What it does

- Paste a link, tap **אַראָפּלאָדן** (Download). Many links at once work too — one per line, run as a queue, each with its own progress row showing live speed and estimated seconds remaining.
- Search by name: type a song, single, album or video and get one merged results list (thumbnail, title, artist/uploader, duration, source). One tap downloads it through the normal chain. archive.org search works now; YouTube and SoundCloud search need the yt-dlp engine, which is blocked in v1.0.1 (see below).
- Share in from any app: Share → Link Tool starts the download immediately. A URL already in the clipboard is pre-filled when the app opens.
- Media sites (YouTube, Facebook, Instagram, TikTok, X, Vimeo, archive.org, SoundCloud, Bandcamp, Audiomack, YouTube Music and more) are recognised as media links. In v1.0.1 the yt-dlp engine itself is BLOCKED (see below) — those links still go through the page-grab and in-site hunt, which find direct media files on many of those pages.
- Google Drive share links download the actual shared file (including the large-file confirmation flow). Google Docs / Sheets / Slides are exported (PDF / XLSX / PDF).
- Any other link is downloaded directly; a web page is saved as `.html` together with a JSON analysis (title, clean text, links, images) and any media embedded in the page (`<video>`, `<audio>`, `<source>`, `og:video`) is downloaded too. The page scan also reads media URLs hidden in the page's raw source (JS player config), sends the page as Referer, and hands playlists (.m3u8/.mpd) to the media engine.
- For one pasted link the app hunts through every way in order, stopping at the first success: Google routes, media engine, direct/page grab, media engine on the page itself, then an in-site hunt (same-site links, scored, top 8). Success is an actual file — if no way finds one, the app says so in one clean line.
- The link fixer repairs a pasted link first (whitespace, a mangled scheme, shortened links resolved to the real address) and the direct route tries address variants (https for http, with/without www.).
- If the exact file (same name and size) is already downloaded, the app says so instead of downloading it again.
- Pause/resume and retry: an in-progress download can be paused (a partial direct file is kept and resumed with HTTP Range) and a failed item gets a one-tap retry that re-runs the whole chain.
- "Grab all": when a page's analysis finds more media than the auto-grab takes (a list page), a button downloads everything on that page.
- Library and player: downloaded files are listed by folder (music is filed into artist/album folders), with search, total size, and open/share/delete per item. The player has a music face — big cover art, title/artist, play/pause, next/previous, shuffle and repeat (off/all/one), a seek bar — and the audio list plays one after another, endlessly (radio mode).
- Song quality: files are named "Artist - Title" when both are known, and the library shows artist/album. The cover is kept as the item's artwork in the library. Embedding the cover and metadata INTO the audio file needs ffmpeg, which this build does not ship.
- Quality choice: when the media engine offers formats, the app shows the choices with each option's file size (best quality / smaller file) and remembers the pick; Settings toggles "always ask" / "always best". In v1.0.1 the engine offers no formats, so the picker cannot be exercised yet.
- Lyrics: a "ווערטער" (lyrics) action on a song in the library or a search result fetches the lyrics from the public lyrics.ovh API when it has them; when none are found it says so in one clean line.
- History: every link ever submitted is kept (link, date, result); one tap re-runs it.
- Downloads live in the app's Downloads folder and are listed in the app with Open and Share.
- Cookies: import a `cookies.txt` in Settings to download from places that need your own login.
- File downloads use a 60-second stall timeout (time between bytes), not a total cap, so a slow large file can keep trickling while a stalled connection gives up and lets the chain retry.

## Self-update

Like every app in this family, Link Tool updates itself from this repo's GitHub Releases:

- On launch it fetches `version.json` from the latest release and compares `version_code` with its own (at most once a day).
- When a newer version exists it shows an update prompt in ENGLISH, with the release notes (also in ENGLISH, listing only what that update changes) from `version.json`; on approval it downloads the new APK from the release and installs it in place — every release is signed with the same key (see Releases).
- The "קאָנטראָלירן דערהײַנטיקונגען" button checks for updates manually at any time.
- If the check fails (no network, no release yet), the app just continues normally — it never fails silently into a broken state.

## yt-dlp route — blocked in v1.0.1

The planned media engine was the ytdlp-android library (`com.github.yausername.ytdlp-android:ytdlp-android:0.9.0`), but that repo was deleted from GitHub and JitPack answers 401 Unauthorized for its coordinates (proven when the bootstrap build failed on that exact URL). The forks found (`mshahzaibkci-dev/ytdlp-android`, `mohad12211/Android-ytdlp`) are full downloader apps, not libraries, so no JitPack/Maven coordinate resolves for them either. The engine is stubbed in `MediaEngine.kt` with the planned design (best single-file format `best[ext=mp4]/best`, no ffmpeg/merge, QuickJS runtime, weekly self-update) ready to wire in when a usable library exists. The same block covers YouTube/SoundCloud search (yt-dlp search extractors), the quality-choice picker (it needs the engine's format list), and yt-dlp metadata — and without ffmpeg, no metadata or cover can be embedded into an audio file.

## Releases

Releases are built by the `release` workflow (workflow_dispatch) in `.github/workflows/release.yml`. It decrypts the signing keystore from `keystore/keystore.p12.enc` in the repo (committed by the one-off bootstrap, encrypted with the keystore password) using the repo's Actions secrets (`KEYSTORE_PASSWORD`, `KEY_PASSWORD`) and fails if the encrypted file or the secrets are missing, so every release is signed with the same key and installs over the previous one. The first durable release, v1.0.1, was bootstrapped by `.github/workflows/bootstrap.yml`, which generated a fresh keystore for this app and committed it encrypted; v1.0.0 was published with a signing key that could not be preserved and is superseded by v1.0.1.

## Build

Kotlin, minSdk 26, targetSdk 34, AGP 8.5.2, OkHttp 4.12.0. No yt-dlp library in v1.0.1 (blocked — see above).
