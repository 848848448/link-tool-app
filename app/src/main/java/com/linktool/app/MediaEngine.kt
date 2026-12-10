package com.linktool.app

import android.content.Context
import java.io.File
import java.util.Locale

/**
 * Media engine (yt-dlp) -- BLOCKED in v1.0.0, kept as a stub on purpose.
 *
 * The planned engine was the ytdlp-android library
 * (com.github.yausername.ytdlp-android:ytdlp-android:0.9.0), but that
 * repo was deleted from GitHub and JitPack answers 401 Unauthorized
 * for its coordinates (proven by the v1.0.0 bootstrap build failing on
 * that exact URL). The forks found (mshahzaibkci-dev/ytdlp-android,
 * mohad12211/Android-ytdlp) are full downloader apps, not libraries,
 * so no JitPack/Maven coordinate resolves for them either.
 *
 * The planned engine, for when a usable library is available again:
 * best single-file format only ("best[ext=mp4]/best" -- no ffmpeg is
 * shipped, so no merged format), the library-bundled QuickJS runtime
 * ("--js-runtimes quickjs") for modern YouTube extraction, and a
 * yt-dlp self-update check on first run and weekly.
 *
 * Until then, download() throws and the hunt chain moves on: media-site
 * links still go through the direct/page-grab and in-site hunt steps,
 * which find direct media files on many of those pages.
 *
 * Quality choice is wired at this boundary: when the engine offers
 * formats, chooseFormat (QualityPrefs) picks one -- best quality or
 * the user's remembered pick. In this build the stub throws before
 * any format is offered, so the picker cannot be exercised yet.
 */
object MediaEngine {

    /** One downloadable format the engine offers for a media link:
     *  the format id yt-dlp would use, a human label, the file size
     *  in bytes (0 when unknown), and whether it is the best quality. */
    data class FormatOption(
        val id: String,
        val label: String,
        val sizeBytes: Long = 0,
        val isBest: Boolean = false
    )

    // Hosts that WOULD route straight to yt-dlp. Kept so the chain can
    // still recognise them and show the yt-dlp step being tried.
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
        val path = url.substringBefore('?').lowercase(Locale.US)
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) return true
        return MEDIA_HOSTS.any { host == it || host.endsWith(".$it") }
    }

    fun init(context: Context) {
        // No engine in this build.
    }

    fun updateIfNeeded(context: Context) {
        // No engine in this build.
    }

    suspend fun download(
        context: Context,
        url: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit,
        chooseFormat: (suspend (List<FormatOption>) -> FormatOption?)? = null
    ): File? {
        // BLOCKED: no yt-dlp library resolves for this build (see the
        // class comment). The chain catches this and moves on.
        throw Exception("yt-dlp route is not available in this build (no yt-dlp library)")
    }
}
