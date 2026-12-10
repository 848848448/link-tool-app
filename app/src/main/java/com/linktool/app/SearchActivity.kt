package com.linktool.app

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Search by name: type a song, single, album or video; one merged
 * results list (thumbnail, title, artist/uploader, duration, source).
 * One tap on a result downloads it through the normal chain. Music
 * is filed into artist/album folders and named "Artist - Title"
 * when both are known for a single-file download; the cover is kept
 * as the item's artwork and the metadata as a sidecar.
 */
class SearchActivity : Activity() {

    private lateinit var searchInput: EditText
    private lateinit var searchButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var statusText: TextView
    private lateinit var resultsList: LinearLayout

    private val scope = CoroutineScope(Dispatchers.Main)
    private val ioScope = CoroutineScope(Dispatchers.IO)
    private val thumbClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)
        searchInput = findViewById(R.id.searchInput)
        searchButton = findViewById(R.id.searchButton)
        progressBar = findViewById(R.id.progressBar)
        progressText = findViewById(R.id.progressText)
        statusText = findViewById(R.id.statusText)
        resultsList = findViewById(R.id.resultsList)
        searchButton.setOnClickListener { runSearch() }
    }

    private fun runSearch() {
        val q = searchInput.text.toString().trim()
        if (q.isEmpty()) {
            statusText.text = "שרײַב אַ נאָמען ערשט"
            return
        }
        resultsList.removeAllViews()
        statusText.text = "זוכט…"
        progressBar.visibility = View.VISIBLE
        scope.launch {
            val outcome = try {
                SearchEngine.search(q)
            } catch (e: Exception) {
                null
            }
            progressBar.visibility = View.GONE
            if (outcome == null) {
                statusText.text = "פֿעלער בײַם זוכן"
                return@launch
            }
            statusText.text = if (outcome.results.isEmpty()) {
                "גאָרנישט געפֿונען"
            } else {
                "${outcome.results.size} רעזולטאַטן"
            }
            for (result in outcome.results) addResultRow(result)
            for (note in outcome.unavailable) {
                resultsList.addView(TextView(this@SearchActivity).apply { text = note })
            }
        }
    }

    private fun addResultRow(result: SearchEngine.SearchResult) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val thumb = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(160, 160)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        val titleView = TextView(this).apply { text = result.title }
        val metaView = TextView(this).apply {
            val dur = SearchEngine.formatDuration(result.durationSeconds)
            text = listOf(result.artist, dur, result.source)
                .filter { it.isNotBlank() }.joinToString(" • ")
        }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val download = Button(this).apply {
            text = "אַראָפּלאָדן"
            setOnClickListener { downloadResult(result, this) }
        }
        val lyrics = Button(this).apply {
            text = "ווערטער"
            visibility = if (result.artist.isNotBlank() && result.title.isNotBlank()) {
                View.VISIBLE
            } else View.GONE
            setOnClickListener {
                LyricsFetcher.show(this@SearchActivity, result.artist, result.title)
            }
        }
        texts.addView(titleView)
        texts.addView(metaView)
        buttons.addView(download)
        buttons.addView(lyrics)
        row.addView(thumb)
        row.addView(texts)
        row.addView(buttons)
        resultsList.addView(row)
        if (result.thumbnailUrl != null) loadThumbnail(thumb, result.thumbnailUrl)
    }

    private fun loadThumbnail(view: ImageView, url: String) {
        ioScope.launch {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", Downloader.USER_AGENT)
                    .build()
                val bytes = thumbClient.newCall(req).execute().use {
                    if (!it.isSuccessful) return@launch
                    it.body!!.bytes()
                }
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) withContext(Dispatchers.Main) { view.setImageBitmap(bmp) }
            } catch (e: Exception) {
                // A missing thumbnail must not break the results list.
            }
        }
    }

    private fun downloadResult(result: SearchEngine.SearchResult, button: Button) {
        button.isEnabled = false
        val tracker = SpeedTracker()
        // Auto-organize: music is filed into artist/album folders.
        val targetDir = if (result.artist.isNotBlank() && result.album.isNotBlank()) {
            File(
                Downloader.downloadsDir(this),
                MediaMeta.sanitizeFileName(result.artist) + "/" +
                    MediaMeta.sanitizeFileName(result.album)
            )
        } else null
        scope.launch {
            var resultText = ""
            try {
                val outcome = Downloader.download(
                    this@SearchActivity, result.url,
                    onProgress = { pct, done, total ->
                        val (speed, eta) = tracker.sample(done, total)
                        progressBar.post {
                            progressBar.visibility = View.VISIBLE
                            progressBar.progress = pct
                            progressText.visibility = View.VISIBLE
                            val speedPart = if (speed > 0) " · ${tracker.formatSpeed(speed)}" else ""
                            val etaPart = tracker.formatEta(eta).let {
                                if (it.isNotBlank()) " · $it" else ""
                            }
                            progressText.text = if (total > 0) {
                                "פּראָגרעס: $pct% — ${formatSize(done)} / ${formatSize(total)}$speedPart$etaPart"
                            } else {
                                "פּראָגרעס: $pct% — ${formatSize(done)}$speedPart$etaPart"
                            }
                        }
                    },
                    onStatus = { msg -> statusText.post { statusText.text = msg } },
                    targetDir = targetDir
                )
                resultText = if (outcome.foundFile) {
                    finishResultDownload(result, outcome)
                    "געזיכערט: " + outcome.files.joinToString(", ") { it.name }
                } else {
                    "אַלע וועגן פּרוּווט — קיין טעקע נישט געפֿונען אויף דעם לינק"
                }
                statusText.text = resultText
                HistoryStore.add(this@SearchActivity, result.url, resultText)
            } catch (e: Exception) {
                resultText = "פֿעלער: ${e.message}"
                statusText.text = resultText
            } finally {
                button.isEnabled = true
                progressBar.visibility = View.GONE
                progressText.visibility = View.GONE
            }
        }
    }

    /** Single-file music result: rename to "Artist - Title", keep the
     *  cover as the item's artwork and write the metadata sidecar. */
    private suspend fun finishResultDownload(
        result: SearchEngine.SearchResult,
        outcome: Downloader.DownloadOutcome
    ) {
        val media = outcome.files.filter {
            it.extension.lowercase(Locale.US) !in listOf("html", "json")
        }
        if (media.size != 1) return
        val file = media[0]
        try {
            var named = file
            if (result.artist.isNotBlank() && result.title.isNotBlank()) {
                val newName = MediaMeta.artistTitleName(
                    result.artist, result.title, file.extension
                )
                val renamed = File(file.parentFile, newName)
                if (renamed != file && !renamed.exists() && file.renameTo(renamed)) {
                    named = renamed
                }
            }
            MediaMeta.write(
                named, MediaMeta.Meta(result.artist, result.album, result.title)
            )
            if (result.thumbnailUrl != null) {
                val art = MediaMeta.artFileFor(named)
                withContext(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url(result.thumbnailUrl)
                        .header("User-Agent", Downloader.USER_AGENT)
                        .build()
                    val bytes = thumbClient.newCall(req).execute().use {
                        if (!it.isSuccessful) return@withContext
                        it.body!!.bytes()
                    }
                    art.outputStream().use { it.write(bytes) }
                }
            }
        } catch (e: Exception) {
            // Naming/artwork is a bonus; the download already succeeded.
        }
    }

    private fun formatSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
            else -> String.format(Locale.US, "%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0)
        }
    }
}
