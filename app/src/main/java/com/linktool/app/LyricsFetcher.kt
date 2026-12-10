package com.linktool.app

import android.app.Activity
import android.app.AlertDialog
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Lyrics for a song, from the public lyrics.ovh API (no key).
 * A "words/lyrics" action fetches and shows the song's lyrics text
 * when that source has them; when none are found it shows one clean
 * line saying so. Available for a song in the library and on a
 * search result (where artist and title are known).
 */
object LyricsFetcher {

    private fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** The lyrics text, or null when the source has none for this song. */
    suspend fun fetch(artist: String, title: String): String? = withContext(Dispatchers.IO) {
        if (artist.isBlank() || title.isBlank()) return@withContext null
        // Path segments: spaces are %20, not + (URLEncoder is for forms).
        val a = URLEncoder.encode(artist, "UTF-8").replace("+", "%20")
        val t = URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        try {
            val req = Request.Builder()
                .url("https://api.lyrics.ovh/v1/$a/$t")
                .header("User-Agent", Downloader.USER_AGENT)
                .build()
            client().newCall(req).execute().use {
                if (!it.isSuccessful) return@withContext null
                val lyrics = JSONObject(it.body!!.string()).optString("lyrics", "")
                if (lyrics.isBlank()) null else lyrics
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Shows the lyrics in a dialog, or one clean line when none found. */
    fun show(activity: Activity, artist: String, title: String) {
        CoroutineScope(Dispatchers.Main).launch {
            val lyrics = fetch(artist, title)
            val textView = TextView(activity).apply {
                text = lyrics ?: "קיין ווערטער נישט געפֿונען פֿאַר דעם ליד"
                setPadding(48, 32, 48, 32)
            }
            val scroll = ScrollView(activity).apply { addView(textView) }
            AlertDialog.Builder(activity)
                .setTitle(if (lyrics != null) "$title — $artist" else "ווערטער")
                .setView(scroll)
                .setPositiveButton("צוריק", null)
                .show()
        }
    }
}
