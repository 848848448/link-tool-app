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
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Download engine. Routing order:
 *  1. Google Drive file links (with the large-file confirm flow) /
 *     Google Docs / Sheets / Slides exports.
 *  2. Media sites (YouTube, Facebook, Instagram, TikTok, X, Vimeo, ...) -> yt-dlp.
 *  3. Everything else: direct download; a web page is saved as .html plus a
 *     JSON analysis, and media embedded in the page is grabbed too.
 */
object Downloader {

    class FolderException(message: String) : Exception(message)

    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    private val MEDIA_HOSTS = listOf(
        "youtube.com", "youtu.be", "facebook.com", "fb.watch",
        "instagram.com", "tiktok.com", "x.com", "twitter.com",
        "vimeo.com", "dailymotion.com", "twitch.tv", "soundcloud.com",
        "reddit.com", "streamable.com", "vk.com", "ok.ru",
        "bitchute.com", "rumble.com", "odysee.com"
    )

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

    private fun client(followRedirects: Boolean): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(followRedirects)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build()

    suspend fun download(
        context: Context,
        rawUrl: String,
        onProgress: (Int, Long, Long) -> Unit,
        onStatus: (String) -> Unit
    ): List<File> = withContext(Dispatchers.IO) {
        val dir = downloadsDir(context)
        var url = rawUrl.trim()
        if (!url.contains("://")) url = "https://$url"
        val host = URL(url).host.lowercase(Locale.US)
        when {
            host == "drive.google.com" || host.endsWith(".drive.google.com") -> {
                if (URL(url).path.contains("/folders/")) {
                    throw FolderException(
                        "גוגל דרייוו פֿאָלדערס קומען שפּעטער — פֿאַר v1 נאָר טעקעס"
                    )
                }
                val id = driveId(url)
                    ?: throw IllegalArgumentException("קיין גוגל דרייוו טעקע־לינק נישט געפֿונען")
                downloadDrive(context, id, dir, onProgress, onStatus)
            }
            host == "docs.google.com" -> {
                val kind = when {
                    url.contains("/document/d/") -> "document"
                    url.contains("/spreadsheets/d/") -> "spreadsheets"
                    url.contains("/presentation/d/") -> "presentation"
                    else -> throw IllegalArgumentException("קיין גוגל דאָק נישט געפֿונען")
                }
                val id = Regex("/d/([^/]+)").find(url)?.groupValues?.get(1)
                    ?: throw IllegalArgumentException("קיין גוגל דאָק־ID נישט געפֿונען")
                downloadGoogleExport(context, kind, id, dir, onProgress, onStatus)
            }
            MediaEngine.isMediaUrl(url) -> {
                val f = MediaEngine.download(context, url, dir, onProgress, onStatus)
                listOfNotNull(f)
            }
            else -> directRoute(context, url, dir, onProgress, onStatus)
        }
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
    private fun directRoute(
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
    private fun savePageAndMedia(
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
        val tagMedia = tagMediaUrls(pageUrl, html)
        val rawMedia = rawMediaUrls(html)
        // Grab rule: download all tag media. If there is no tag media but the
        // raw scan found 1-3 links, that is a single article -- download
        // those. More than 3 means a list page: do not auto-download, the
        // analysis JSON lists them all.
        val toDownload: List<String> = when {
            tagMedia.isNotEmpty() -> tagMedia
            rawMedia.size in 1..3 -> rawMedia
            else -> emptyList()
        }
        val downloaded = mutableListOf<File>()
        for (mediaUrl in toDownload.distinct()) {
            try {
                if (isPlaylist(mediaUrl)) {
                    // Playlists go to the yt-dlp engine, never saved as files.
                    val f = MediaEngine.download(context, mediaUrl, dir, onProgress, onStatus)
                    if (f != null) downloaded.add(f)
                } else {
                    // Referer = the page itself: some CDNs (CloudFront)
                    // return 403 without it.
                    downloaded.add(downloadFileUrl(context, mediaUrl, dir, null, pageUrl, onProgress))
                }
            } catch (e: Exception) {
                onStatus("קען נישט אַראָפּלאָדן מעדיע: $mediaUrl")
            }
        }
        analysis.put("downloaded", JSONArray(downloaded.map { it.name }))
        val jsonFile = uniqueFile(dir, "$base.json")
        jsonFile.writeText(analysis.toString(2), Charsets.UTF_8)
        return listOf(htmlFile, jsonFile) + downloaded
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

    // ---------- generic file download ----------
    fun downloadFileUrl(
        context: Context,
        url: String,
        dir: File,
        suggestedName: String?,
        referer: String?,
        onProgress: (Int, Long, Long) -> Unit
    ): File {
        val http = client(true)
        val req = Request.Builder().url(url).header("User-Agent", USER_AGENT).apply {
            if (referer != null) header("Referer", referer)
            cookieHeaderFor(URL(url).host, context)?.let { header("Cookie", it) }
        }.build()
        val resp = http.newCall(req).execute()
        resp.use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code} פֿאַר $url")
            val body = it.body ?: throw IOException("ליידיקער ענטפֿער")
            var name = filenameFrom(url, it)
            if ((name == "export" || name == "download") && suggestedName != null) name = suggestedName
            val file = uniqueFile(dir, name)
            streamBody(body.byteStream(), file, body.contentLength(), onProgress)
            return file
        }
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
