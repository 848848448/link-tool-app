package com.linktool.app

import androidx.activity.ComponentActivity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/** One screen: paste links, download, progress, and the list of
 *  downloaded items with Open and Share. UI labels in Yiddish.
 *
 *  - A download runs the 6-step hunt chain (Google, yt-dlp, direct/page
 *    grab, yt-dlp on the page, in-site hunt); success is an actual file,
 *    and if no way finds one the status says so in one clean line.
 *    A link is fixed first (link fixer) and the exact file is never
 *    downloaded twice (duplicate guard: "already downloaded").
 *  - Batch links: one per line, run as a queue, each with its own row
 *    showing live speed and estimated seconds remaining.
 *  - Share-in: ACTION_SEND / ACTION_VIEW links start downloading at once;
 *    a URL already in the clipboard is pre-filled.
 *  - Pause/resume: pauses the queue (a partial direct file is kept as
 *    .part and resumed with HTTP Range); retry re-runs the whole chain.
 *  - Grab all: when a page's analysis found more media than the auto-grab
 *    took, download everything on that page.
 *  - Search, History and Library live behind their buttons.
 *  - Settings: import cookies, and the quality toggle (always ask /
 *    always best).
 *  - Updates: the update prompt and release notes are in ENGLISH only
 *    (owner requirement); the rest of the UI is Yiddish. */
class MainActivity : ComponentActivity() {

    private lateinit var linkInput: EditText
    private lateinit var downloadButton: Button
    private lateinit var pauseButton: Button
    private lateinit var grabAllButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var statusText: TextView
    private lateinit var cookiesStatus: TextView
    private lateinit var queueList: LinearLayout
    private lateinit var downloadsList: LinearLayout

    private val scope = CoroutineScope(Dispatchers.Main)
    private val ioScope = CoroutineScope(Dispatchers.IO)

    private var queueJob: Job? = null
    private var currentJob: Job? = null
    private var paused = false
    private var grabAllPageUrl: String? = null
    private var grabAllMedia: List<String> = emptyList()
    private var clipboardPrefilled = false

    private val cookiesPicker =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    Downloader.cookiesFile(this).outputStream().use { out ->
                        input.copyTo(out)
                    }
                }
                cookiesStatus.text = "קוקיז געזיכערט"
                Toast.makeText(this, "קוקיז געזיכערט", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "פֿעלער: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

    private class QueueRow(val link: String) {
        lateinit var progress: ProgressBar
        lateinit var status: TextView
        lateinit var speed: TextView
        lateinit var retry: Button
        var done = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        linkInput = findViewById(R.id.linkInput)
        downloadButton = findViewById(R.id.downloadButton)
        pauseButton = findViewById(R.id.pauseButton)
        grabAllButton = findViewById(R.id.grabAllButton)
        progressBar = findViewById(R.id.progressBar)
        progressText = findViewById(R.id.progressText)
        statusText = findViewById(R.id.statusText)
        cookiesStatus = findViewById(R.id.cookiesStatus)
        queueList = findViewById(R.id.queueList)
        downloadsList = findViewById(R.id.downloadsList)

        downloadButton.setOnClickListener { runDownload() }
        pauseButton.setOnClickListener { togglePause() }
        grabAllButton.setOnClickListener { runGrabAll() }
        findViewById<Button>(R.id.searchButton).setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
        }
        findViewById<Button>(R.id.libraryButton).setOnClickListener {
            startActivity(Intent(this, LibraryActivity::class.java))
        }
        findViewById<Button>(R.id.historyButton).setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        findViewById<Button>(R.id.settingsButton).setOnClickListener {
            showSettingsDialog()
        }
        findViewById<Button>(R.id.updateButton).setOnClickListener {
            checkForUpdate(manual = true)
        }

        ioScope.launch {
            MediaEngine.init(applicationContext)
            MediaEngine.updateIfNeeded(applicationContext)
        }
        checkForUpdate(manual = false)
        refreshDownloads()
        handleIncoming(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    override fun onResume() {
        super.onResume()
        prefillFromClipboard()
    }

    /** Settings: import a cookies.txt file, or the quality toggle
     *  (always ask / always best). */
    private fun showSettingsDialog() {
        val items = arrayOf("קוקיז אַריינלייגן", "קוואַליטעט…")
        AlertDialog.Builder(this)
            .setTitle("סעטטינגס")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> cookiesPicker.launch("*/*")
                    1 -> QualityPrefs.showModeDialog(this)
                }
            }
            .setNegativeButton("אָפּזאָגן", null)
            .show()
    }

    /** Share-in (ACTION_SEND text or ACTION_VIEW link) and re-runs from
     *  History (extra "link"): pre-fill the link and start at once. */
    private fun handleIncoming(intent: Intent?) {
        if (intent == null) return
        var url: String? = intent.getStringExtra("link")
        if (url == null && intent.action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
            url = extractUrl(text)
        }
        if (url == null && intent.action == Intent.ACTION_VIEW) {
            url = intent.dataString
        }
        if (!url.isNullOrBlank()) {
            linkInput.setText(url)
            runDownload()
        }
    }

    private fun extractUrl(text: String): String? {
        val start = text.indexOf("http")
        if (start < 0) return null
        var end = text.length
        for (i in start until text.length) {
            val c = text[i]
            if (c == ' ' || c == '"' || c == '\'') { end = i; break }
        }
        return text.substring(start, end)
    }

    private fun prefillFromClipboard() {
        if (clipboardPrefilled) return
        if (linkInput.text.toString().isNotBlank()) return
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: return
            if (text.trim().startsWith("http")) {
                linkInput.setText(text.trim())
                clipboardPrefilled = true
            }
        } catch (e: Exception) {
            // Clipboard unavailable; the field just stays empty.
        }
    }

    private fun parseLinks(): List<String> {
        return linkInput.text.toString().lines()
            .map { it.trim() }
            .filter { it.contains("://") }
            .distinct()
    }

    private fun runDownload() {
        val links = parseLinks()
        if (links.isEmpty()) {
            statusText.text = "לייג אַריין אַ לינק ערשט"
            return
        }
        if (queueJob?.isActive == true) {
            Toast.makeText(this, "אַ ריי לויפֿט שוין", Toast.LENGTH_SHORT).show()
            return
        }
        paused = false
        Downloader.cancelRequested = false
        pauseButton.text = "פּויזע"
        pauseButton.visibility = View.VISIBLE
        grabAllButton.visibility = View.GONE
        queueList.removeAllViews()
        downloadButton.isEnabled = false
        val rows = links.map { link -> makeRow(link) }
        queueJob = scope.launch {
            for ((index, link) in links.withIndex()) {
                val row = rows[index]
                var done = false
                while (!done) {
                    while (paused) delay(300)
                    if (!isActive) break
                    currentJob = scope.launch {
                        try {
                            downloadOne(link, row)
                            done = true
                        } catch (e: CancellationException) {
                            // Paused mid-item; the loop re-runs it on resume.
                        }
                    }
                    currentJob?.join()
                }
            }
            downloadButton.isEnabled = true
            pauseButton.visibility = View.GONE
            refreshDownloads()
        }
    }

    private fun makeRow(link: String): QueueRow {
        val row = QueueRow(link)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val linkView = TextView(this).apply { text = link }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val status = TextView(this).apply { text = "וואַרט…" }
        val speed = TextView(this)
        val retry = Button(this).apply {
            text = "פּרוּווט ווידער"
            visibility = View.GONE
            setOnClickListener {
                visibility = View.GONE
                row.done = false
                scope.launch { downloadOne(link, row) }
            }
        }
        row.progress = progress
        row.status = status
        row.speed = speed
        row.retry = retry
        container.addView(linkView)
        container.addView(progress)
        container.addView(status)
        container.addView(speed)
        container.addView(retry)
        queueList.addView(container)
        return row
    }

    private suspend fun downloadOne(link: String, row: QueueRow) {
        row.status.text = "לאָד אַראָפּ…"
        row.progress.progress = 0
        row.speed.text = ""
        val tracker = SpeedTracker()
        try {
            val outcome = Downloader.download(
                this@MainActivity, link,
                onProgress = { pct, done, total ->
                    val (speed, eta) = tracker.sample(done, total)
                    row.progress.post { row.progress.progress = pct }
                    row.speed.post {
                        row.speed.text = if (speed > 0) {
                            val etaPart = tracker.formatEta(eta).let {
                                if (it.isNotBlank()) " · $it" else ""
                            }
                            "${tracker.formatSpeed(speed)}$etaPart"
                        } else ""
                    }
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
                onStatus = { msg -> row.status.post { row.status.text = msg } }
            )
            row.done = true
            val resultText = if (outcome.alreadyExisted) {
                "שוין געזיכערט: " + outcome.files.joinToString(", ") { it.name }
            } else if (outcome.foundFile) {
                "געזיכערט: " + outcome.files.joinToString(", ") { it.name }
            } else {
                "אַלע וועגן פּרוּווט — קיין טעקע נישט געפֿונען אויף דעם לינק"
            }
            row.status.text = resultText
            row.speed.text = ""
            HistoryStore.add(this@MainActivity, link, resultText)
            statusText.text = resultText
            // Grab-all: the page analysis found more media than the
            // auto-grab rule took (the list-page case).
            val downloadedMedia = outcome.files.count {
                it.extension.lowercase(Locale.US) !in listOf("html", "json")
            }
            if (outcome.pageUrl != null && outcome.pageMedia.size > downloadedMedia) {
                grabAllPageUrl = outcome.pageUrl
                grabAllMedia = outcome.pageMedia
                grabAllButton.text = "לאָד אַראָפּ אַלץ אויף דער זײַט (${outcome.pageMedia.size})"
                grabAllButton.visibility = View.VISIBLE
            }
            progressBar.visibility = View.GONE
            progressText.visibility = View.GONE
            refreshDownloads()
        } catch (e: CancellationException) {
            row.status.text = "פּויזע"
            throw e
        } catch (e: Downloader.FolderException) {
            row.done = true
            row.status.text = e.message
            HistoryStore.add(this@MainActivity, link, e.message ?: "")
        } catch (e: Exception) {
            row.done = true
            val msg = "פֿעלער: ${e.message}"
            row.status.text = msg
            row.retry.visibility = View.VISIBLE
            HistoryStore.add(this@MainActivity, link, msg)
        }
    }

    private fun togglePause() {
        if (!paused) {
            paused = true
            Downloader.cancelRequested = true
            currentJob?.cancel()
            pauseButton.text = "ווײַטער"
            statusText.text = "פּויזע"
        } else {
            paused = false
            Downloader.cancelRequested = false
            pauseButton.text = "פּויזע"
            statusText.text = "ווײַטער…"
        }
    }

    private fun runGrabAll() {
        val pageUrl = grabAllPageUrl ?: return
        val media = grabAllMedia
        if (media.isEmpty()) return
        grabAllButton.visibility = View.GONE
        statusText.text = "לאָד אַראָפּ אַלץ אויף דער זײַט…"
        val tracker = SpeedTracker()
        scope.launch {
            try {
                val files = Downloader.downloadAllMedia(
                    this@MainActivity, pageUrl, media,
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
                            progressText.text = "פּראָגרעס: $pct% — ${formatSize(done)}$speedPart$etaPart"
                        }
                    },
                    onStatus = { msg -> statusText.post { statusText.text = msg } }
                )
                statusText.post { statusText.text = "געזיכערט: " + files.joinToString(", ") { it.name } }
            } catch (e: Exception) {
                statusText.post { statusText.text = "פֿעלער: ${e.message}" }
            } finally {
                progressBar.post { progressBar.visibility = View.GONE }
                progressText.post { progressText.visibility = View.GONE }
                refreshDownloads()
            }
        }
    }

    private fun checkForUpdate(manual: Boolean) {
        val prefs = getSharedPreferences("linktool", Context.MODE_PRIVATE)
        if (!manual) {
            val last = prefs.getLong("last_update_check", 0)
            if (System.currentTimeMillis() - last < 24 * 60 * 60 * 1000L) return
        }
        ioScope.launch {
            val info = UpdateChecker.check(this@MainActivity)
            prefs.edit().putLong("last_update_check", System.currentTimeMillis()).apply()
            scope.launch {
                if (info == null) {
                    if (manual) Toast.makeText(this@MainActivity, "Could not check for updates", Toast.LENGTH_SHORT).show()
                } else {
                    showUpdateDialog(info)
                }
            }
        }
    }

    /** The update prompt and release notes are in ENGLISH only. */
    private fun showUpdateDialog(info: UpdateChecker.UpdateInfo) {
        val sep = System.lineSeparator()
        val message = if (info.notes.isNotBlank()) {
            "A new version of Link Tool is available." + sep + sep + "What's new:" + sep + info.notes
        } else {
            "A new version of Link Tool is available."
        }
        AlertDialog.Builder(this)
            .setTitle("Update available — Link Tool v${info.version}")
            .setMessage(message)
            .setPositiveButton("Download and install") { _, _ ->
                scope.launch {
                    try {
                        UpdateChecker.downloadAndInstall(this@MainActivity, info.apkUrl)
                    } catch (e: Exception) {
                        Toast.makeText(this@MainActivity, "Update failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun refreshDownloads() {
        val dir = Downloader.downloadsDir(this)
        downloadsList.removeAllViews()
        val files = dir.walkTopDown()
            .filter {
                it.isFile && !it.name.endsWith(".part") &&
                    !it.name.endsWith(".meta.json") && !it.name.endsWith("_art.jpg")
            }
            .sortedByDescending { it.lastModified() }
            .toList()
        if (files.isEmpty()) {
            downloadsList.addView(TextView(this).apply { text = "נאָך גאָרנישט געזיכערט" })
            return
        }
        for (file in files) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val displayName = try {
                file.relativeTo(dir).path
            } catch (e: Exception) {
                file.name
            }
            val name = TextView(this).apply {
                text = "$displayName (${formatSize(file.length())})"
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val open = Button(this).apply {
                text = "עפֿן"
                setOnClickListener { openFile(file) }
            }
            val share = Button(this).apply {
                text = "טיילן"
                setOnClickListener { shareFile(file) }
            }
            row.addView(name)
            row.addView(open)
            row.addView(share)
            downloadsList.addView(row)
        }
    }

    private fun openFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.US))
            ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "קיין אַפּ קען דאָס נישט עפֿענען", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.US))
            ?: "*/*"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "טיילן"))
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
