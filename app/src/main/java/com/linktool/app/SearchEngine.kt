package com.linktool.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Built-in search by name: the user types the name of a song,
 * single, album or video, and the app searches the sources its
 * engine can download from, showing one merged results list:
 * thumbnail, title, artist/uploader, duration, source. One tap on
 * a result downloads it through the normal chain.
 *
 * - archive.org search API (plain HTTP JSON, no key) works now.
 * - YouTube search and SoundCloud search run through the yt-dlp
 *   search extractors, which need the yt-dlp library -- blocked in
 *   this build (see MediaEngine). They are listed as unavailable
 *   instead of faking results.
 */
object SearchEngine {

    data class SearchResult(
        val title: String,
        val artist: String,
        val album: String,
        val durationSeconds: Long,
        val source: String,
        val url: String,
        val thumbnailUrl: String?
    )

    data class SearchOutcome(
        val results: List<SearchResult>,
        val unavailable: List<String>
    )

    private fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun search(query: String): SearchOutcome = withContext(Dispatchers.IO) {
        val results = mutableListOf<SearchResult>()
        val unavailable = mutableListOf<String>()
        try {
            results.addAll(searchArchiveOrg(query))
        } catch (e: Exception) {
            unavailable.add("Archive.org search failed: ${e.message}")
        }
        unavailable.add("YouTube search needs the yt-dlp engine (not in this build)")
        unavailable.add("SoundCloud search needs the yt-dlp engine (not in this build)")
        SearchOutcome(results, unavailable)
    }

    /** archive.org advancedsearch API: no key, plain HTTP JSON. */
    private fun searchArchiveOrg(query: String): List<SearchResult> {
        val q = URLEncoder.encode(
            "$query AND mediatype:(audio OR movies)", "UTF-8"
        )
        val url = "https://archive.org/advancedsearch.php?q=$q" +
            "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator" +
            "&fl%5B%5D=runtime&fl%5B%5D=mediatype&rows=25&page=1&output=json"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", Downloader.USER_AGENT)
            .build()
        val body = client().newCall(req).execute().use {
            if (!it.isSuccessful) throw Exception("Archive.org HTTP ${it.code}")
            it.body!!.string()
        }
        val docs = JSONObject(body).getJSONObject("response").getJSONArray("docs")
        val out = mutableListOf<SearchResult>()
        for (i in 0 until docs.length()) {
            val doc = docs.getJSONObject(i)
            val id = firstString(doc, "identifier")
            if (id.isBlank()) continue
            val title = firstString(doc, "title").ifBlank { id }
            val artist = firstString(doc, "creator")
            val runtime = firstString(doc, "runtime")
            val seconds = runtime.toLongOrNull() ?: parseDuration(runtime)
            val isVideo = firstString(doc, "mediatype") == "movies"
            out.add(
                SearchResult(
                    title = title,
                    artist = artist,
                    album = title,
                    durationSeconds = seconds,
                    source = if (isVideo) "Archive.org video" else "Archive.org audio",
                    url = "https://archive.org/details/$id",
                    thumbnailUrl = "https://archive.org/download/$id/__ia_thumb.jpg"
                )
            )
        }
        return out
    }

    /** A field may be a string or a one-element array. */
    private fun firstString(doc: JSONObject, key: String): String {
        val v = doc.opt(key) ?: return ""
        return when (v) {
            is JSONArray -> if (v.length() > 0) v.optString(0, "") else ""
            else -> v.toString()
        }
    }

    /** "1:23:45" / "12:34" / seconds. */
    private fun parseDuration(s: String): Long {
        val parts = s.split(":").mapNotNull { it.toLongOrNull() }
        var total = 0L
        for (p in parts) total = total * 60 + p
        return total
    }

    fun formatDuration(seconds: Long): String {
        if (seconds <= 0) return ""
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%d:%02d", m, s)
    }
}
