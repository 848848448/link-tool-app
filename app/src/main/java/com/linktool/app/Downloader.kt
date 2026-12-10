package com.linktool.app

import android.content.Context
import android.os.Environment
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
 * File downloads are resumable: a download writes to a .part file and
 * a later attempt resumes it with an HTTP Range request.
 */
object Downloader {

    class FolderException(message: String) : Exception(message)

    /** Files produced, whether an actual file/media was downloaded, and
     *  all media the page analysis found (for the "grab all" action). */
    data class DownloadOutcome(
        val files: List<File>,
        val foundFile: Boolean,
        val pageMedia: List<String> = emptyList(),
        val pageUrl: String? = null
    )

    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    // Raw-HTML scan for media URLs hidden in JS player config.
    // The part before the extension must NOT contain &, ; or , -- escaped
    // JSON in a page otherwise produces garbage matches (proven bug).
    private val RAW_MEDIA_REGEX = Regex(
        """https?://[^&;,\s"'<>]+\.(mp3|mp4|m4a|webm|m3u8|mpd)(\?[^\s"'<>]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val TAG_MEDIA_REGEX = Regex(
        """<(?:video|audio|source)[^>]+src\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE
    )
    private val META_TAG_REGEX = Regex("""<meta[^>]+>""", RegexOption.IGNORE_CASE)
    private val ATTR_REGEX = { name: String ->
        Regex("""$name\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    }
    private val HUNT_KEYWORDS = listOf(
        "download", "watch", "listen", "play", "video", "audio",
        "shiur", "news", "item", "post", "track", "song",
        "lecture", "class", "daf"
    )

    // Media found on the most recently saved page (for "grab all").
    private var lastPageMedia: List<String> = emptyList()
    private var lastPageUrl: String? = null

    fun downloadsDir(context: Context): File {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "Download")
        dir.mkdirs()
        return dir
    }

    fun cookiesFile(context: Context): File = File(context.filesDir, "cookies.txt")

    /** Netscape cookies.txt -> "Cookie" header value for [host], or null. */
    fun cookieHeaderFor(host: String, context: Context): String? {
        val file = cookiesFile(context)
        if (!file.exists()) return null
        val out = mutableListOf<String>()
        file.readLines().forEach { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return@forEach
            val f = t.split("\t")
            if (f.size < 7) return@forEach
            val domain = f[0].trim().removePrefix(".")
            if (host == domain || host.endsWith(".$domain")) {
                out.add("${f[5].trim()}=${f[6].trim()}")
            }
        }
        return if (out.isEmpty()) null else out.joinToString("; ")
    }

    // 60s STALL timeout (time between bytes), NOT a total cap: a slow
    // file (e.g. a 33 MB audio file on a slow network) must be allowed
    // to keep trickling, however long it takes in total. A connection
    // that goes quiet for 60s gives up, so the chain can move on to
    // the next way and retry there.
    private fun client(followRedirects: Boolean): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(followRedirects)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

    suspend fun download(
        context: Context,
        rawUrl: String,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        val dir = downloadsDir(context)
        lastPageMedia = emptyList()
        lastPageUrl = null
        var url = rawUrl.trim()
        if (!url.contains("://")) url = "https://$url"
        val host = URL(url).host.lowercase(Locale.US)
        var ytdlpTried = false
        // 1. Google routes.
        if (host == "drive.google.com" || host.endsWith(".drive.google.com")) {
            if (URL(url).path.contains("/folders/")) {
                throw FolderException(
                    "גוגל דרייוו פֿאָלדערס קומען שפּעטער — פֿאַר v1 נאָר טעקעס"
                )
            }
            val id = driveId(url)
            if (id != null) {
                onStatus("פּרוּווט גוגל דרייוו…")
                try {
                    return@withContext DownloadOutcome(
                        downloadDrive(context, id, dir, onProgress, onStatus), true
                    )
                } catch (e: Exception) {
                    onStatus("גוגל דרייוו נישט געלונגען — פּרוּווט ווײַטער…")
                }
            }
        } else if (host == "docs.google.com") {
            val kind = when {
                url.contains("/document/d/") -> "document"
                url.contains("/spreadsheets/d/") -> "spreadsheets"
                url.contains("/presentation/d/") -> "presentation"
                else -> null
            }
            val id = kind?.let { Regex("/d/([^/]+)").find(url)?.groupValues?.get(1) }
            if (kind != null && id != null) {
                onStatus("פּרוּווט גוגל דאָק…")
                try {
                    return@withContext DownloadOutcome(
                        downloadGoogleExport(context, kind, id, dir, onProgress, onStatus), true
                    )
                } catch (e: Exception) {
                    onStatus("גוגל דאָק נישט געלונגען — פּרוּווט ווײַטער…")
                }
            }
        }
        // 2. Known yt-dlp site.
        if (MediaEngine.isMediaUrl(url)) {
            ytdlpTried = true
            onStatus("פּרוּווט yt-dlp…")
            try {
                val f = MediaEngine.download(context, url, dir, onProgress, onStatus)
                if (f != null) return@withContext DownloadOutcome(listOf(f), true)
            } catch (e: Exception) {
                onStatus("yt-dlp נישט געלונגען — פּרוּווט ווײַטער…")
            }
        }
        // 3. Direct route: file, or page save + media grab.
        onStatus("פּרוּווט דירעקט אַראָפּלאָדן…")
        val direct = directRoute(context, url, dir, onProgress, onStatus)
        val found = direct.any {
            it.extension.lowercase(Locale.US) !in listOf("html", "json")
        }
        if (found) return@withContext DownloadOutcome(direct, true, lastPageMedia, lastPageUrl)
        // 4. Page saved but no media: yt-dlp on the page URL itself.
        if (!ytdlpTried) {
            ytdlpTried = true
            onStatus("פּרוּווט yt-dlp אויף דער זײַט…")
            try {
                val f = MediaEngine.download(context, url, dir, onProgress, onStatus)
                if (f != null) return@withContext DownloadOutcome(direct + f, true, lastPageMedia, lastPageUrl)
            } catch (e: Exception) {
            }
        }
        // 5. Last way: hunt inside the site.
        onStatus("זוכט אויף דער זײַט אַליין…")
        val hunted = huntSite(context, url, dir, onProgress, onStatus)
        if (hunted.isNotEmpty()) return@withContext DownloadOutcome(direct + hunted, true, lastPageMedia, lastPageUrl)
        // 6. Every way failed.
        onStatus("אַלע וועגן פּרוּווט — קיין טעקע נישט געפֿונען אויף דעם לינק")
        return@withContext DownloadOutcome(direct, false, lastPageMedia, lastPageUrl)
    }

    /** "Grab all": download every media URL the page analysis found,
     *  used when the auto-grab rule took only part of a list page. */
    suspend fun downloadAllMedia(
        context: Context,
        pageUrl: String,
        mediaUrls: List<String>,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> = withContext(Dispatchers.IO) {
        val dir = downloadsDir(context)
        val out = mutableListOf<File>()
        for (mediaUrl in mediaUrls.distinct()) {
            try {
                if (isPlaylist(mediaUrl)) {
                    val f = MediaEngine.download(context, mediaUrl, dir, onProgress, onStatus)
                    if (f != null) out.add(f)
                } else {
                    out.add(downloadFileUrl(context, mediaUrl, dir, null, pageUrl, onProgress))
                }
            } catch (e: Exception) {
                onStatus("קען נישט אַראָפּלאָדן מעדיע: $mediaUrl")
            }
        }
        out
    }

    private fun driveId(url: String): String? {
        Regex("/file/d/([^/]+)").find(url)?.let { return it.groupValues[1] }
        val q = URL(url).query ?: return null
        return q.split("&").firstOrNull { it.startsWith("id=") }?.substringAfter("id=")
    }

    // ---------- Google Drive ----------
    // uc?export=download -> for big files Drive answers with a confirm form
    // (download_warning). Follow it via drive.usercontent.google.com with the
    // confirm token, keeping cookies across the hops.
    private fun downloadDrive(
        context: Context,
        id: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val http = client(false)
        val jar = mutableMapOf<String, String>()
        var url = "https://drive.google.com/uc?export=download&id=$id"
        repeat(5) {
            val b = Request.Builder().url(url).header("User-Agent", USER_AGENT)
            val ck = cookieHeaderFor("drive.google.com", context)
            val all = jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
            val cookie = listOfNotNull(all.ifEmpty { null }, ck)
                .joinToString("; ").ifEmpty { null }
            if (cookie != null) b.header("Cookie", cookie)
            val resp = http.newCall(b.build()).execute()
            try {
                resp.headers("Set-Cookie").forEach { sc ->
                    val kv = sc.substringBefore(';').split('=', limit = 2)
                    if (kv.size == 2) jar[kv[0].trim()] = kv[1].trim()
                }
                val location = resp.header("Location")
                if (resp.code in 300..399 && location != null) {
                    url = URL(URL(url), location).toString()
                    return@repeat
                }
                if (!resp.isSuccessful) throw IOException("Google Drive HTTP ${resp.code}")
                val ct = resp.header("Content-Type", "") ?: ""
                val disp = resp.header("Content-Disposition")
                if (disp != null || !ct.contains("text/html", ignoreCase = true)) {
                    val file = uniqueFile(dir, filenameFrom(url, resp))
                    streamBody(resp.body!!.byteStream(), file, resp.body!!.contentLength(), onProgress)
                    return listOf(file)
                }
                val html = resp.body!!.string()
                val confirm = Regex("""name="confirm"\s+value="([^"]+)"""")
                    .find(html)?.groupValues?.get(1)
                    ?: Regex("""confirm=([A-Za-z0-9_-]+)""").find(html)?.groupValues?.get(1)
                val uuid = Regex("""uuid=([A-Za-z0-9_-]+)""").find(html)?.groupValues?.get(1)
                if (confirm != null) {
                    url = "https://drive.usercontent.google.com/download?id=$id" +
                        "&export=download&confirm=$confirm" +
                        if (uuid != null) "&uuid=$uuid" else ""
                    return@repeat
                }
                throw IOException("Google Drive: could not confirm this download")
            } finally {
                resp.close()
            }
        }
        throw IOException("Google Drive: download did not complete")
    }

    // ---------- Google Docs / Sheets / Slides ----------
    private fun downloadGoogleExport(
        context: Context,
        kind: String,
        id: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val (exportUrl, ext) = when (kind) {
            "document" -> "https://docs.google.com/document/d/$id/export?format=pdf" to ".pdf"
            "spreadsheets" -> "https://docs.google.com/spreadsheets/d/$id/export?format=xlsx" to ".xlsx"
            else -> "https://docs.google.com/presentation/d/$id/export/pdf" to ".pdf"
        }
        onStatus("לאָד אַראָפּ גוגל דאָק ($ext)…")
        return listOf(downloadFileUrl(context, exportUrl, dir, "$id$ext", null, onProgress))
    }

    // ---------- Direct route ----------
    private suspend fun directRoute(
        context: Context,
        url: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val http = client(true)
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).apply {
            cookieHeaderFor(URL(url).host, context)?.let { header("Cookie", it) }
        }.build()
        val resp = http.newCall(req).execute()
        resp.use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code} פֿאַר $url")
            val ct = it.header("Content-Type", "") ?: ""
            val body = it.body ?: throw IOException("ליידיקער ענטפֿער")
            if (ct.contains("text/html", ignoreCase = true)) {
                val bytes = body.bytes()
                val html = decodeHtml(bytes, it.header("Content-Type"))
                return savePageAndMedia(context, url, html, bytes, dir, onProgress, onStatus)
            }
            val file = uniqueFile(dir, filenameFrom(url, it))
            streamBody(body.byteStream(), file, body.contentLength(), onProgress)
            return listOf(file)
        }
    }

    /** Save the page (.html, keeping the page's own name) + JSON analysis,
     *  then grab media embedded in the page. */
    private suspend fun savePageAndMedia(
        context: Context,
        pageUrl: String,
        html: String,
        htmlBytes: ByteArray,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val base = pageBaseName(pageUrl)
        val htmlFile = uniqueFile(dir, "$base.html")
        htmlFile.writeBytes(htmlBytes)
        val analysis = analysePage(pageUrl, html)
        lastPageMedia = (tagMediaUrls(pageUrl, html) + rawMediaUrls(html)).distinct()
        lastPageUrl = pageUrl
        val downloaded = grabMediaFromPage(context, pageUrl, html, dir, onProgress, onStatus)
        analysis.put("downloaded", JSONArray(downloaded.map { it.name }))
        val jsonFile = uniqueFile(dir, "$base.json")
        jsonFile.writeText(analysis.toString(2), Charsets.UTF_8)
        return listOf(htmlFile, jsonFile) + downloaded
    }

    /** The page-media grab, shared by the direct route and the in-site hunt.
     *  Grab rule: download all tag media. If there is no tag media but the
     *  raw scan found 1-3 links, that is a single article -- download those.
     *  More than 3 means a list page: do not auto-download, the analysis
     *  JSON lists them all. Playlists (.m3u8/.mpd) go to yt-dlp, never
     *  saved as playlist files. Grabbed media is fetched with the page
     *  as Referer (some CDNs return 403 without it). */
    private suspend fun grabMediaFromPage(
        context: Context,
        pageUrl: String,
        html: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val tagMedia = tagMediaUrls(pageUrl, html)
        val rawMedia = rawMediaUrls(html)
        val toDownload: List<String> = when {
            tagMedia.isNotEmpty() -> tagMedia
            rawMedia.size in 1..3 -> rawMedia
            else -> emptyList()
        }
        val downloaded = mutableListOf<File>()
        for (mediaUrl in toDownload.distinct()) {
            try {
                if (isPlaylist(mediaUrl)) {
                    val f = MediaEngine.download(context, mediaUrl, dir, onProgress, onStatus)
                    if (f != null) downloaded.add(f)
                } else {
                    downloaded.add(downloadFileUrl(context, mediaUrl, dir, null, pageUrl, onProgress))
                }
            } catch (e: Exception) {
                onStatus("קען נישט אַראָפּלאָדן מעדיע: $mediaUrl")
            }
        }
        return downloaded
    }

    // ---------- Step 5: in-site hunt ----------
    private suspend fun huntSite(
        context: Context,
        pageUrl: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val html = fetchPageHtml(context, pageUrl) ?: return emptyList()
        val host = URL(pageUrl).host.lowercase(Locale.US)
        for (cand in scoreLinks(pageUrl, html, host).take(8)) {
            try {
                val got = tryCandidate(context, cand.url, pageUrl, dir, onProgress, onStatus)
                if (got.isNotEmpty()) return got
            } catch (e: Exception) {
                // Next candidate.
            }
        }
        return emptyList()
    }

    private fun fetchPageHtml(context: Context, url: String): String? {
        val http = client(true)
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).apply {
            cookieHeaderFor(URL(url).host, context)?.let { header("Cookie", it) }
        }.build()
        val resp = http.newCall(req).execute()
        resp.use {
            if (!it.isSuccessful) return null
            val ct = it.header("Content-Type", "") ?: ""
            if (!ct.contains("text/html", ignoreCase = true)) return null
            return decodeHtml(it.body!!.bytes(), it.header("Content-Type"))
        }
    }

    private data class ScoredLink(val url: String, val score: Int)

    /** Same-site links, scored by keywords in URL/text, +1 if the path
     *  contains a digit. Only links with a positive score are kept. */
    private fun scoreLinks(pageUrl: String, html: String, host: String): List<ScoredLink> {
        val out = mutableMapOf<String, Int>()
        val anchorRegex = Regex(
            """<a[^>]+href\s*=\s*["']([^"']+)["'][^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE
        )
        anchorRegex.findAll(html).forEach { m ->
            val resolved = resolveUrl(pageUrl, m.groupValues[1]) ?: return@forEach
            if (!resolved.startsWith("http")) return@forEach
            val uHost = try {
                URL(resolved).host.lowercase(Locale.US)
            } catch (e: Exception) {
                return@forEach
            }
            if (uHost != host) return@forEach
            val text = cleanText(m.groupValues[2])
            val hay = (resolved + " " + text).lowercase(Locale.US)
            var score = HUNT_KEYWORDS.count { hay.contains(it) }
            if (URL(resolved).path.any { it.isDigit() }) score += 1
            if (score > 0) out[resolved] = maxOf(out[resolved] ?: 0, score)
        }
        return out.entries.sortedByDescending { it.value }
            .map { ScoredLink(it.key, it.value) }
    }

    /** One hunt candidate: a file is downloaded; a page gets the same
     *  media scan/grab, with the pasted page as Referer. */
    private suspend fun tryCandidate(
        context: Context,
        candUrl: String,
        referer: String,
        dir: File,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> {
        val http = client(true)
        val req = Request.Builder().url(candUrl).header("User-Agent", USER_AGENT)
            .header("Referer", referer).apply {
                cookieHeaderFor(URL(candUrl).host, context)?.let { header("Cookie", it) }
            }.build()
        val resp = http.newCall(req).execute()
        resp.use {
            if (!it.isSuccessful) return emptyList()
            val ct = it.header("Content-Type", "") ?: ""
            val body = it.body ?: return emptyList()
            if (ct.contains("text/html", ignoreCase = true)) {
                val bytes = body.bytes()
                val html = decodeHtml(bytes, it.header("Content-Type"))
                return grabMediaFromPage(context, candUrl, html, dir, onProgress, onStatus)
            }
            val file = uniqueFile(dir, filenameFrom(candUrl, it))
            streamBody(body.byteStream(), file, body.contentLength(), onProgress)
            return listOf(file)
        }
    }

    private fun analysePage(pageUrl: String, html: String): JSONObject {
        val title = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)?.let { cleanText(it) } ?: ""
        val links = JSONArray()
        Regex("""<a[^>]+href\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).mapNotNull { resolveUrl(pageUrl, it.groupValues[1]) }
            .filter { it.startsWith("http") }.distinct().take(500)
            .forEach { links.put(it) }
        val images = JSONArray()
        Regex("""<img[^>]+src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).mapNotNull { resolveUrl(pageUrl, it.groupValues[1]) }
            .filter { it.startsWith("http") }.distinct().take(200)
            .forEach { images.put(it) }
        val allMedia = (tagMediaUrls(pageUrl, html) + rawMediaUrls(html)).distinct()
        return JSONObject().apply {
            put("url", pageUrl)
            put("title", title)
            put("text", cleanText(html).take(20000))
            put("links", links)
            put("images", images)
            put("media", JSONArray(allMedia))
        }
    }

    private fun tagMediaUrls(pageUrl: String, html: String): List<String> {
        val out = mutableListOf<String>()
        TAG_MEDIA_REGEX.findAll(html).forEach {
            resolveUrl(pageUrl, it.groupValues[1])?.let { u -> out.add(u) }
        }
        META_TAG_REGEX.findAll(html).forEach { m ->
            val tag = m.value
            val prop = ATTR_REGEX("property").find(tag)?.groupValues?.get(1) ?: return@forEach
            if (prop == "og:video" || prop == "og:video:url") {
                ATTR_REGEX("content").find(tag)?.groupValues?.get(1)?.let { c ->
                    resolveUrl(pageUrl, c)?.let { u -> out.add(u) }
                }
            }
        }
        return out.filter { it.startsWith("http") }.distinct()
    }

    /** Raw-HTML scan: unescape \/ first, then the strict regex. */
    private fun rawMediaUrls(html: String): List<String> {
        val unescaped = html.replace("\\/", "/")
        return RAW_MEDIA_REGEX.findAll(unescaped).map { it.value }.distinct().toList()
    }

    private fun isPlaylist(url: String): Boolean {
        val p = url.substringBefore('?').lowercase(Locale.US)
        return p.endsWith(".m3u8") || p.endsWith(".mpd")
    }

    private fun cleanText(html: String): String {
        var t = html
        t = Regex("""<script[\s\S]*?</script>""", RegexOption.IGNORE_CASE).replace(t, " ")
        t = Regex("""<style[\s\S]*?</style>""", RegexOption.IGNORE_CASE).replace(t, " ")
        t = Regex("<[^>]+>").replace(t, " ")
        t = t.replace("&nbsp;", " ").replace("&amp;", "&")
            .replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'")
        t = Regex("&#(\\d+);").replace(t) {
            it.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: ""
        }
        return t.replace(Regex("\\s+"), " ").trim()
    }

    /** Header charset, else the page's meta charset, else UTF-8.
     *  Never the ISO-8859-1 default -- Hebrew/Yiddish text must not garble. */
    private fun decodeHtml(bytes: ByteArray, contentType: String?): String {
        val headerCharset = Regex("charset=([^;\\s\"']+)", RegexOption.IGNORE_CASE)
            .find(contentType ?: "")?.groupValues?.get(1)
        fun decode(cs: String): String = try {
            String(bytes, Charset.forName(cs))
        } catch (e: Exception) {
            String(bytes, Charsets.UTF_8)
        }
        if (headerCharset != null) return decode(headerCharset)
        val asUtf8 = String(bytes, Charsets.UTF_8)
        val meta = Regex("""<meta[^>]+charset\s*=\s*["']?([A-Za-z0-9._-]+)""", RegexOption.IGNORE_CASE)
            .find(asUtf8)?.groupValues?.get(1)
        return if (meta != null) decode(meta) else asUtf8
    }

    private fun pageBaseName(url: String): String {
        var base = URL(url).path.trimEnd('/').substringAfterLast('/')
        if (base.isEmpty()) base = "index"
        base = try { URLDecoder.decode(base, "UTF-8") } catch (e: Exception) { base }
        val dot = base.lastIndexOf('.')
        if (dot > 0) base = base.substring(0, dot)
        base = base.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
        return if (base.isEmpty()) "index" else base
    }

    private fun resolveUrl(base: String, rel: String): String? {
        val r = rel.trim()
        if (r.isEmpty() || r.startsWith("data:") || r.startsWith("#") ||
            r.startsWith("javascript:") || r.startsWith("mailto:")) return null
        return try { URL(URL(base), r).toString() } catch (e: Exception) { null }
    }

    // ---------- generic file download (resumable) ----------
    // Downloads write to a .part file first. If a .part file already
    // exists for this URL, the request resumes it with HTTP Range, so
    // pausing and resuming (or a retry) does not start from zero.
    fun downloadFileUrl(
        context: Context,
        url: String,
        dir: File,
        suggestedName: String?,
        referer: String?,
        onProgress: (Int, Long, Long) -> Unit
    ): File {
        val predicted = predictedName(url)
        val part = File(dir, "$predicted.part")
        var startAt = if (part.exists()) part.length() else 0L
        val http = client(true)
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).apply {
            if (referer != null) header("Referer", referer)
            cookieHeaderFor(URL(url).host, context)?.let { header("Cookie", it) }
            if (startAt > 0) header("Range", "bytes=$startAt-")
        }.build()
        val resp = http.newCall(req).execute()
        resp.use {
            if (it.code == 416 && part.exists() && part.length() > 0) {
                // Already fully downloaded; the part file is the file.
                val file = uniqueFile(dir, predicted)
                if (!part.renameTo(file)) {
                    part.copyTo(file, overwrite = true)
                    part.delete()
                }
                return file
            }
            if (!it.isSuccessful) throw IOException("HTTP ${it.code} פֿאַר $url")
            val body = it.body ?: throw IOException("ליידיקער ענטפֿער")
            var name = filenameFrom(url, it)
            if ((name == "export" || name == "download") && suggestedName != null) name = suggestedName
            val actualPart = File(dir, "$name.part")
            if (actualPart != part && actualPart.exists()) {
                startAt = actualPart.length()
            }
            val append = it.code == 206
            if (!append) {
                actualPart.delete()
                startAt = 0L
            }
            var done = startAt
            val total = body.contentLength().let { l -> if (l > 0) l + startAt else -1L }
            body.byteStream().use { ins ->
                FileOutputStream(actualPart, append).use { fos ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        fos.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
                        onProgress(pct, done, total)
                    }
                }
            }
            onProgress(if (total > 0) 100 else 0, done, total)
            val file = uniqueFile(dir, name)
            if (!actualPart.renameTo(file)) {
                actualPart.copyTo(file, overwrite = true)
                actualPart.delete()
            }
            return file
        }
    }

    private fun predictedName(url: String): String {
        val path = URL(url).path.substringAfterLast('/')
        val decoded = try { URLDecoder.decode(path, "UTF-8") } catch (e: Exception) { path }
        return sanitizeName(decoded)
    }

    private fun streamBody(
        input: InputStream,
        out: File,
        total: Long,
        onProgress: (Int, Long, Long) -> Unit
    ) {
        var done = 0L
        input.use { ins ->
            File(out.path).outputStream().use { fos ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    fos.write(buf, 0, n)
                    done += n
                    val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
                    onProgress(pct, done, total)
                }
            }
        }
        onProgress(if (total > 0) 100 else 0, done, total)
    }

    /** Content-Disposition (incl. RFC 5987 filename*), else URL path,
     *  else an extension from the content type. */
    private fun filenameFrom(url: String, resp: okhttp3.Response): String {
        val disp = resp.header("Content-Disposition")
        if (disp != null) {
            Regex("""filename\*\s*=\s*([^;]+)""").find(disp)?.let {
                val v = it.groupValues[1].trim()
                val encoded = v.substringAfter("''", v)
                val decoded = try { URLDecoder.decode(encoded, "UTF-8") } catch (e: Exception) { encoded }
                if (decoded.isNotBlank()) return sanitizeName(decoded)
            }
            Regex("""filename\s*=\s*"([^"]+)"""").find(disp)?.let {
                return sanitizeName(it.groupValues[1])
            }
            Regex("""filename\s*=\s*([^;]+)""").find(disp)?.let {
                val v = it.groupValues[1].trim()
                if (v.isNotBlank()) return sanitizeName(v)
            }
        }
        val path = URL(url).path.substringAfterLast('/')
        val decoded = try { URLDecoder.decode(path, "UTF-8") } catch (e: Exception) { path }
        if (decoded.isNotBlank()) return sanitizeName(decoded)
        return "download" + extFromContentType(resp.header("Content-Type", "") ?: "")
    }

    private fun extFromContentType(ct: String): String = when {
        ct.contains("application/pdf") -> ".pdf"
        ct.contains("video/mp4") -> ".mp4"
        ct.contains("audio/mpeg") -> ".mp3"
        ct.contains("audio/mp4") -> ".m4a"
        ct.contains("video/webm") -> ".webm"
        ct.contains("image/jpeg") -> ".jpg"
        ct.contains("image/png") -> ".png"
        ct.contains("application/zip") -> ".zip"
        ct.contains("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet") -> ".xlsx"
        else -> ""
    }

    private fun sanitizeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "download" }

    private fun uniqueFile(dir: File, name: String): File {
        var file = File(dir, name)
        if (!file.exists()) return file
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (file.exists()) {
            file = File(dir, "$stem ($i)$ext")
            i++
        }
        return file
    }
}
