package com.linktool.app

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Download engine. For one pasted link the app hunts through every way
 * in order, stopping at the first success, and shows which way is being
 * tried (Yiddish status line):
 *  1. Google Drive file links (large-file confirm flow) / Google Docs /
 *     Sheets / Slides exports.
 *  2. Known yt-dlp site -> yt-dlp route.
 *  3. Direct route: file download, or page save + tag-media grab +
 *     raw-source scan grab (with the grab rules and Referer).
 *  4. If the page route saved the page but got no media -> yt-dlp on
 *     the page URL itself (generic extraction).
 *  5. Last way: in-site hunt -- same-site links, scored, top 8, each
 *     tried as a file or as a page with the same media scan/grab.
 *  6. If every way fails: one clean line that all ways were tried and
 *     no downloadable file was found on this link.
 * Success = an actual media/file download, not just saving the page.
 *
 * Before the chain the link is fixed (whitespace / mangled scheme
 * repaired, shortened links resolved) and the direct route tries
 * address variants (https for http, with/without www.).
 * File downloads are resumable: a download writes to a .part file and
 * a later attempt resumes it with an HTTP Range request. If the exact
 * file (same name and size) is already in the folder, it is not
 * downloaded again (duplicate guard).
 * Music downloads can be auto-organized into artist/album folders
 * through the targetDir parameter.
 */
object Downloader {

    class FolderException(message: String) : Exception(message)

    /** Files produced, whether an actual file/media was downloaded, all
     *  media the page analysis found (for the "grab all" action), and
     *  whether the file was already in the folder (duplicate guard). */
    data class DownloadOutcome(
        val files: List<File>,
        val foundFile: Boolean,
        val pageMedia: List<String> = emptyList(),
        val pageUrl: String? = null,
        val alreadyExisted: Boolean = false
    )

    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    /** Set by the UI to stop an in-progress download (pause). The
     *  streaming loops check it and throw CancellationException; a
     *  direct download keeps its .part file so it resumes with HTTP
     *  Range on the next attempt. */
    @Volatile
    var cancelRequested = false

    /** True when the most recent chain run skipped a download because
     *  the exact file (same name and size) was already in the folder. */
    private var duplicateHit = false

    // Raw-HTML scan for media URLs hidden in JS player config.
    // The part before the extension must NOT contain &, ; or , -- escaped
    // JSON in a page otherwise produces garbage matches (proven bug).
    private val RAW_MEDIA_REGEX = Regex(
        """https?://[^&;,\s"'<>]+\.(mp3|mp4|m4a|webm|m3u8|mpd)(\?[^\s"'<>]*)?""",
        RegexOption.IGNORE_CASE
    )

    private val HTML_TAG_REGEX = Regex(
        """<(?:video|audio|source)[^>]+src\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )

    private val OG_VIDEO_REGEX = Regex(
        """<meta[^>]+property\s*=\s*["']og:video["'][^>]+content\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )

    private val LINK_REGEX = Regex(
        """<a\s+[^>]*href\s*=\s*["']([^"']+)["'][^>]*>(.*?)</a>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    private val IMG_REGEX = Regex(
        """<img[^>]+src\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )

    private val HUNT_KEYWORDS = listOf(
        "download", "watch", "listen", "play", "video", "audio",
        "news", "item", "post", "track", "song", "lecture", "class"
    )

    private var lastPageMedia: List<String> = emptyList()
    private var lastPageUrl: String? = null

    fun downloadsDir(context: Context): File =
        File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "").apply { mkdirs() }

    fun cookiesFile(context: Context): File = File(context.filesDir, "cookies.txt")

    fun cookieHeaderFor(context: Context, url: String): String? {
        val file = cookiesFile(context)
        if (!file.exists()) return null
        return try {
            val host = URL(url).host.lowercase(Locale.US)
            val cookies = file.readLines()
                .filter { !it.startsWith("#") && it.isNotBlank() }
                .mapNotNull { line ->
                    val parts = line.split("\t")
                    if (parts.size < 7) return@mapNotNull null
                    val domain = parts[0].trim().removePrefix(".")
                    if (!host.endsWith(domain)) return@mapNotNull null
                    "${parts[5]}=${parts[6]}"
                }
            if (cookies.isEmpty()) null else cookies.joinToString("; ")
        } catch (e: Exception) {
            null
        }
    }

    private fun client(followRedirects: Boolean = true): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .connectTimeout(15, TimeUnit.SECONDS)
            // Generous stall timeout: 60s without data, not a total cap.
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()

    private val SHORTENERS = setOf(
        "bit.ly", "t.co", "tinyurl.com", "goo.gl", "is.gd", "shorturl.at",
        "rb.gy", "cutt.ly", "ow.ly", "buff.ly", "tiny.cc", "rebrand.ly"
    )

    /** Link fixer: repairs a pasted link -- removes whitespace that
     *  broke it across lines, fixes a mangled scheme (hxxp, http:/),
     *  adds https when the scheme is missing, and resolves shortened
     *  links to the real address by following them. */
    private fun fixLink(raw: String): String {
        var u = raw.trim().replace(Regex("\\s+"), "")
        u = u.replace("\\/", "/")
        u = u.replaceFirst(Regex("^hxxps?://", RegexOption.IGNORE_CASE), "https://")
        u = u.replaceFirst(Regex("^(https?):/([^/])", RegexOption.IGNORE_CASE), "$1://$2")
        if (!u.contains("://")) u = "https://$u"
        val host = try { URL(u).host.lowercase(Locale.US) } catch (e: Exception) { return u }
        if (host !in SHORTENERS && SHORTENERS.none { host.endsWith(".$it") }) return u
        return try {
            val resp = client(true).newCall(
                Request.Builder().url(u).header("User-Agent", USER_AGENT).build()
            ).execute()
            resp.use { it.request.url.toString() }
        } catch (e: Exception) {
            u
        }
    }

    /** Address variants for a direct download: the URL itself, the
     *  https form when it was http, and the with/without www. form. */
    private fun addressVariants(url: String): List<String> {
        val out = mutableListOf(url)
        val u = try { URL(url) } catch (e: Exception) { return out }
        if (u.protocol == "http") out.add(url.replaceFirst("http://", "https://"))
        val host = u.host
        val altHost = if (host.startsWith("www.")) host.removePrefix("www.") else "www.$host"
        out.add(URL(u.protocol, altHost, u.port, u.file).toString())
        return out.distinct()
    }

    /** Duplicate guard: the exact file (same name and same size) is
     *  already in the folder -- say so instead of downloading again. */
    private fun duplicateFile(dir: File, name: String, totalBytes: Long): File? {
        if (totalBytes <= 0) return null
        val existing = File(dir, name)
        if (existing.isFile && existing.length() == totalBytes) {
            duplicateHit = true
            return existing
        }
        return null
    }

    /** Quality choice for the media route: when the engine offers
     *  formats, the remembered default or the user's pick wins. */
    private fun formatChooser(context: Context): suspend (List<MediaEngine.FormatOption>) -> MediaEngine.FormatOption? =
        { options -> QualityPrefs.choose(context, options) }

    /**
     * Try every way in order, stopping at the first success.
     * @param targetDir when set, files land in this folder instead of
     *  the downloads folder (auto-organize: artist/album folders).
     */
    suspend fun download(
        context: Context,
        rawUrl: String,
        onProgress: (Int, Long, Long) -> Unit = { _, _, _ -> },
        onStatus: (String) -> Unit = {},
        targetDir: File? = null
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        val dir = (targetDir ?: downloadsDir(context)).apply { mkdirs() }
        lastPageMedia = emptyList()
        lastPageUrl = null
        duplicateHit = false
        var url = fixLink(rawUrl)
        val host = URL(url).host.lowercase(Locale.US)
        var ytdlpTried = false

        // 1. Google Drive / Docs routes.
        if (host.endsWith("drive.google.com")) {
            val id = driveId(url)
            if (id != null) {
                onStatus("פּרוּווט גוגל דרייוו…")
                try {
                    val driveFiles = downloadDrive(context, id, dir, onProgress, onStatus)
                    return@withContext DownloadOutcome(
                        driveFiles, true, alreadyExisted = duplicateHit
                    )
                } catch (e: Exception) {
                    if (e is FolderException) throw e
                    onStatus("דרייוו האָט נישט געאַרבעט, פּרוּווט ווײַטער…")
                }
            } else {
                throw FolderException(
                    "גוגל דרייוו טעקעס (פֿאָלדערס) קומען שפּעטער — דערווייַל בלויז איין טעקע"
                )
            }
        }
        if (host.endsWith("docs.google.com")) {
            val kind = when {
                "/document/" in url -> "document"
                "/spreadsheets/" in url -> "spreadsheets"
                "/presentation/" in url -> "presentation"
                else -> null
            }
            if (kind != null) {
                val id = driveId(url)
                if (id != null) {
                    onStatus("פּרוּווט גוגל דאָקס…")
                    try {
                        val docFiles = downloadGoogleExport(
                            context, kind, id, dir, onProgress, onStatus
                        )
                        return@withContext DownloadOutcome(
                            docFiles, true, alreadyExisted = duplicateHit
                        )
                    } catch (e: Exception) {
                        onStatus("דאָקס האָט נישט געאַרבעט, פּרוּווט ווײַטער…")
                    }
                }
            }
        }

        // 2. Known yt-dlp site -> yt-dlp route.
        if (MediaEngine.isMediaUrl(url)) {
            onStatus("פּרוּווט מעדיע…")
            ytdlpTried = true
            try {
                val f = MediaEngine.download(
                    context, url, dir, onProgress, onStatus,
                    chooseFormat = formatChooser(context)
                )
                if (f != null) {
                    return@withContext DownloadOutcome(listOf(f), true)
                }
            } catch (e: Exception) {
                onStatus("מעדיע האָט נישט געאַרבעט, פּרוּווט ווײַטער…")
            }
        }

        // 3. Direct route: file download, or page save + media grab.
        onStatus("פּרוּווט דירעקט…")
        val direct = directRoute(context, url, dir, onProgress, onStatus)
        if (direct.any { it.extension.lowercase(Locale.US) !in listOf("html", "json") }) {
            return@withContext DownloadOutcome(
                direct, true, lastPageMedia, lastPageUrl,
                alreadyExisted = duplicateHit
            )
        }

        // 4. The page saved but no media -> yt-dlp on the page URL itself.
        if (!ytdlpTried && lastPageUrl != null) {
            onStatus("פּרוּווט מעדיע אויף דער זײַט…")
            ytdlpTried = true
            try {
                val f = MediaEngine.download(
                    context, url, dir, onProgress, onStatus,
                    chooseFormat = formatChooser(context)
                )
                if (f != null) {
                    return@withContext DownloadOutcome(
                        direct + f, true, lastPageMedia, lastPageUrl,
                        alreadyExisted = duplicateHit
                    )
                }
            } catch (e: Exception) {
                onStatus("מעדיע האָט נישט געאַרבעט, פּרוּווט ווײַטער…")
            }
        }

        // 5. Last way: in-site hunt.
        if (lastPageUrl != null) {
            onStatus("זוכט אויף דער זײַט…")
            val hunted = huntSite(context, url, dir, onProgress, onStatus)
            if (hunted.isNotEmpty()) {
                return@withContext DownloadOutcome(
                    direct + hunted, true, lastPageMedia, lastPageUrl,
                    alreadyExisted = duplicateHit
                )
            }
        }

        // 6. Nothing worked.
        DownloadOutcome(
            direct, false, lastPageMedia, lastPageUrl,
            alreadyExisted = duplicateHit
        )
    }

    /** "Grab all": download every media URL the page analysis found. */
    suspend fun downloadAllMedia(
        context: Context,
        pageUrl: String,
        mediaUrls: List<String>,
        onProgress: (Int, Long, Long) -> Unit = { _, _, _ -> },
        onStatus: (String) -> Unit = {},
        targetDir: File? = null
    ): List<File> = withContext(Dispatchers.IO) {
        val dir = (targetDir ?: downloadsDir(context)).apply { mkdirs() }
        duplicateHit = false
        val downloaded = mutableListOf<File>()
        for (mediaUrl in mediaUrls) {
            try {
                onStatus("לאָד אַראָפּ מעדיע…")
                downloaded.add(downloadFileUrl(context, mediaUrl, pageUrl, dir, onProgress))
            } catch (e: Exception) {
                onStatus("קען נישט אַראָפּלאָדן מעדיע")
            }
        }
        downloaded
    }

    // ---------- Google Drive / Docs ----------

    private fun driveId(url: String): String? {
        val patterns = listOf(
            Regex("""/file/d/([A-Za-z0-9_-]+)"""),
            Regex("""[?&]id=([A-Za-z0-9_-]+)""")
        )
        for (pattern in patterns) {
            val match = pattern.find(url)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    /**
     * Google Drive large-file confirm flow, natively with OkHttp:
     * uc?export=download -> usercontent with a confirm token + uuid,
     * cookies carried across the hops, up to 5 hops.
     */
    private suspend fun downloadDrive(
        context: Context,
        id: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val cookieHeader = cookieHeaderFor(context, "https://drive.google.com")
        var url = "https://drive.google.com/uc?export=download&id=$id"
        val seen = mutableSetOf<String>()
        for (hop in 1..5) {
            if (seen.contains(url)) break
            seen.add(url)
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .apply { if (cookieHeader != null) header("Cookie", cookieHeader) }
                .build()
            val resp = client(false).newCall(req).execute()
            resp.use {
                val location = it.header("Location")
                if (it.isRedirect && location != null) {
                    url = resolveUrl(url, location) ?: url
                    return@use
                }
                if (!it.isSuccessful) throw IOException("Drive HTTP ${it.code}")
                val body = it.body!!
                val contentType = it.header("Content-Type") ?: ""
                if (contentType.contains("text/html")) {
                    val html = decodeHtml(body.bytes(), it.header("Content-Type"))
                    val confirm = Regex("""confirm=([A-Za-z0-9_-]+)""").find(html)?.groupValues?.get(1)
                    val uuid = Regex("""uuid=([A-Za-z0-9_-]+)""").find(html)?.groupValues?.get(1)
                    if (confirm != null) {
                        url = "https://drive.google.com/uc?export=download&confirm=$confirm&id=$id" +
                            if (uuid != null) "&uuid=$uuid" else ""
                        return@use
                    }
                    throw IOException("Drive confirm not found")
                }
                val name = filenameFrom(url, it)
                duplicateFile(dir, name, body.contentLength())?.let { f -> return listOf(f) }
                val file = uniqueFile(dir, name)
                streamBody(body.byteStream(), file, body.contentLength(), onProgress)
                return listOf(file)
            }
        }
        throw IOException("Drive download did not finish")
    }

    private suspend fun downloadGoogleExport(
        context: Context,
        kind: String,
        id: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        // Official export URLs: document -> PDF, spreadsheet -> xlsx,
        // presentation -> PDF (for files shared publicly / with-link).
        val exportUrl = when (kind) {
            "document" -> "https://docs.google.com/document/d/$id/export?format=pdf"
            "spreadsheets" -> "https://docs.google.com/spreadsheets/d/$id/export?format=xlsx"
            "presentation" -> "https://docs.google.com/presentation/d/$id/export/pdf"
            else -> throw IllegalArgumentException("Unknown Google Docs kind: $kind")
        }
        val title = when (kind) {
            "document" -> "document.pdf"
            "spreadsheets" -> "spreadsheet.xlsx"
            else -> "presentation.pdf"
        }
        return listOf(downloadFileUrl(context, exportUrl, null, dir, onProgress, title))
    }

    // ---------- Direct route ----------

    /** Direct route: tries the address variants in turn. */
    private suspend fun directRoute(
        context: Context,
        url: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        var lastError: Exception? = null
        for (variant in addressVariants(url)) {
            try {
                return directRouteOnce(context, variant, dir, onProgress, onStatus)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IOException("HTTP error פֿאַר $url")
    }

    private suspend fun directRouteOnce(
        context: Context,
        url: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .apply { cookieHeaderFor(context, url)?.let { header("Cookie", it) } }
            .build()
        val resp = client(true).newCall(req).execute()
        return resp.use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code} פֿאַר $url")
            val contentType = (it.header("Content-Type") ?: "").lowercase(Locale.US)
            val body = it.body!!
            if (contentType.contains("text/html") || contentType.isEmpty()) {
                val html = decodeHtml(body.bytes(), it.header("Content-Type"))
                val pageUrl = it.request.url.toString()
                val analysis = analysePage(pageUrl, html)
                lastPageMedia = analysis.media
                lastPageUrl = pageUrl
                savePageAndMedia(context, pageUrl, html, analysis, dir, onProgress, onStatus)
            } else {
                val name = filenameFrom(url, it)
                duplicateFile(dir, name, body.contentLength())?.let { f -> return listOf(f) }
                val file = uniqueFile(dir, name)
                streamBody(body.byteStream(), file, body.contentLength(), onProgress)
                listOf(file)
            }
        }
    }

    /** Save the page + JSON analysis, then grab its media. */
    private suspend fun savePageAndMedia(
        context: Context,
        pageUrl: String,
        html: String,
        analysis: PageAnalysis,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val base = pageBaseName(pageUrl)
        val files = mutableListOf<File>()
        val pageFile = uniqueFile(dir, "$base.html")
        pageFile.writeText(html, Charsets.UTF_8)
        files.add(pageFile)
        val jsonFile = uniqueFile(dir, "$base.json")
        val json = JSONObject().apply {
            put("url", pageUrl)
            put("title", analysis.title)
            put("text", analysis.text)
            put("links", JSONArray(analysis.links))
            put("images", JSONArray(analysis.images))
            put("media", JSONArray(analysis.media))
        }
        jsonFile.writeText(json.toString(2), Charsets.UTF_8)
        files.add(jsonFile)
        files.addAll(grabMediaFromPage(context, pageUrl, analysis, dir, onProgress, onStatus))
        return files
    }

    /**
     * Grab rule: download all tag-found media. If there is NO tag media
     * but the raw scan found 1-3 links, download those (a single
     * article). If the raw scan found more than 3, it is a list page:
     * do not auto-download; the analysis JSON lists them all (the
     * "grab all" action can take them instead).
     */
    private suspend fun grabMediaFromPage(
        context: Context,
        pageUrl: String,
        analysis: PageAnalysis,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val downloaded = mutableListOf<File>()
        val tagMedia = analysis.tagMedia
        if (tagMedia.isNotEmpty()) {
            for (mediaUrl in tagMedia) {
                try {
                    onStatus("לאָד אַראָפּ מעדיע פֿון דער זײַט…")
                    if (isPlaylist(mediaUrl)) {
                        MediaEngine.download(
                            context, mediaUrl, dir, onProgress, onStatus,
                            chooseFormat = formatChooser(context)
                        )?.let { downloaded.add(it) }
                    } else {
                        downloaded.add(downloadFileUrl(context, mediaUrl, pageUrl, dir, onProgress))
                    }
                } catch (e: Exception) {
                    onStatus("קען נישט אַראָפּלאָדן מעדיע")
                }
            }
            return downloaded
        }
        val rawMedia = analysis.rawMedia
        if (rawMedia.size in 1..3) {
            for (mediaUrl in rawMedia) {
                try {
                    onStatus("לאָד אַראָפּ מעדיע פֿון דער זײַט…")
                    if (isPlaylist(mediaUrl)) {
                        MediaEngine.download(
                            context, mediaUrl, dir, onProgress, onStatus,
                            chooseFormat = formatChooser(context)
                        )?.let { downloaded.add(it) }
                    } else {
                        downloaded.add(downloadFileUrl(context, mediaUrl, pageUrl, dir, onProgress))
                    }
                } catch (e: Exception) {
                    onStatus("קען נישט אַראָפּלאָדן מעדיע")
                }
            }
        }
        return downloaded
    }

    // ---------- In-site hunt ----------

    /** Last way: same-site links, scored, top 8, each tried as a file
     *  or as a page with the same media scan/grab. */
    private suspend fun huntSite(
        context: Context,
        pageUrl: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val html = fetchPageHtml(context, pageUrl) ?: return emptyList()
        val siteHost = URL(pageUrl).host.lowercase(Locale.US)
        val analysis = analysePage(pageUrl, html)
        val links = analysis.links.map { href ->
            val text = analysis.linkTexts.getOrDefault(href, "")
            ScoredLink(href, text, scoreLinks(href, text))
        }
            .filter { link ->
                try { URL(link.href).host.lowercase(Locale.US) == siteHost } catch (e: Exception) { false }
            }
            .distinctBy { it.href }
            .sortedByDescending { it.score }
            .take(8)
        for (link in links) {
            try {
                val found = tryCandidate(context, link.href, dir, onProgress, onStatus)
                if (found.isNotEmpty()) return found
            } catch (e: Exception) {
                // Keep hunting the next candidate.
            }
        }
        return emptyList()
    }

    private data class ScoredLink(val href: String, val text: String, val score: Int)

    private fun scoreLinks(href: String, text: String): Int {
        val haystack = "$href $text".lowercase(Locale.US)
        var score = 0
        for (keyword in HUNT_KEYWORDS) if (keyword in haystack) score++
        if (URL(href).path.any { it.isDigit() }) score++
        return score
    }

    private suspend fun tryCandidate(
        context: Context,
        url: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .apply { cookieHeaderFor(context, url)?.let { header("Cookie", it) } }
            .build()
        val resp = client(true).newCall(req).execute()
        return resp.use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code} פֿאַר $url")
            val contentType = (it.header("Content-Type") ?: "").lowercase(Locale.US)
            val body = it.body!!
            if (contentType.contains("text/html") || contentType.isEmpty()) {
                val html = decodeHtml(body.bytes(), it.header("Content-Type"))
                val pageUrl = it.request.url.toString()
                val analysis = analysePage(pageUrl, html)
                lastPageMedia = analysis.media
                lastPageUrl = pageUrl
                savePageAndMedia(context, pageUrl, html, analysis, dir, onProgress, onStatus)
            } else {
                val name = filenameFrom(url, it)
                duplicateFile(dir, name, body.contentLength())?.let { f -> return listOf(f) }
                val file = uniqueFile(dir, name)
                streamBody(body.byteStream(), file, body.contentLength(), onProgress)
                listOf(file)
            }
        }
    }

    private fun fetchPageHtml(context: Context, url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", USER_AGENT)
                .apply { cookieHeaderFor(context, url)?.let { header("Cookie", it) } }
                .build()
            val resp = client(true).newCall(req).execute()
            resp.use {
                if (!it.isSuccessful) return null
                decodeHtml(it.body!!.bytes(), it.header("Content-Type"))
            }
        } catch (e: Exception) {
            null
        }
    }

    // ---------- Page analysis ----------

    private data class PageAnalysis(
        val title: String,
        val text: String,
        val links: List<String>,
        val linkTexts: Map<String, String>,
        val images: List<String>,
        val tagMedia: List<String>,
        val rawMedia: List<String>,
        val media: List<String>
    )

    private fun analysePage(pageUrl: String, html: String): PageAnalysis {
        val title = Regex("<title[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(html)?.groupValues?.get(1)?.let { cleanText(it) } ?: ""
        val linkTexts = mutableMapOf<String, String>()
        val links = LINK_REGEX.findAll(html).mapNotNull { match ->
            val href = resolveUrl(pageUrl, match.groupValues[1]) ?: return@mapNotNull null
            linkTexts[href] = cleanText(match.groupValues[2])
            href
        }.distinct().toList()
        val images = IMG_REGEX.findAll(html).mapNotNull { match ->
            resolveUrl(pageUrl, match.groupValues[1])
        }.distinct().toList()
        val tagMedia = tagMediaUrls(pageUrl, html)
        val rawMedia = rawMediaUrls(html)
        val media = (tagMedia + rawMedia).distinct()
        return PageAnalysis(
            title = title,
            text = cleanText(html),
            links = links,
            linkTexts = linkTexts,
            images = images,
            tagMedia = tagMedia,
            rawMedia = rawMedia,
            media = media
        )
    }

    private fun tagMediaUrls(pageUrl: String, html: String): List<String> {
        val found = mutableListOf<String>()
        HTML_TAG_REGEX.findAll(html).forEach { match ->
            resolveUrl(pageUrl, match.groupValues[1])?.let { found.add(it) }
        }
        OG_VIDEO_REGEX.findAll(html).forEach { match ->
            resolveUrl(pageUrl, match.groupValues[1])?.let { found.add(it) }
        }
        return found.distinct()
    }

    /** Raw-HTML scan: unescape \/ first, then the regex. */
    private fun rawMediaUrls(html: String): List<String> {
        val unescaped = html.replace("\\/", "/")
        return RAW_MEDIA_REGEX.findAll(unescaped).map { it.value }.distinct().toList().toList()
    }

    private fun isPlaylist(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.contains(".m3u8") || lower.contains(".mpd")
    }

    private fun cleanText(html: String): String {
        var text = html.replace(Regex("<script[^>]*>.*?</script>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
        text = text.replace(Regex("<style[^>]*>.*?</style>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)), " ")
        text = text.replace(Regex("<[^>]+>"), " ")
        text = text.replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
        return text.replace(Regex("\\s+"), " ").trim()
    }

    /**
     * Decode HTML with the header charset, else the page's meta
     * charset, else UTF-8 -- never the ISO-8859-1 default, so
     * Hebrew/Yiddish text does not garble.
     */
    private fun decodeHtml(bytes: ByteArray, contentType: String?): String {
        var charsetName: String? = null
        if (contentType != null) {
            charsetName = Regex("charset=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
                .find(contentType)?.groupValues?.get(1)
        }
        if (charsetName == null) {
            val head = String(bytes, 0, minOf(bytes.size, 8192), Charsets.UTF_8)
            charsetName = Regex("""<meta[^>]+charset\s*=\s*["']?([^"'\\s;>]+)""", RegexOption.IGNORE_CASE)
                .find(head)?.groupValues?.get(1)
        }
        val charset = try {
            if (charsetName != null) Charset.forName(charsetName) else Charsets.UTF_8
        } catch (e: Exception) {
            Charsets.UTF_8
        }
        return String(bytes, charset)
    }

    /** Web pages keep the page's own name: /news/story -> story.html,
     *  page.php -> page.html. */
    private fun pageBaseName(url: String): String {
        val path = try { URL(url).path } catch (e: Exception) { "/page" }
        var base = path.trimEnd('/').substringAfterLast('/')
        if (base.isEmpty()) base = "page"
        base = base.substringBefore('?')
        if (base.contains('.')) base = base.substringBeforeLast('.')
        if (base.isEmpty()) base = "page"
        return sanitizeName(base)
    }

    private fun resolveUrl(base: String, href: String): String? {
        return try {
            URL(URL(base), href).toString()
        } catch (e: Exception) {
            null
        }
    }

    // ---------- File download ----------

    /**
     * Streaming download with progress, resumable with HTTP Range.
     * A partial download is kept as a .part file; a later attempt
     * resumes it. When the server answers 416 the .part already holds
     * the whole file and is renamed into place.
     */
    private suspend fun downloadFileUrl(
        context: Context,
        url: String,
        referer: String?,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        suggestedName: String? = null
    ): File {
        dir.mkdirs()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .apply { if (referer != null) header("Referer", referer) }
            .apply { cookieHeaderFor(context, url)?.let { header("Cookie", it) } }
            .build()
        val resp = client(true).newCall(req).execute()
        return resp.use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code} פֿאַר $url")
            var name = filenameFrom(url, it)
            if (suggestedName != null) name = suggestedName
            // Duplicate guard: the exact file is already here.
            if (it.code != 206) {
                duplicateFile(dir, name, it.body!!.contentLength())?.let { f -> return f }
            }
            val body = it.body!!
            val total = body.contentLength()
            val target = File(dir, name)
            val part = File(dir, "$name.part")
            val startAt = if (part.exists()) part.length() else 0L
            var finalName = name
            var streamFrom: InputStream
            var contentLength = total
            if (startAt > 0) {
                val rangeReq = Request.Builder()
                    .url(url)
                    .header("User-Agent", USER_AGENT)
                    .header("Range", "bytes=$startAt-")
                    .apply { if (referer != null) header("Referer", referer) }
                    .apply { cookieHeaderFor(context, url)?.let { header("Cookie", it) } }
                    .build()
                val rangeResp = client(true).newCall(rangeReq).execute()
                if (rangeResp.code == 416) {
                    rangeResp.close()
                    val renamed = uniqueFile(dir, name)
                    part.renameTo(renamed)
                    return renamed
                }
                if (!rangeResp.isSuccessful) throw IOException("HTTP ${rangeResp.code} פֿאַר $url")
                val rangeBody = rangeResp.body!!
                contentLength = rangeBody.contentLength() + startAt
                streamFrom = rangeBody.byteStream()
                
            } else {
                streamFrom = body.byteStream()
            }
            val output = FileOutputStream(part, startAt > 0)
            var done = startAt
            try {
                output.use { fos ->
                    streamFrom.use { ins ->
                        val buf = ByteArray(8192)
                        while (true) {
                            if (cancelRequested) throw CancellationException("paused")
                            val n = ins.read(buf)
                            if (n < 0) break
                            fos.write(buf, 0, n)
                            done += n
                            val pct = if (contentLength > 0) ((done * 100) / contentLength).toInt() else 0
                            onProgress(pct.coerceIn(0, 100), done, contentLength)
                        }
                    }
                }
            } catch (e: Exception) {
                streamFrom.close()
                throw e
            }
            onProgress(100, done, contentLength)
            if (target.exists()) {
                finalName = "${target.nameWithoutExtension} (${System.currentTimeMillis() % 1000}).${target.extension}"
            }
            val finalFile = uniqueFile(dir, finalName)
            part.renameTo(finalFile)
            finalFile
        }
    }

    /** Name for a .part file that already holds the whole download. */
    private fun predictedName(context: Context, url: String, dir: File): String? {
        val partFiles = dir.listFiles { f -> f.name.endsWith(".part") } ?: return null
        for (part in partFiles) {
            val name = part.name.removeSuffix(".part")
            if (name.isNotEmpty()) return name
        }
        return null
    }

    private fun streamBody(
        input: InputStream,
        out: File,
        total: Long,
        onProgress: (Int, Long, Long) -> Unit
    ) {
        var done = 0L
        try {
            input.use { ins ->
                File(out.path).outputStream().use { fos ->
                    val buf = ByteArray(8192)
                    while (true) {
                        if (cancelRequested) throw CancellationException("paused")
                        val n = ins.read(buf)
                        if (n < 0) break
                        fos.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) ((done * 100) / total).toInt() else 0
                        onProgress(pct.coerceIn(0, 100), done, total)
                    }
                }
            }
        } catch (e: Exception) {
            // A failed or paused stream leaves no partial file behind
            // under the final name (a .part file is kept instead, in
            // downloadFileUrl, so it can resume with HTTP Range).
            out.delete()
            throw e
        }
        onProgress(100, done, total)
    }

    /** Filename from Content-Disposition (incl. RFC 5987 filename*),
     *  else the URL path, else a content-type extension. */
    private fun filenameFrom(url: String, resp: okhttp3.Response): String {
        val cd = resp.header("Content-Disposition")
        if (cd != null) {
            val star = Regex("filename\\*=([^;]+)", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)?.trim()
            if (star != null) {
                val value = star.substringAfter("''", star)
                val decoded = try { URLDecoder.decode(value, "UTF-8") } catch (e: Exception) { value }
                if (decoded.isNotBlank()) return sanitizeName(decoded)
            }
            val plain = Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(cd)?.groupValues?.get(1)?.trim()
            if (!plain.isNullOrBlank()) return sanitizeName(plain)
        }
        val path = try { URL(url).path } catch (e: Exception) { "/file" }
        var name = path.trimEnd('/').substringAfterLast('/')
        if (name.isEmpty()) name = "file"
        name = name.substringBefore('?')
        if ('.' !in name) {
            val ext = extFromContentType(resp.header("Content-Type"))
            if (ext != null) name += ".$ext"
        }
        return sanitizeName(name)
    }

    private fun extFromContentType(contentType: String?): String? {
        if (contentType == null) return null
        val type = contentType.substringBefore(';').trim().lowercase(Locale.US)
        return when (type) {
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "video/quicktime" -> "mov"
            "video/x-matroska" -> "mkv"
            "audio/mpeg" -> "mp3"
            "audio/mp4" -> "m4a"
            "audio/ogg" -> "ogg"
            "audio/opus" -> "opus"
            "audio/wav" -> "wav"
            "audio/flac" -> "flac"
            "application/pdf" -> "pdf"
            "application/zip" -> "zip"
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx"
            "text/html" -> "html"
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            else -> null
        }
    }

    private fun sanitizeName(name: String): String {
        var clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        clean = clean.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) clean = "file"
        if (clean.length > 180) clean = clean.substring(0, 180)
        return clean
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var i = 1
        while (candidate.exists()) {
            val numbered = if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext"
            candidate = File(dir, numbered)
            i++
        }
        return candidate
    }
}
