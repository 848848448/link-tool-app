package com.linktool.app

import android.content.Context
import com.yausername.ytdlp_android.DownloadProgressCallback
import com.yausername.ytdlp_android.UpdateCallback
import com.yausername.ytdlp_android.YoutubeDL
import com.yausername.ytdlp_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Media engine: yt-dlp via the ytdlp-android library (0.9.0).
 *
 * - Best single-file format only: "best[ext=mp4]/best". No ffmpeg is
 *   shipped in this build, so no merged format is requested -- a merge
 *   path that cannot work is not shipped.
 * - JS runtime: yt-dlp is asked for the library-bundled QuickJS runtime
 *   ("--js-runtimes quickjs"); modern YouTube extraction needs a JS
 *   runtime for signature handling.
 * - yt-dlp self-update is checked on first run and then at most weekly,
 *   because YouTube changes often.
 * - Hosts routed straight to yt-dlp include YouTube (and YouTube Music,
 *   via the youtube.com suffix match), archive.org, SoundCloud, Bandcamp
 *   artist pages and Audiomack, as well as the other media sites below.
 */
object MediaEngine {

    private val MEDIA_HOSTS = listOf(
        "youtube.com", "youtu.be", "facebook.com", "fb.watch",
        "instagram.com", "tiktok.com", "x.com", "twitter.com",
        "vimeo.com", "dailymotion.com", "twitch.tv", "soundcloud.com",
        "reddit.com", "streamable.com", "vk.com", "ok.ru",
        "bitchute.com", "rumble.com", "odysee.com",
        "archive.org", "bandcamp.com", "audiomack.com"
    )

    fun isMediaUrl(url: String): Boolean {
        val host = try {
            java.net.URL(url).host.lowercase(Locale.US)
        } catch (e: Exception) {
            return false
        }
        // A bare .m3u8/.mpd link is also a media job for yt-dlp.
        val path = url.substringBefore('?').lowercase(Locale.US)
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return true
        return MEDIA_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    fun init(context: Context) {
        try {
            YoutubeDL.getInstance().init(context)
        } catch (e: Exception) {
            // Initialisation happens again on first download; never crash
            // the app for the media engine.
        }
    }

    /** yt-dlp self-update check: first run, then at most once a week. */
    fun updateIfNeeded(context: Context) {
        try {
            val prefs = context.getSharedPreferences("linktool", Context.MODE_PRIVATE)
            val last = prefs.getLong("ytdlp_last_update", 0)
            val now = System.currentTimeMillis()
            if (last != 0L && now - last < 7L * 24 * 60 * 60 * 1000) return
            YoutubeDL.getInstance().updateYoutubeDL(context, object : UpdateCallback {
                override fun onUpdateAvailable() {}
                override fun onUpdateComplete() {
                    prefs.edit().putLong("ytdlp_last_update", now).apply()
                }
                override fun onFailure(error: Throwable) {}
            })
        } catch (e: Exception) {
        }
    }

    /** Download one media URL into [dir]. Returns the downloaded file, or
     *  null if yt-dlp finished without producing a file. */
    suspend fun download(
        context: Context,
        url: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        YoutubeDL.getInstance().init(context)
        val before = dir.listFiles()?.map { it.name to it.lastModified() }?.toSet() ?: emptySet()
        val request = YoutubeDLRequest(url)
        request.addOption("--no-playlist")
        // Best single file; no ffmpeg in this build, so no merged format.
        request.addOption("--format", "best[ext=mp4]/best")
        // JS runtime for modern YouTube extraction (library-bundled QuickJS).
        request.addOption("--js-runtimes", "quickjs")
        val cookies = Downloader.cookiesFile(context)
        if (cookies.exists()) {
            request.addOption("--cookies", cookies.absolutePath)
        }
        request.addOption("-o", File(dir, "%(title)s.%(ext)s").absolutePath)
        onStatus("לאָד אַראָפּ ווידעא/מוזיק…")
        YoutubeDL.getInstance().execute(
            request,
            DownloadProgressCallback { progress, _, _ ->
                onProgress(progress.toInt().coerceIn(0, 100), -1, -1)
            }
        )
        val after = dir.listFiles() ?: return@withContext null
        val fresh = after.filter { f ->
            (f.name to f.lastModified()) !in before && f.isFile && f.length() > 0
        }
        fresh.maxByOrNull { it.lastModified() }
    }
}
